#ifndef VOZLOCAL_PROMPT_GUARD_H
#define VOZLOCAL_PROMPT_GUARD_H

#include <ctype.h>
#include <math.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

/**
 * Checks whether the tail 32 tokens fall below [entropy_thold] without emitting EOT.
 */
static inline bool vozlocal_tail_entropy_below(
        const int32_t *tokens,
        size_t n_tokens,
        int32_t eot_token,
        float entropy_thold) {
    if (tokens == NULL || n_tokens <= 32 || tokens[n_tokens - 1] == eot_token) {
        return false;
    }
    int32_t tail[32];
    memcpy(tail, tokens + (n_tokens - 32), sizeof(tail));
    for (size_t i = 1; i < 32; ++i) {
        int32_t key = tail[i];
        size_t j = i;
        while (j > 0 && tail[j - 1] > key) {
            tail[j] = tail[j - 1];
            --j;
        }
        tail[j] = key;
    }
    double entropy = 0.0;
    for (size_t i = 0; i < 32;) {
        size_t j = i + 1;
        while (j < 32 && tail[j] == tail[i]) {
            ++j;
        }
        const double p = (double) (j - i) / 32.0;
        entropy -= p * log(p);
        i = j;
    }
    return entropy < (double) entropy_thold;
}

/**
 * Normalizes text for prompt comparison: ASCII letters/digits lowercased,
 * non-ASCII UTF-8 bytes preserved, ASCII whitespace/punctuation collapsed to ' '.
 */
static inline size_t vozlocal_normalize_spoken(
        const char *text,
        char *out,
        size_t out_cap) {
    if (out == NULL || out_cap == 0) {
        return 0;
    }
    if (text == NULL) {
        out[0] = '\0';
        return 0;
    }
    size_t len = 0;
    bool gap = false;
    for (const unsigned char *p = (const unsigned char *) text; *p != '\0'; ++p) {
        const unsigned char c = *p;
        if (c < 0x80 && !isalnum(c)) {
            gap = true;
            continue;
        }
        if (gap && len > 0) {
            if (len + 1 >= out_cap) break;
            out[len++] = ' ';
        }
        gap = false;
        if (len + 1 >= out_cap) break;
        out[len++] = (char) (c < 0x80 ? tolower(c) : c);
    }
    out[len] = '\0';
    return len;
}

typedef struct {
    const char *ptr;
    size_t len;
} vozlocal_word_span;

/**
 * Returns true if [spoken_words] consists purely of a single phrase of >= 3 words
 * repeated identically 2 or more times.
 */
static inline bool vozlocal_one_phrase_again(
        const char *spoken_words,
        int *word_count_out) {
    if (word_count_out != NULL) *word_count_out = 0;
    if (spoken_words == NULL || spoken_words[0] == '\0') {
        return false;
    }

    size_t cap = 256;
    vozlocal_word_span stack_words[256];
    vozlocal_word_span *words = stack_words;
    bool heap_allocated = false;
    size_t n = 0;

    const char *cur = spoken_words;
    while (*cur != '\0') {
        while (*cur == ' ') ++cur;
        if (*cur == '\0') break;
        const char *end = cur;
        while (*end != '\0' && *end != ' ') ++end;
        if (n >= cap) {
            size_t next_cap = cap * 2;
            vozlocal_word_span *next = (vozlocal_word_span *) malloc(next_cap * sizeof(*next));
            if (next == NULL) {
                if (heap_allocated) free(words);
                return false;
            }
            memcpy(next, words, n * sizeof(*next));
            if (heap_allocated) free(words);
            words = next;
            cap = next_cap;
            heap_allocated = true;
        }
        words[n].ptr = cur;
        words[n].len = (size_t) (end - cur);
        ++n;
        cur = end;
    }

    if (word_count_out != NULL) *word_count_out = (int) n;

    bool found = false;
    for (size_t p = 3; p * 2 <= n; ++p) {
        if (n % p != 0) continue;
        bool same = true;
        for (size_t i = p; same && i < n; ++i) {
            if (words[i].len != words[i - p].len ||
                memcmp(words[i].ptr, words[i - p].ptr, words[i].len) != 0) {
                same = false;
            }
        }
        if (same) {
            found = true;
            break;
        }
    }

    if (heap_allocated) free(words);
    return found;
}

/**
 * Checks text-based prompt-induced failure reasons:
 * - 0: OK
 * - 2: empty normalized words
 * - 3: multi-term prompt echo (prompt contains ',')
 * - 4: single phrase (>= 3 words) repeated >= 2x faster than 4 words/sec
 */
static inline int vozlocal_check_prompt_text_reason(
        const char *text,
        const char *prompt,
        int audio_samples) {
    const size_t text_cap = (text != NULL ? strlen(text) : 0) + 1;
    char *spoken_text = (char *) malloc(text_cap);
    if (spoken_text == NULL) {
        return 0;
    }
    const size_t spoken_len = vozlocal_normalize_spoken(text, spoken_text, text_cap);
    if (spoken_len == 0) {
        free(spoken_text);
        return 2;
    }

    if (prompt != NULL && strchr(prompt, ',') != NULL) {
        const size_t prompt_cap = strlen(prompt) + 1;
        char *spoken_prompt = (char *) malloc(prompt_cap);
        if (spoken_prompt != NULL) {
            vozlocal_normalize_spoken(prompt, spoken_prompt, prompt_cap);
            const bool is_echo = (strcmp(spoken_text, spoken_prompt) == 0);
            free(spoken_prompt);
            if (is_echo) {
                free(spoken_text);
                return 3;
            }
        }
    }

    int word_count = 0;
    if (audio_samples > 0 &&
        vozlocal_one_phrase_again(spoken_text, &word_count) &&
        (int64_t) word_count * 16000LL > 4LL * (int64_t) audio_samples) {
        free(spoken_text);
        return 4;
    }

    free(spoken_text);
    return 0;
}

#endif // VOZLOCAL_PROMPT_GUARD_H
