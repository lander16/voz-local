# Generate an app-owned translation unit; never dirty the upstream submodule.
# whisper.cpp 1.9.2 forwards abort callbacks to its non-scheduled graph helper,
# but not to the scheduler path used by the encoder/decoder. CPU graph execution
# consequently runs to completion even when the Kotlin cancellation signal fires.
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${WHISPER_LIB_DIR}/src/whisper.cpp")
file(READ "${WHISPER_LIB_DIR}/src/whisper.cpp" VOZLOCAL_WHISPER_SOURCE)

function(vozlocal_replace_exact BEFORE AFTER EXPECTED)
    set(REMAINDER "${VOZLOCAL_WHISPER_SOURCE}")
    set(COUNT 0)
    string(LENGTH "${BEFORE}" NEEDLE_LENGTH)
    while(TRUE)
        string(FIND "${REMAINDER}" "${BEFORE}" POSITION)
        if(POSITION EQUAL -1)
            break()
        endif()
        math(EXPR COUNT "${COUNT} + 1")
        math(EXPR NEXT "${POSITION} + ${NEEDLE_LENGTH}")
        string(SUBSTRING "${REMAINDER}" ${NEXT} -1 REMAINDER)
    endwhile()
    if(NOT COUNT EQUAL EXPECTED)
        message(FATAL_ERROR "Whisper cancellation patch expected ${EXPECTED} matches, found ${COUNT}. Re-review the upstream scheduler before building.")
    endif()
    string(REPLACE "${BEFORE}" "${AFTER}" PATCHED "${VOZLOCAL_WHISPER_SOURCE}")
    set(VOZLOCAL_WHISPER_SOURCE "${PATCHED}" PARENT_SCOPE)
endfunction()

vozlocal_replace_exact(
    "bool   sched_reset = true) {"
    "bool   sched_reset = true,\n         ggml_abort_callback abort_callback = nullptr,\n         void * abort_callback_data = nullptr) {"
    1)

vozlocal_replace_exact(
    "        auto * fn_set_n_threads = (ggml_backend_set_n_threads_t) ggml_backend_reg_get_proc_address(reg, \"ggml_backend_set_n_threads\");"
    "        // Forward (or clear) the callback on every scheduled graph, including warmup.\n        auto * fn_set_abort = (ggml_backend_set_abort_callback_t) ggml_backend_reg_get_proc_address(reg, \"ggml_backend_set_abort_callback\");\n        if (fn_set_abort) {\n            fn_set_abort(backend, abort_callback, abort_callback_data);\n        }\n\n        auto * fn_set_n_threads = (ggml_backend_set_n_threads_t) ggml_backend_reg_get_proc_address(reg, \"ggml_backend_set_n_threads\");"
    1)

# Three encoder graphs (convolution, encoder, cross-attention) and one decoder.
# VAD's separate call retains its default null callback and scheduler policy.
vozlocal_replace_exact(
    "ggml_graph_compute_helper(sched, gf, n_threads)"
    "ggml_graph_compute_helper(sched, gf, n_threads, true, abort_callback, abort_callback_data)"
    4)

# Single-step candidate language detection on the already-encoded first window.
vozlocal_replace_exact(
    "    int lang_id = 0; // english by default"
    "    int lang_id = 0; // english by default\n\n    std::vector<int> vozlocal_langs;\n    std::vector<int> vozlocal_of;\n    float vozlocal_lang_threshold = 1.0f;\n    std::vector<float> vozlocal_lang_p;\n    int vozlocal_lang_chosen = -1;\n    int64_t vozlocal_lang_detect_us = 0;"
    1)

vozlocal_replace_exact(
    "int whisper_model_n_vocab(struct whisper_context * ctx) {"
    "extern \"C\" void vozlocal_whisper_state_set_languages(\n        struct whisper_state * state,\n        const int * ids,\n        const int * of,\n        int n,\n        float threshold) {\n    if (state == nullptr) return;\n    const int count = std::max(0, n);\n    state->vozlocal_langs.assign(ids, ids + count);\n    state->vozlocal_of.assign(of, of + count);\n    state->vozlocal_lang_threshold = threshold;\n    state->vozlocal_lang_p.clear();\n    state->vozlocal_lang_chosen = -1;\n    state->vozlocal_lang_detect_us = 0;\n}\n\nextern \"C\" int vozlocal_whisper_state_get_language(\n        struct whisper_state * state,\n        float * p,\n        int n,\n        int64_t * detect_us) {\n    if (state == nullptr) {\n        if (detect_us != nullptr) *detect_us = 0;\n        return -1;\n    }\n    for (int i = 0; i < n && i < (int) state->vozlocal_lang_p.size(); ++i) {\n        p[i] = state->vozlocal_lang_p[i];\n    }\n    if (detect_us != nullptr) *detect_us = state->vozlocal_lang_detect_us;\n    return state->vozlocal_lang_chosen;\n}\n\nstatic bool vozlocal_choose_language(\n        struct whisper_context * ctx,\n        struct whisper_state * state,\n        const struct whisper_full_params & params,\n        std::vector<whisper_token> & prompt_init) {\n    const int64_t t_start_us = ggml_time_us();\n    const whisper_token sot = whisper_token_sot(ctx);\n    whisper_batch_prep_legacy(state->batch, &sot, 1, 0, 0);\n    whisper_kv_cache_seq_rm(state->kv_self, 0, 0, -1);\n    if (!whisper_decode_internal(*ctx, *state, state->batch, params.n_threads, false, params.abort_callback, params.abort_callback_user_data)) {\n        return false;\n    }\n    const auto & langs = state->vozlocal_langs;\n    const auto & of = state->vozlocal_of;\n    if (langs.empty() || langs.size() != of.size()) {\n        return true;\n    }\n    float max_logit = -INFINITY;\n    for (int id : langs) {\n        max_logit = std::max(max_logit, state->logits[whisper_token_lang(ctx, id)]);\n    }\n    const int max_group = *std::max_element(of.begin(), of.end());\n    if (max_group <= 0) {\n        return true;\n    }\n    std::vector<double> p((size_t) max_group + 1, 0.0);\n    std::vector<int> first(p.size(), -1);\n    double sum = 0.0;\n    for (size_t i = 0; i < langs.size(); ++i) {\n        if (of[i] < 0 || (size_t) of[i] >= p.size()) continue;\n        const double e = std::exp(state->logits[whisper_token_lang(ctx, langs[i])] - max_logit);\n        p[of[i]] += e;\n        sum += e;\n        if (first[of[i]] < 0) {\n            first[of[i]] = langs[i];\n        }\n    }\n    if (sum <= 0.0) {\n        return true;\n    }\n    const size_t best = (size_t) (std::max_element(p.begin(), p.end()) - p.begin());\n    const size_t chosen = (best != 0 && p[best] / sum >= state->vozlocal_lang_threshold && first[best] >= 0) ? best : 0;\n    if (first[chosen] < 0) {\n        return true;\n    }\n    state->lang_id = first[chosen];\n    state->vozlocal_lang_chosen = (int) chosen;\n    state->vozlocal_lang_p.resize(p.size());\n    for (size_t i = 0; i < p.size(); ++i) {\n        state->vozlocal_lang_p[i] = (float) (p[i] / sum);\n    }\n    if (prompt_init.size() > 1) {\n        prompt_init[1] = whisper_token_lang(ctx, state->lang_id);\n    }\n    state->vozlocal_lang_detect_us = ggml_time_us() - t_start_us;\n    return true;\n}\n\nint whisper_model_n_vocab(struct whisper_context * ctx) {"
    1)

vozlocal_replace_exact(
    "        // if there is a very short audio segment left to process, we remove any past prompt since it tends"
    "        if (seek == seek_start && !state->vozlocal_of.empty() && *std::max_element(state->vozlocal_of.begin(), state->vozlocal_of.end()) > 0 &&\n            whisper_is_multilingual(ctx)) {\n            if (!vozlocal_choose_language(ctx, state, params, prompt_init)) {\n                WHISPER_LOG_ERROR(\"%s: failed to choose the language\\n\", __func__);\n                return -6;\n            }\n        }\n\n        // if there is a very short audio segment left to process, we remove any past prompt since it tends"
    1)

# The public whisper_get_timings API returns averages and allocates with C++ new.
# Read totals in this translation unit instead: no cross-language deallocation,
# and counters remain scoped to the last whisper_reset_timings/inference lease.
string(APPEND VOZLOCAL_WHISPER_SOURCE [=[

extern "C" void vozlocal_get_timing_totals(struct whisper_context * ctx, float * values) {
    for (int i = 0; i < 5; ++i) values[i] = 0.0f;
    if (ctx == nullptr || ctx->state == nullptr) return;
    values[0] = 1e-3f * ctx->state->t_sample_us;
    values[1] = 1e-3f * ctx->state->t_encode_us;
    values[2] = 1e-3f * ctx->state->t_decode_us;
    values[3] = 1e-3f * ctx->state->t_batchd_us;
    values[4] = 1e-3f * ctx->state->t_prompt_us;
}

extern "C" void vozlocal_get_state_timing_totals(struct whisper_state * state, float * values) {
    for (int i = 0; i < 5; ++i) values[i] = 0.0f;
    if (state == nullptr) return;
    values[0] = 1e-3f * state->t_sample_us;
    values[1] = 1e-3f * state->t_encode_us;
    values[2] = 1e-3f * state->t_decode_us;
    values[3] = 1e-3f * state->t_batchd_us;
    values[4] = 1e-3f * state->t_prompt_us;
}

extern "C" void vozlocal_whisper_state_set_threadpool(
        struct whisper_state * state,
        struct ggml_threadpool * threadpool) {
    if (state == nullptr) return;
    for (ggml_backend_t backend : state->backends) {
        ggml_backend_dev_t dev = ggml_backend_get_device(backend);
        ggml_backend_reg_t reg = dev ? ggml_backend_dev_backend_reg(dev) : nullptr;
        auto * set_threadpool = reg ? (void (*)(ggml_backend_t, ggml_threadpool_t))
                ggml_backend_reg_get_proc_address(reg, "ggml_backend_cpu_set_threadpool") : nullptr;
        if (set_threadpool) {
            set_threadpool(backend, threadpool);
        }
    }
}
]=])

set(VOZLOCAL_WHISPER_CPP "${CMAKE_CURRENT_BINARY_DIR}/whisper-vozlocal.cpp")
file(WRITE "${VOZLOCAL_WHISPER_CPP}" "${VOZLOCAL_WHISPER_SOURCE}")
string(SHA256 VOZLOCAL_WHISPER_HASH "${VOZLOCAL_WHISPER_SOURCE}")
string(SUBSTRING "${VOZLOCAL_WHISPER_HASH}" 0 12 VOZLOCAL_WHISPER_HASH)
# Distinguish this native implementation in benchmark/calibration provenance.
set(WHISPER_VERSION "${WHISPER_VERSION}-vozlocal-${VOZLOCAL_WHISPER_HASH}")
