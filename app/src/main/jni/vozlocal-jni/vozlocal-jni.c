/*
 * Project-owned JNI shim for VozLocal.
 *
 * The vendored whisper.cpp Android example ships only the 3-arg
 * Java_..._fullTranscribe (no language), so it hardcodes
 * params.language = "en" in the native call. That makes Whisper
 * treat Spanish (or any non-English) audio as if it were English,
 * which is why the previous workaround produced English output.
 *
 * This file lives at app/src/main/jni/vozlocal-jni/ and is built
 * alongside the vendored whisper.cpp into the same .so via the
 * CMakeLists in the same directory. It adds the 4-arg
 * Java_..._fullTranscribeWithLang JNI symbol so the Kotlin
 * LibWhisper.kt can pass the user's selected language through to
 * whisper_full_params::language. The vendored jni.c is untouched
 * and continues to provide fullTranscribe + all the other
 * symbols in the same .so.
 */
#define _GNU_SOURCE
#include <jni.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <ctype.h>
#include <math.h>
#include <pthread.h>
#include <sched.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <android/log.h>
#if defined(__aarch64__)
#include <sys/auxv.h>
#endif
#include "ggml.h"
#include "ggml-backend.h"
#include "whisper.h"
#include "vozlocal_prompt_guard.h"

#define LOG_TAG "VozLocalJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define UNUSED(x) (void)(x)

// whisper_full is synchronous. Keep an abort flag per native context so a
// cancelled Kotlin coroutine can interrupt encoder/decoder work promptly.
struct vozlocal_abort_state {
    struct whisper_context *context;
    atomic_bool requested;
    float last_timings[5];
    bool has_state_timings;
    struct ggml_threadpool *threadpool;
    int threadpool_threads;
    jlong threadpool_mask;
    struct vozlocal_abort_state *next;
};

static pthread_mutex_t abort_states_mutex = PTHREAD_MUTEX_INITIALIZER;
static struct vozlocal_abort_state *abort_states = NULL;

static struct vozlocal_abort_state *abort_state_for_context(
        struct whisper_context *context, bool create);
static bool vozlocal_abort_callback(void *data);

// ggml's backend registry is process-global. Select exactly once, before the
// first Whisper context is created, and keep a stable diagnostic snapshot.
static pthread_mutex_t cpu_backend_mutex = PTHREAD_MUTEX_INITIALIZER;
static bool cpu_backend_initialized = false;
static char cpu_backend_diagnostics[1024] =
        "status=uninitialized;mode=compatibility;tier=none;features=none";

static void append_text(char *buffer, size_t capacity, const char *text) {
    const size_t used = strlen(buffer);
    if (used + 1 < capacity) {
        snprintf(buffer + used, capacity - used, "%s", text);
    }
}

static void describe_cpu_backend(bool automatic) {
    ggml_backend_reg_t reg = ggml_backend_reg_by_name("CPU");
    if (reg == NULL) {
        snprintf(cpu_backend_diagnostics, sizeof(cpu_backend_diagnostics),
                 "status=error;mode=%s;tier=none;features=none;error=cpu_backend_unavailable",
                 automatic ? "automatic" : "compatibility");
        return;
    }

    char features[384] = "";
    bool has_dotprod = false;
    bool has_fp16 = false;
    bool has_i8mm = false;
    bool has_sve = false;
    bool has_sme = false;
    ggml_backend_get_features_t get_features =
            (ggml_backend_get_features_t) ggml_backend_reg_get_proc_address(
                    reg, "ggml_backend_get_features");
    if (get_features != NULL) {
        struct ggml_backend_feature *feature = get_features(reg);
        for (; feature != NULL && feature->name != NULL; ++feature) {
            if (features[0] != '\0') append_text(features, sizeof(features), ",");
            append_text(features, sizeof(features), feature->name);
            if (strcmp(feature->name, "DOTPROD") == 0) has_dotprod = true;
            if (strcmp(feature->name, "FP16_VA") == 0) has_fp16 = true;
            if (strcmp(feature->name, "MATMUL_INT8") == 0) has_i8mm = true;
            if (strcmp(feature->name, "SVE") == 0) has_sve = true;
            if (strcmp(feature->name, "SME") == 0) has_sme = true;
        }
    }
    if (features[0] == '\0') snprintf(features, sizeof(features), "none");

    const char *tier = "baseline";
    if (has_sme) tier = "sme";
    else if (has_sve && has_i8mm) tier = "sve-i8mm";
    else if (has_i8mm) tier = "i8mm";
    else if (has_fp16) tier = "fp16-dotprod";
    else if (has_dotprod) tier = "dotprod";

#if defined(__aarch64__)
    const unsigned long hwcap = getauxval(AT_HWCAP);
    const unsigned long hwcap2 = getauxval(AT_HWCAP2);
    snprintf(cpu_backend_diagnostics, sizeof(cpu_backend_diagnostics),
             "status=ready;mode=%s;tier=%s;features=%s;hwcap=%lx;hwcap2=%lx;build=%s",
             automatic ? "automatic" : "compatibility", tier, features, hwcap, hwcap2,
             WHISPER_VERSION);
#else
    snprintf(cpu_backend_diagnostics, sizeof(cpu_backend_diagnostics),
             "status=ready;mode=%s;tier=%s;features=%s;build=%s",
             automatic ? "automatic" : "compatibility", tier, features, WHISPER_VERSION);
#endif
}

static ggml_backend_reg_t load_android_cpu_variant(
        const char *directory, const char *filename) {
    char explicit_path[1024];
    snprintf(explicit_path, sizeof(explicit_path), "%s/%s", directory, filename);
    if (access(explicit_path, R_OK) == 0) {
        return ggml_backend_load(explicit_path);
    }
    // With extractNativeLibs=false Android's linker can resolve packaged JNI
    // libraries by soname even though they cannot be enumerated as files.
    return ggml_backend_load(filename);
}

JNIEXPORT jstring JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_initializeCpuBackend(
        JNIEnv *env, jobject thiz, jstring native_library_dir, jboolean automatic) {
    UNUSED(thiz);
    pthread_mutex_lock(&cpu_backend_mutex);
    if (!cpu_backend_initialized) {
        const char *directory = native_library_dir == NULL ? NULL :
                (*env)->GetStringUTFChars(env, native_library_dir, NULL);
        if (native_library_dir != NULL && directory == NULL) {
            snprintf(cpu_backend_diagnostics, sizeof(cpu_backend_diagnostics),
                     "status=error;mode=%s;tier=none;features=none;error=invalid_native_library_dir",
                     automatic ? "automatic" : "compatibility");
        } else {
#if defined(__aarch64__)
            if (directory == NULL || directory[0] == '\0') {
                snprintf(cpu_backend_diagnostics, sizeof(cpu_backend_diagnostics),
                         "status=error;mode=%s;tier=none;features=none;error=missing_native_library_dir",
                         automatic ? "automatic" : "compatibility");
            } else {
                if (automatic) {
                    // Preference order is capability-based. Each module's score
                    // function is compiled at the ARMv8-A baseline and returns
                    // zero before optimized code can run on an incompatible CPU.
                    // SVE/SME tiers stay benchmark-gated: architectural support
                    // alone does not establish that they outperform I8MM on a
                    // heterogeneous mobile SoC.
                    static const char *variants[] = {
                            "libggml-cpu-android_armv8.6_1.so",
                            "libggml-cpu-android_armv8.2_2.so",
                            "libggml-cpu-android_armv8.2_1.so",
                            "libggml-cpu-android_armv8.0_1.so",
                    };
                    for (size_t i = 0; i < sizeof(variants) / sizeof(variants[0]); ++i) {
                        if (load_android_cpu_variant(directory, variants[i]) != NULL) break;
                    }
                    describe_cpu_backend(true);
                } else {
                    load_android_cpu_variant(
                            directory, "libggml-cpu-android_armv8.0_1.so");
                    describe_cpu_backend(false);
                }
            }
#else
            // Non-ARM builds retain ggml's linked CPU backend.
            describe_cpu_backend(false);
#endif
        }
        if (directory != NULL) {
            (*env)->ReleaseStringUTFChars(env, native_library_dir, directory);
        }
        cpu_backend_initialized = true;
        LOGI("CPU backend: %s", cpu_backend_diagnostics);
    }
    jstring result = (*env)->NewStringUTF(env, cpu_backend_diagnostics);
    pthread_mutex_unlock(&cpu_backend_mutex);
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_getCpuBackendDiagnostics(
        JNIEnv *env, jobject thiz) {
    UNUSED(thiz);
    pthread_mutex_lock(&cpu_backend_mutex);
    jstring result = (*env)->NewStringUTF(env, cpu_backend_diagnostics);
    pthread_mutex_unlock(&cpu_backend_mutex);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_warmupContext(
        JNIEnv *env, jobject thiz, jlong context_ptr, jint num_threads) {
    UNUSED(env);
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    if (context == NULL) return JNI_FALSE;

    // Exercise model buffers and the selected kernels without allowing silence
    // to enter the normal fallback decoder and hallucinate unbounded tokens.
    float silence[3200] = {0};
    struct whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.language = "en";
    params.n_threads = num_threads;
    params.single_segment = true;
    params.no_timestamps = true;
    params.no_context = true;
    params.audio_ctx = 256;
    params.greedy.best_of = 1;
    params.max_tokens = 1;
    params.suppress_nst = true;
    params.temperature_inc = 0.0f;
    params.print_realtime = false;
    params.print_progress = false;
    params.print_timestamps = false;
    params.print_special = false;
    struct vozlocal_abort_state *abort_state = abort_state_for_context(context, true);
    if (abort_state == NULL) return JNI_FALSE;
    pthread_mutex_lock(&abort_states_mutex);
    abort_state->has_state_timings = false;
    pthread_mutex_unlock(&abort_states_mutex);
    params.abort_callback = vozlocal_abort_callback;
    params.abort_callback_user_data = abort_state;
    whisper_reset_timings(context);
    return whisper_full(context, params, silence, 3200) == 0 ? JNI_TRUE : JNI_FALSE;
}

static struct vozlocal_abort_state *abort_state_for_context(
        struct whisper_context *context, bool create) {
    pthread_mutex_lock(&abort_states_mutex);
    struct vozlocal_abort_state *state = abort_states;
    while (state != NULL && state->context != context) {
        state = state->next;
    }
    if (state == NULL && create) {
        state = calloc(1, sizeof(*state));
        if (state != NULL) {
            state->context = context;
            atomic_init(&state->requested, false);
            state->next = abort_states;
            abort_states = state;
        }
    }
    pthread_mutex_unlock(&abort_states_mutex);
    return state;
}

static bool vozlocal_abort_callback(void *data) {
    struct vozlocal_abort_state *state = data;
    return state != NULL && atomic_load_explicit(&state->requested, memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_requestAbort(
        JNIEnv *env, jobject thiz, jlong context_ptr) {
    UNUSED(env);
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    pthread_mutex_lock(&abort_states_mutex);
    struct vozlocal_abort_state *state = abort_states;
    while (state != NULL && state->context != context) {
        state = state->next;
    }
    if (state != NULL) {
        atomic_store_explicit(&state->requested, true, memory_order_relaxed);
    }
    pthread_mutex_unlock(&abort_states_mutex);
}

// Register and clear a request's abort state before Kotlin dispatches the
// blocking whisper_full call.  Clearing it inside fullTranscribeWithParams
// races with coroutine cancellation: a cancellation delivered just before JNI
// entry would otherwise be silently discarded.
JNIEXPORT jboolean JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_prepareAbort(
        JNIEnv *env, jobject thiz, jlong context_ptr) {
    UNUSED(env);
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    if (context == NULL) return JNI_FALSE;
    struct vozlocal_abort_state *state = abort_state_for_context(context, true);
    if (state == NULL) return JNI_FALSE;
    atomic_store_explicit(&state->requested, false, memory_order_relaxed);
    return JNI_TRUE;
}

typedef struct ggml_threadpool *(*vozlocal_threadpool_new_t)(struct ggml_threadpool_params *);
typedef void (*vozlocal_threadpool_free_t)(struct ggml_threadpool *);

static void free_ggml_threadpool(struct ggml_threadpool *pool) {
    if (pool == NULL) return;
    ggml_backend_reg_t reg = ggml_backend_reg_by_name("CPU");
    if (reg == NULL) return;
    vozlocal_threadpool_free_t fn_free =
            (vozlocal_threadpool_free_t) ggml_backend_reg_get_proc_address(
                    reg, "ggml_threadpool_free");
    if (fn_free != NULL) {
        fn_free(pool);
    }
}

static struct ggml_threadpool *create_ggml_threadpool(struct ggml_threadpool_params *params) {
    ggml_backend_reg_t reg = ggml_backend_reg_by_name("CPU");
    if (reg == NULL) return NULL;
    vozlocal_threadpool_new_t fn_new =
            (vozlocal_threadpool_new_t) ggml_backend_reg_get_proc_address(
                    reg, "ggml_threadpool_new");
    if (fn_new == NULL) return NULL;
    return fn_new(params);
}

JNIEXPORT void JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_forgetAbortState(
        JNIEnv *env, jobject thiz, jlong context_ptr) {
    UNUSED(env);
    UNUSED(thiz);
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    struct ggml_threadpool *pool_to_free = NULL;
    pthread_mutex_lock(&abort_states_mutex);
    struct vozlocal_abort_state **cursor = &abort_states;
    while (*cursor != NULL && (*cursor)->context != context) {
        cursor = &(*cursor)->next;
    }
    if (*cursor != NULL) {
        struct vozlocal_abort_state *state = *cursor;
        *cursor = state->next;
        pool_to_free = state->threadpool;
        free(state);
    }
    pthread_mutex_unlock(&abort_states_mutex);
    free_ggml_threadpool(pool_to_free);
}

JNIEXPORT void JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_fullTranscribeWithLang(
        JNIEnv *env, jobject thiz, jlong context_ptr, jint num_threads,
        jfloatArray audio_data, jstring lang) {
    UNUSED(thiz);

    struct whisper_context *context = (struct whisper_context *) context_ptr;
    if (context == NULL) {
        LOGE("fullTranscribeWithLang: null context");
        return;
    }

    const char *lang_chars = (*env)->GetStringUTFChars(env, lang, NULL);
    if (lang_chars == NULL) {
        LOGE("fullTranscribeWithLang: failed to read lang string");
        return;
    }

    jfloat *audio_data_arr = (*env)->GetFloatArrayElements(env, audio_data, NULL);
    const jsize audio_data_length = (*env)->GetArrayLength(env, audio_data);

    struct whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.print_realtime = false;
    params.print_progress = false;
    params.print_timestamps = false;
    params.print_special = false;
    params.translate = false;
    params.language = lang_chars;
    params.n_threads = num_threads;
    params.offset_ms = 0;
    params.no_context = true;
    params.single_segment = false;

    LOGI("whisper_full: language=%s, threads=%d, samples=%d",
         lang_chars, num_threads, audio_data_length);

    whisper_reset_timings(context);
    if (whisper_full(context, params, audio_data_arr, audio_data_length) != 0) {
        LOGE("whisper_full failed");
    }

    (*env)->ReleaseFloatArrayElements(env, audio_data, audio_data_arr, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, lang, lang_chars);
}

// Implemented in the generated app-owned C++ translation unit. The upstream
// public API returns per-call averages allocated with new, not stage totals.
extern void vozlocal_get_timing_totals(struct whisper_context *context, float *values);
extern void vozlocal_get_state_timing_totals(struct whisper_state *state, float *values);
extern void vozlocal_whisper_state_set_threadpool(
        struct whisper_state *state, struct ggml_threadpool *threadpool);
extern void vozlocal_whisper_state_set_languages(
        struct whisper_state *state, const int *ids, const int *of, int n, float threshold);
extern int vozlocal_whisper_state_get_language(
        struct whisper_state *state, float *p, int n, int64_t *detect_us);

static void write_status_out(JNIEnv *env, jintArray status_out, jint status) {
    if (status_out != NULL) {
        (*env)->SetIntArrayRegion(env, status_out, 0, 1, &status);
    }
}

static bool is_ascii_space(char c) {
    return c == ' ' || c == '\t' || c == '\r' || c == '\n';
}

static jlong core_bits(const cpu_set_t *set) {
    jlong bits = 0;
    for (int core = 0; core < 64; ++core) {
        if (CPU_ISSET(core, set)) {
            bits |= ((jlong) 1) << core;
        }
    }
    return bits;
}

static int unpinned_threads(int threads) {
    cpu_set_t mine;
    if (sched_getaffinity(0, sizeof(mine), &mine) != 0) return threads;
    const int cores = CPU_COUNT(&mine);
    return (cores > 0 && cores < threads) ? cores : threads;
}

static jlong pool_mask(jlong fast, int requested_threads, int *pinned_threads_out) {
    if (fast == 0) return 0;
    cpu_set_t allowed;
    if (sched_getaffinity(0, sizeof(allowed), &allowed) != 0) return 0;
    jlong usable = 0;
    int cores = 0;
    cpu_set_t wanted;
    CPU_ZERO(&wanted);
    for (int core = 0; core < GGML_MAX_N_THREADS && core < 64; ++core) {
        const jlong bit = ((jlong) 1) << core;
        if ((fast & bit) && CPU_ISSET(core, &allowed)) {
            usable |= bit;
            ++cores;
            CPU_SET(core, &wanted);
        }
    }
    if (cores < 2) return 0;
    bool pinned = sched_setaffinity(0, sizeof(wanted), &wanted) == 0;
    cpu_set_t got;
    if (pinned) {
        pinned = sched_getaffinity(0, sizeof(got), &got) == 0 && core_bits(&got) == usable;
    }
    sched_setaffinity(0, sizeof(allowed), &allowed);
    if (!pinned) return 0;
    *pinned_threads_out = (requested_threads < cores) ? requested_threads : cores;
    return usable;
}

static struct ggml_threadpool *ensure_context_threadpool(
        struct vozlocal_abort_state *ctx_state,
        int requested_threads,
        jlong fast_mask,
        int *effective_threads_out,
        jlong *effective_mask_out) {
    int eff_threads = requested_threads > 0 ? requested_threads : 1;
    if (eff_threads > GGML_MAX_N_THREADS) eff_threads = GGML_MAX_N_THREADS;
    int pinned_threads = eff_threads;
    const jlong mask = pool_mask(fast_mask, eff_threads, &pinned_threads);
    if (mask != 0) {
        eff_threads = pinned_threads;
    } else {
        eff_threads = unpinned_threads(eff_threads);
        if (eff_threads < 1) eff_threads = 1;
    }
    *effective_threads_out = eff_threads;
    *effective_mask_out = mask;
    if (ctx_state == NULL) return NULL;

    struct ggml_threadpool *existing = NULL;
    struct ggml_threadpool *old_pool = NULL;
    pthread_mutex_lock(&abort_states_mutex);
    if (ctx_state->threadpool != NULL &&
        ctx_state->threadpool_threads == eff_threads &&
        ctx_state->threadpool_mask == mask) {
        existing = ctx_state->threadpool;
    } else {
        old_pool = ctx_state->threadpool;
        ctx_state->threadpool = NULL;
        ctx_state->threadpool_threads = 0;
        ctx_state->threadpool_mask = 0;
    }
    pthread_mutex_unlock(&abort_states_mutex);

    if (existing != NULL) {
        return existing;
    }
    free_ggml_threadpool(old_pool);

    struct ggml_threadpool_params ttp = ggml_threadpool_params_default(eff_threads);
    ttp.paused = true;
    for (int core = 0; core < GGML_MAX_N_THREADS && core < 64; ++core) {
        if (mask & (((jlong) 1) << core)) {
            ttp.cpumask[core] = true;
        }
    }
    struct ggml_threadpool *created = create_ggml_threadpool(&ttp);
    if (created == NULL) {
        return NULL;
    }

    pthread_mutex_lock(&abort_states_mutex);
    if (ctx_state->threadpool == NULL) {
        ctx_state->threadpool = created;
        ctx_state->threadpool_threads = eff_threads;
        ctx_state->threadpool_mask = mask;
        created = NULL;
    }
    existing = ctx_state->threadpool;
    pthread_mutex_unlock(&abort_states_mutex);
    free_ggml_threadpool(created);
    return existing;
}

static int parse_candidate_languages(
        const char *lang_chars,
        char candidates[3][16]) {
    if (lang_chars == NULL || lang_chars[0] == '\0') {
        return 0;
    }
    int count = 0;
    const char *cur = lang_chars;
    while (*cur != '\0' && count < 3) {
        const char *comma = strchr(cur, ',');
        const char *seg_end = (comma != NULL) ? comma : (cur + strlen(cur));
        while (cur < seg_end && is_ascii_space(*cur)) ++cur;
        while (seg_end > cur && is_ascii_space(*(seg_end - 1))) --seg_end;
        const size_t len = (size_t) (seg_end - cur);
        if (len > 0 && len < 16) {
            memcpy(candidates[count], cur, len);
            candidates[count][len] = '\0';
            ++count;
        }
        if (comma == NULL) break;
        cur = comma + 1;
    }
    return count;
}

static int vozlocal_prompt_retry_reason(
        struct whisper_context *ctx,
        struct whisper_state *state,
        const char *prompt,
        float entropy_thold,
        int audio_samples) {
    const int n_segments = whisper_full_n_segments_from_state(state);
    int32_t stack_tokens[256];
    int32_t *tokens = stack_tokens;
    size_t tok_cap = 256;
    size_t tok_len = 0;
    bool tok_heap = false;

    for (int i = 0; i < n_segments; ++i) {
        const int n_tok = whisper_full_n_tokens_from_state(state, i);
        for (int j = 0; j < n_tok; ++j) {
            if (tok_len >= tok_cap) {
                size_t next_cap = tok_cap * 2;
                int32_t *next = (int32_t *) malloc(next_cap * sizeof(int32_t));
                if (next == NULL) {
                    if (tok_heap) free(tokens);
                    return 0;
                }
                memcpy(next, tokens, tok_len * sizeof(int32_t));
                if (tok_heap) free(tokens);
                tokens = next;
                tok_cap = next_cap;
                tok_heap = true;
            }
            tokens[tok_len++] = (int32_t) whisper_full_get_token_id_from_state(state, i, j);
        }
    }

    const bool low_entropy = vozlocal_tail_entropy_below(
            tokens, tok_len, (int32_t) whisper_token_eot(ctx), entropy_thold);
    if (tok_heap) free(tokens);
    if (low_entropy) {
        return 1;
    }

    size_t text_cap = 256;
    size_t text_len = 0;
    char *raw_text = (char *) malloc(text_cap);
    if (raw_text == NULL) {
        return 0;
    }
    raw_text[0] = '\0';
    for (int i = 0; i < n_segments; ++i) {
        const char *seg = whisper_full_get_segment_text_from_state(state, i);
        if (seg == NULL) continue;
        const size_t seg_len = strlen(seg);
        const size_t required = text_len + seg_len + 1;
        if (required > text_cap) {
            size_t next_cap = text_cap;
            while (next_cap < required) {
                if (next_cap > ((size_t) -1) / 2) {
                    free(raw_text);
                    return 0;
                }
                next_cap *= 2;
            }
            char *resized = (char *) realloc(raw_text, next_cap);
            if (resized == NULL) {
                free(raw_text);
                return 0;
            }
            raw_text = resized;
            text_cap = next_cap;
        }
        memcpy(raw_text + text_len, seg, seg_len);
        text_len += seg_len;
        raw_text[text_len] = '\0';
    }

    const int text_reason = vozlocal_check_prompt_text_reason(raw_text, prompt, audio_samples);
    free(raw_text);
    return text_reason;
}

static jstring collect_trimmed_segments_from_state(
        JNIEnv *env, struct whisper_state *state, jintArray status_out) {
    const int n_segments = whisper_full_n_segments_from_state(state);
    size_t cap = 256;
    size_t len = 0;
    char *buf = malloc(cap);
    if (buf == NULL) {
        LOGE("fullTranscribeWithParams: failed to allocate transcript buffer");
        write_status_out(env, status_out, -1);
        return NULL;
    }
    buf[0] = '\0';

    for (int i = 0; i < n_segments; ++i) {
        const char *seg = whisper_full_get_segment_text_from_state(state, i);
        if (seg == NULL) continue;
        size_t seg_len = strlen(seg);
        size_t start = 0;
        while (start < seg_len && is_ascii_space(seg[start])) ++start;
        size_t end = seg_len;
        while (end > start && is_ascii_space(seg[end - 1])) --end;
        if (end <= start) continue;

        const size_t trimmed_len = end - start;
        const size_t need_space = (len > 0) ? 1 : 0;
        const size_t required = len + need_space + trimmed_len + 1;
        if (required > cap) {
            size_t next_cap = cap;
            while (next_cap < required) {
                if (next_cap > ((size_t) -1) / 2) {
                    free(buf);
                    write_status_out(env, status_out, -1);
                    return NULL;
                }
                next_cap *= 2;
            }
            char *resized = realloc(buf, next_cap);
            if (resized == NULL) {
                free(buf);
                LOGE("fullTranscribeWithParams: failed to grow transcript buffer");
                write_status_out(env, status_out, -1);
                return NULL;
            }
            buf = resized;
            cap = next_cap;
        }
        if (need_space) {
            buf[len++] = ' ';
        }
        memcpy(buf + len, seg + start, trimmed_len);
        len += trimmed_len;
        buf[len] = '\0';
    }

    jstring out = (*env)->NewStringUTF(env, buf);
    free(buf);
    if (out == NULL) {
        write_status_out(env, status_out, -1);
    }
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_fullTranscribeWithParams(
        JNIEnv *env, jobject thiz, jlong context_ptr, jint num_threads,
        jfloatArray audio_data,
        jstring lang, jstring initial_prompt,
        jboolean single_segment, jboolean print_timestamps,
        jfloat no_speech_thold, jfloat logprob_thold, jfloat entropy_thold,
        jstring vad_model_path, jint beam_size, jboolean no_timestamps,
        jfloat temperature, jfloat temperature_inc, jint max_tokens,
        jboolean suppress_nst, jboolean no_context, jint audio_ctx,
        jlong fast_core_mask, jintArray status_out) {
    UNUSED(thiz);

    struct whisper_context *context = (struct whisper_context *) context_ptr;
    if (context == NULL) {
        LOGE("fullTranscribeWithParams: null context");
        write_status_out(env, status_out, -1);
        return NULL;
    }

    const char *lang_chars = NULL;
    if (lang != NULL) {
        lang_chars = (*env)->GetStringUTFChars(env, lang, NULL);
        if (lang_chars == NULL) {
            LOGE("fullTranscribeWithParams: failed to read lang string");
            write_status_out(env, status_out, -1);
            return NULL;
        }
    }

    const char *prompt_chars = NULL;
    if (initial_prompt != NULL) {
        prompt_chars = (*env)->GetStringUTFChars(env, initial_prompt, NULL);
        if (prompt_chars == NULL) {
            LOGE("fullTranscribeWithParams: failed to read initial_prompt string");
            if (lang != NULL) (*env)->ReleaseStringUTFChars(env, lang, lang_chars);
            write_status_out(env, status_out, -1);
            return NULL;
        }
    }

    const char *vad_chars = NULL;
    if (vad_model_path != NULL) {
        vad_chars = (*env)->GetStringUTFChars(env, vad_model_path, NULL);
        if (vad_chars == NULL) {
            LOGE("fullTranscribeWithParams: failed to read vad_model_path string");
            if (lang != NULL) (*env)->ReleaseStringUTFChars(env, lang, lang_chars);
            if (initial_prompt != NULL) (*env)->ReleaseStringUTFChars(env, initial_prompt, prompt_chars);
            write_status_out(env, status_out, -1);
            return NULL;
        }
    }

    jfloat *audio_data_arr = (*env)->GetFloatArrayElements(env, audio_data, NULL);
    const jsize audio_data_length = (*env)->GetArrayLength(env, audio_data);
    if (audio_data_arr == NULL) {
        LOGE("fullTranscribeWithParams: failed to read audio data");
        if (lang != NULL) (*env)->ReleaseStringUTFChars(env, lang, lang_chars);
        if (initial_prompt != NULL) (*env)->ReleaseStringUTFChars(env, initial_prompt, prompt_chars);
        if (vad_model_path != NULL) (*env)->ReleaseStringUTFChars(env, vad_model_path, vad_chars);
        write_status_out(env, status_out, -1);
        return NULL;
    }

    // Sanity-clamp the caller-provided thresholds.
    if (no_speech_thold < 0.0f) no_speech_thold = 0.0f;
    if (no_speech_thold > 1.0f) no_speech_thold = 1.0f;
    if (entropy_thold < 0.0f) entropy_thold = 0.0f;
    if (entropy_thold > 10.0f) entropy_thold = 10.0f;

    char candidates[3][16];
    const int n_candidates = parse_candidate_languages(lang_chars, candidates);
    int lang_ids[6];
    int lang_of[6];
    int n_lang_ids = 0;
    int max_lang_group = 0;
    if (n_candidates > 1) {
        for (int i = 0; i < n_candidates && n_lang_ids < 6; ++i) {
            const int id = whisper_lang_id(candidates[i]);
            if (id >= 0) {
                lang_ids[n_lang_ids] = id;
                lang_of[n_lang_ids] = i;
                ++n_lang_ids;
                if (i > max_lang_group) max_lang_group = i;
            }
            if (strcmp(candidates[i], "no") == 0 && n_lang_ids < 6) {
                const int nn_id = whisper_lang_id("nn");
                if (nn_id >= 0) {
                    lang_ids[n_lang_ids] = nn_id;
                    lang_of[n_lang_ids] = i;
                    ++n_lang_ids;
                }
            }
        }
    }
    const bool has_lang_candidates = (n_lang_ids >= 2 && max_lang_group > 0);
    const float lang_threshold = (audio_data_length < 4 * 16000) ? 0.99f : 0.95f;

    enum whisper_sampling_strategy strategy = WHISPER_SAMPLING_GREEDY;
    if (beam_size > 1) {
        strategy = WHISPER_SAMPLING_BEAM_SEARCH;
    }

    struct whisper_full_params params = whisper_full_default_params(strategy);
    params.print_realtime = false;
    params.print_progress = false;
    params.print_special = false;
    params.translate = false;
    params.language = (n_candidates > 0) ? candidates[0] : "auto";
    if (prompt_chars != NULL) {
        params.initial_prompt = prompt_chars;
    }
    params.single_segment = single_segment;
    params.print_timestamps = print_timestamps;
    params.no_timestamps = no_timestamps;
    params.greedy.best_of = 1;
    params.temperature = temperature;
    params.temperature_inc = temperature_inc < 0.0f ? 0.0f : temperature_inc;
    params.max_tokens = max_tokens > 0 ? max_tokens : 0;
    params.suppress_nst = suppress_nst;
    params.no_speech_thold = no_speech_thold;
    params.logprob_thold = logprob_thold;
    params.entropy_thold = entropy_thold;
    if (vad_chars != NULL) {
        params.vad = true;
        params.vad_model_path = vad_chars;
    }
    if (strategy == WHISPER_SAMPLING_BEAM_SEARCH) {
        params.beam_search.beam_size = beam_size;
    }
    params.no_context = no_context;
    params.audio_ctx = (audio_ctx > 0 && audio_ctx <= 1500) ? audio_ctx : 0;
    params.offset_ms = 0;

    struct vozlocal_abort_state *abort_state = abort_state_for_context(context, true);
    int effective_threads = num_threads > 0 ? num_threads : 1;
    jlong effective_mask = 0;
    struct ggml_threadpool *pool = NULL;
    if (abort_state == NULL) {
        LOGE("fullTranscribeWithParams: could not allocate abort state");
    } else {
        pthread_mutex_lock(&abort_states_mutex);
        abort_state->has_state_timings = false;
        pthread_mutex_unlock(&abort_states_mutex);
        params.abort_callback = vozlocal_abort_callback;
        params.abort_callback_user_data = abort_state;
        pool = ensure_context_threadpool(
                abort_state, num_threads, fast_core_mask,
                &effective_threads, &effective_mask);
    }
    params.n_threads = effective_threads;

    struct whisper_state *state = whisper_init_state(context);
    if (state == NULL) {
        LOGE("fullTranscribeWithParams: whisper_init_state failed");
        (*env)->ReleaseFloatArrayElements(env, audio_data, audio_data_arr, JNI_ABORT);
        if (lang != NULL) (*env)->ReleaseStringUTFChars(env, lang, lang_chars);
        if (initial_prompt != NULL) (*env)->ReleaseStringUTFChars(env, initial_prompt, prompt_chars);
        if (vad_model_path != NULL) (*env)->ReleaseStringUTFChars(env, vad_model_path, vad_chars);
        write_status_out(env, status_out, -1);
        return NULL;
    }

    if (has_lang_candidates) {
        vozlocal_whisper_state_set_languages(
                state, lang_ids, lang_of, n_lang_ids, lang_threshold);
    }

    cpu_set_t caller_affinity;
    const bool attach_pool = pool != NULL &&
            (effective_mask == 0 || sched_getaffinity(0, sizeof(caller_affinity), &caller_affinity) == 0);
    if (attach_pool) {
        vozlocal_whisper_state_set_threadpool(state, pool);
    }

    LOGI("whisper_full: strategy=%s, language=%s, candidates=%d, threads=%d, pool_mask=0x%llx, samples=%d, "
         "single_segment=%d, print_timestamps=%d, no_timestamps=%d, no_speech_thold=%.2f, "
         "logprob_thold=%.2f, entropy_thold=%.2f, vad=%d, beam_size=%d, best_of=%d, "
         "temperature=%.2f, temperature_inc=%.2f, max_tokens=%d, suppress_nst=%d, audio_ctx=%d",
         (strategy == WHISPER_SAMPLING_BEAM_SEARCH) ? "beam" : "greedy",
         params.language, n_candidates, params.n_threads, (unsigned long long) effective_mask,
         audio_data_length, (int) single_segment, (int) print_timestamps, (int) no_timestamps,
         no_speech_thold, logprob_thold, entropy_thold,
         (int) params.vad, beam_size, params.greedy.best_of,
         params.temperature, params.temperature_inc, params.max_tokens,
         (int) params.suppress_nst, params.audio_ctx);

    int result = whisper_full_with_state(
            context, state, params, audio_data_arr, audio_data_length);
    bool was_aborted = abort_state != NULL &&
            atomic_load_explicit(&abort_state->requested, memory_order_relaxed);
    if (attach_pool) {
        vozlocal_whisper_state_set_threadpool(state, NULL);
    }
    if (result != 0) {
        LOGE("whisper_full_with_state failed with status=%d, aborted=%d", result, (int) was_aborted);
    }

    float total_timings[5] = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f};
    vozlocal_get_state_timing_totals(state, total_timings);

    struct whisper_state *retry_state = NULL;
    const int retry_reason = (result == 0 && !was_aborted &&
                              params.initial_prompt != NULL &&
                              params.initial_prompt[0] != '\0' &&
                              params.no_timestamps)
            ? vozlocal_prompt_retry_reason(
                    context, state, params.initial_prompt,
                    params.entropy_thold, audio_data_length)
            : 0;

    if (retry_reason != 0) {
        retry_state = whisper_init_state(context);
        if (retry_state != NULL) {
            if (attach_pool) {
                vozlocal_whisper_state_set_threadpool(retry_state, pool);
            }
            if (has_lang_candidates) {
                vozlocal_whisper_state_set_languages(
                        retry_state, lang_ids, lang_of, n_lang_ids, lang_threshold);
            }
            params.initial_prompt = NULL;
            result = whisper_full_with_state(
                    context, retry_state, params, audio_data_arr, audio_data_length);
            was_aborted = abort_state != NULL &&
                    atomic_load_explicit(&abort_state->requested, memory_order_relaxed);
            if (attach_pool) {
                vozlocal_whisper_state_set_threadpool(retry_state, NULL);
            }
            float retry_timings[5] = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f};
            vozlocal_get_state_timing_totals(retry_state, retry_timings);
            for (int t = 0; t < 5; ++t) {
                total_timings[t] += retry_timings[t];
            }
            LOGI("whisper_full: retried without prompt (reason=%d, status=%d, aborted=%d)",
                 retry_reason, result, (int) was_aborted);
        }
    }

    if (attach_pool && effective_mask != 0) {
        sched_setaffinity(0, sizeof(caller_affinity), &caller_affinity);
    }

    struct whisper_state *result_state = (retry_state != NULL) ? retry_state : state;
    if (has_lang_candidates && result == 0 && !was_aborted) {
        float lang_p[3] = {0.0f, 0.0f, 0.0f};
        int64_t detect_us = 0;
        const int chosen = vozlocal_whisper_state_get_language(result_state, lang_p, 3, &detect_us);
        if (chosen >= 0 && chosen < n_candidates) {
            LOGI("whisper_full: candidate_lang=%s (idx=%d, detect_us=%lld)",
                 candidates[chosen], chosen, (long long) detect_us);
        }
    }

    jstring output_text = NULL;
    // Keep native errors distinct from cooperative cancellation for Kotlin.
    const jint final_status = was_aborted ? -2 : result;
    write_status_out(env, status_out, final_status);
    if (final_status == 0) {
        output_text = collect_trimmed_segments_from_state(env, result_state, status_out);
    }

    if (abort_state != NULL) {
        pthread_mutex_lock(&abort_states_mutex);
        memcpy(abort_state->last_timings, total_timings, sizeof(total_timings));
        abort_state->has_state_timings = true;
        pthread_mutex_unlock(&abort_states_mutex);
    }

    if (retry_state != NULL) {
        whisper_free_state(retry_state);
    }
    whisper_free_state(state);
    (*env)->ReleaseFloatArrayElements(env, audio_data, audio_data_arr, JNI_ABORT);
    if (lang != NULL) (*env)->ReleaseStringUTFChars(env, lang, lang_chars);
    if (initial_prompt != NULL) (*env)->ReleaseStringUTFChars(env, initial_prompt, prompt_chars);
    if (vad_model_path != NULL) (*env)->ReleaseStringUTFChars(env, vad_model_path, vad_chars);
    return output_text;
}

JNIEXPORT jfloatArray JNICALL
Java_com_whispercpp_whisper_WhisperLib_00024Companion_getNativeTimings(
        JNIEnv *env, jobject thiz, jlong context_ptr) {
    UNUSED(thiz);
    jfloat values[5] = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f};
    struct whisper_context *context = (struct whisper_context *) context_ptr;
    bool used_state_timings = false;
    pthread_mutex_lock(&abort_states_mutex);
    struct vozlocal_abort_state *state = abort_states;
    while (state != NULL && state->context != context) {
        state = state->next;
    }
    if (state != NULL && state->has_state_timings) {
        memcpy(values, state->last_timings, sizeof(values));
        used_state_timings = true;
    }
    pthread_mutex_unlock(&abort_states_mutex);
    if (!used_state_timings) {
        vozlocal_get_timing_totals(context, values);
    }
    jfloatArray result = (*env)->NewFloatArray(env, 5);
    if (result != NULL) {
        (*env)->SetFloatArrayRegion(env, result, 0, 5, values);
    }
    return result;
}
