/*
 * Copyright (C) 2026 Myboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#include <jni.h>
#include <android/log.h>
#include "llama.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <numeric>
#include <sstream>
#include <string>
#include <unordered_set>
#include <vector>

#define LOG_TAG "MyboardLlmJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

using Clock = std::chrono::steady_clock;

constexpr int32_t kMinCtx = 64;
constexpr int32_t kMaxCtx = 1024;
constexpr int32_t kReserveTailTokens = 24;
constexpr int32_t kTopKNextTokens = 32;
constexpr int32_t kTopKPrefixScan = 1024;
constexpr int32_t kMaxCandidateTokens = 8;
constexpr int64_t kSoftDeadlineMs = 115;

struct EngineState {
    std::mutex mu;
    bool backend_initialized = false;

    llama_model * model = nullptr;
    const llama_vocab * vocab = nullptr;
    llama_context * ctx = nullptr;
    llama_batch_ext * batch = nullptr;

    int32_t n_ctx = 256;
    int32_t n_threads = 2;
    std::string model_path;
    std::string model_desc;
    uint64_t model_size_bytes = 0;
    uint64_t model_n_params = 0;
    int32_t vocab_size = 0;

    // Exact sequence of tokens currently resident in KV cache sequence 0 at positions [0..size-1].
    std::vector<llama_token> cached_tokens;
    // Cached logits for the final token of `cached_tokens` when `cached_logits_valid == true`.
    std::vector<float> cached_logits;
    bool cached_logits_valid = false;
};

EngineState g_engine;

void silent_log_callback(enum ggml_log_level level, const char * text, void * /*user_data*/) {
    if (level >= GGML_LOG_LEVEL_ERROR && text != nullptr) {
        LOGE("%s", text);
    }
}

void unload_locked() {
    g_engine.cached_tokens.clear();
    g_engine.cached_logits.clear();
    g_engine.cached_logits_valid = false;

    if (g_engine.batch != nullptr) {
        llama_batch_ext_free(g_engine.batch);
        g_engine.batch = nullptr;
    }
    if (g_engine.ctx != nullptr) {
        llama_free(g_engine.ctx);
        g_engine.ctx = nullptr;
    }
    if (g_engine.model != nullptr) {
        llama_model_free(g_engine.model);
        g_engine.model = nullptr;
    }
    g_engine.vocab = nullptr;
    g_engine.model_path.clear();
    g_engine.model_desc.clear();
    g_engine.model_size_bytes = 0;
    g_engine.model_n_params = 0;
    g_engine.vocab_size = 0;
}

void clear_kv_locked() {
    g_engine.cached_tokens.clear();
    g_engine.cached_logits.clear();
    g_engine.cached_logits_valid = false;
    if (g_engine.ctx != nullptr) {
        llama_memory_t mem = llama_get_memory(g_engine.ctx);
        if (mem != nullptr) {
            llama_memory_clear(mem, true);
        }
    }
}

std::vector<llama_token> tokenize_locked(const std::string & text, bool add_special) {
    if (g_engine.vocab == nullptr) return {};
    int32_t est = static_cast<int32_t>(text.size()) + 8;
    std::vector<llama_token> tokens(static_cast<size_t>(std::max(est, 16)));
    int32_t n = llama_tokenize(
        g_engine.vocab,
        text.c_str(),
        static_cast<int32_t>(text.size()),
        tokens.data(),
        static_cast<int32_t>(tokens.size()),
        add_special,
        false
    );
    if (n < 0) {
        tokens.resize(static_cast<size_t>(-n));
        n = llama_tokenize(
            g_engine.vocab,
            text.c_str(),
            static_cast<int32_t>(text.size()),
            tokens.data(),
            static_cast<int32_t>(tokens.size()),
            add_special,
            false
        );
    }
    if (n < 0) return {};
    tokens.resize(static_cast<size_t>(n));
    return tokens;
}

std::string token_to_piece_locked(llama_token tok) {
    if (g_engine.vocab == nullptr) return {};
    char stack_buf[128];
    int32_t n = llama_token_to_piece(g_engine.vocab, tok, stack_buf, sizeof(stack_buf), 0, false);
    if (n >= 0 && n <= static_cast<int32_t>(sizeof(stack_buf))) {
        return std::string(stack_buf, static_cast<size_t>(n));
    }
    if (n < 0) {
        std::string out(static_cast<size_t>(-n), '\0');
        int32_t n2 = llama_token_to_piece(g_engine.vocab, tok, out.data(), static_cast<int32_t>(out.size()), 0, false);
        if (n2 > 0) {
            out.resize(static_cast<size_t>(n2));
            return out;
        }
    }
    return {};
}

bool decode_range_locked(
    const std::vector<llama_token> & tokens,
    int32_t start_pos,
    bool output_all_logits,
    int32_t & out_last_idx
) {
    if (g_engine.ctx == nullptr || g_engine.batch == nullptr || tokens.empty()) {
        return false;
    }
    llama_batch_ext_clear(g_engine.batch);
    int32_t last_idx = -1;
    for (size_t i = 0; i < tokens.size(); ++i) {
        int32_t idx = llama_batch_ext_add_token(g_engine.batch, 0, tokens[i]);
        if (idx < 0) {
            LOGE("llama_batch_ext_add_token failed: %d", idx);
            return false;
        }
        llama_pos pos = start_pos + static_cast<llama_pos>(i);
        llama_batch_ext_set_pos(g_engine.batch, idx, &pos);
        bool want_logits = output_all_logits || (i + 1 == tokens.size());
        llama_batch_ext_set_output_logits(g_engine.batch, idx, want_logits);
        last_idx = idx;
    }
    int32_t rc = llama_process(g_engine.ctx, LLAMA_PROCESS_TYPE_DECODE, g_engine.batch);
    if (rc != 0) {
        LOGW("llama_process returned %d", rc);
        return false;
    }
    out_last_idx = last_idx;
    return true;
}

// Synchronizes sequence 0 KV cache to match `target_tokens` via incremental prefix diff +
// `llama_memory_seq_rm` rollback, populating `g_engine.cached_logits` for the final token.
bool sync_kv_and_logits_locked(std::vector<llama_token> target_tokens) {
    if (g_engine.ctx == nullptr || g_engine.vocab == nullptr) return false;

    if (target_tokens.empty()) {
        llama_token bos = llama_vocab_bos(g_engine.vocab);
        if (bos != LLAMA_TOKEN_NULL) {
            target_tokens.push_back(bos);
        } else {
            return false;
        }
    }

    const size_t max_prompt = static_cast<size_t>(std::max(16, g_engine.n_ctx - kReserveTailTokens));
    if (target_tokens.size() > max_prompt) {
        llama_token bos = llama_vocab_bos(g_engine.vocab);
        std::vector<llama_token> truncated;
        truncated.reserve(max_prompt);
        if (bos != LLAMA_TOKEN_NULL && target_tokens[0] == bos) {
            truncated.push_back(bos);
            truncated.insert(
                truncated.end(),
                target_tokens.end() - static_cast<ptrdiff_t>(max_prompt - 1),
                target_tokens.end()
            );
        } else {
            truncated.insert(
                truncated.end(),
                target_tokens.end() - static_cast<ptrdiff_t>(max_prompt),
                target_tokens.end()
            );
        }
        target_tokens.swap(truncated);
    }

    // Fast path: identical token sequence and cached logits still valid.
    if (g_engine.cached_logits_valid && target_tokens == g_engine.cached_tokens) {
        return true;
    }

    size_t lcp = 0;
    const size_t min_len = std::min(g_engine.cached_tokens.size(), target_tokens.size());
    while (lcp < min_len && g_engine.cached_tokens[lcp] == target_tokens[lcp]) {
        ++lcp;
    }

    // If target is a prefix of cached (e.g. after backspace or exact match without logits),
    // re-evaluate at least the final token so we obtain fresh logits.
    if (lcp == target_tokens.size() && lcp > 0) {
        --lcp;
    }

    llama_memory_t mem = llama_get_memory(g_engine.ctx);
    if (lcp < g_engine.cached_tokens.size()) {
        bool rm_ok = (mem != nullptr) && llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(lcp), -1);
        if (!rm_ok) {
            clear_kv_locked();
            lcp = 0;
        } else {
            g_engine.cached_tokens.resize(lcp);
            g_engine.cached_logits_valid = false;
        }
    }

    std::vector<llama_token> suffix(target_tokens.begin() + static_cast<ptrdiff_t>(lcp), target_tokens.end());
    int32_t last_idx = -1;
    if (!decode_range_locked(suffix, static_cast<int32_t>(lcp), false, last_idx)) {
        // Fallback: full reset and retry once in case KV state diverged.
        clear_kv_locked();
        if (!decode_range_locked(target_tokens, 0, false, last_idx)) {
            return false;
        }
        g_engine.cached_tokens = target_tokens;
    } else {
        g_engine.cached_tokens.insert(g_engine.cached_tokens.end(), suffix.begin(), suffix.end());
    }

    const float * logits = llama_get_logits_ith(g_engine.ctx, last_idx);
    if (logits == nullptr) {
        g_engine.cached_logits_valid = false;
        return false;
    }
    g_engine.cached_logits.assign(logits, logits + g_engine.vocab_size);
    g_engine.cached_logits_valid = true;
    return true;
}

void rollback_kv_to_locked(size_t target_len) {
    if (g_engine.ctx == nullptr) return;
    llama_memory_t mem = llama_get_memory(g_engine.ctx);
    if (mem == nullptr) return;
    bool ok = llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(target_len), -1);
    if (!ok) {
        // If SWA or another cache cannot rollback partially, clear cleanly so next sync rebuilds.
        clear_kv_locked();
    }
}

bool is_ascii_space_or_newline(unsigned char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\r';
}

bool is_word_byte_or_utf8_letter(const std::string & s) {
    if (s.empty()) return false;
    bool has_letter = false;
    for (size_t i = 0; i < s.size(); ++i) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        if (c < 0x80) {
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
                has_letter = true;
            } else if (c == '\'' || c == '-') {
                // Allow internal apostrophe or hyphen
                if (i == 0 || i + 1 == s.size()) return false;
            } else {
                return false;
            }
        } else {
            // Non-ASCII UTF-8 bytes (e.g. German äöüßÄÖÜ)
            has_letter = true;
        }
    }
    return has_letter;
}

std::string strip_leading_spaces(const std::string & s) {
    size_t i = 0;
    while (i < s.size() && is_ascii_space_or_newline(static_cast<unsigned char>(s[i]))) {
        ++i;
    }
    return s.substr(i);
}

std::string to_ascii_lower_key(const std::string & s) {
    std::string out = s;
    for (char & c : out) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return out;
}

// Lowercases ASCII and folds UTF-8 German umlauts/eszett and common Latin accents to base ASCII
// letters so prefix & 1-edit fuzzy logit matching aligns with `GermanFolding.stripUmlauts`.
std::string to_umlaut_stripped_lower_key(const std::string & s) {
    std::string out;
    out.reserve(s.size());
    for (size_t i = 0; i < s.size(); ++i) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        if (c < 0x80) {
            if (c >= 'A' && c <= 'Z') {
                out.push_back(static_cast<char>(c - 'A' + 'a'));
            } else {
                out.push_back(static_cast<char>(c));
            }
        } else if (c == 0xC3 && i + 1 < s.size()) {
            unsigned char b2 = static_cast<unsigned char>(s[i + 1]);
            ++i;
            switch (b2) {
                // Ä, Á, À, Â, Ã, Å, ä, á, à, â, ã, å
                case 0x80: case 0x81: case 0x82: case 0x83: case 0x84: case 0x85:
                case 0xA0: case 0xA1: case 0xA2: case 0xA3: case 0xA4: case 0xA5:
                    out.push_back('a');
                    break;
                // Ö, Ó, Ò, Ô, Õ, ö, ó, ò, ô, õ
                case 0x92: case 0x93: case 0x94: case 0x95: case 0x96:
                case 0xB2: case 0xB3: case 0xB4: case 0xB5: case 0xB6:
                    out.push_back('o');
                    break;
                // Ü, Ú, Ù, Û, ü, ú, ù, û
                case 0x99: case 0x9A: case 0x9B: case 0x9C:
                case 0xB9: case 0xBA: case 0xBB: case 0xBC:
                    out.push_back('u');
                    break;
                // ß
                case 0x9F:
                    out.push_back('s');
                    break;
                // É, È, Ê, Ë, é, è, ê, ë
                case 0x88: case 0x89: case 0x8A: case 0x8B:
                case 0xA8: case 0xA9: case 0xAA: case 0xAB:
                    out.push_back('e');
                    break;
                // Í, Ì, Î, Ï, í, ì, î, ï
                case 0x8C: case 0x8D: case 0x8E: case 0x8F:
                case 0xAC: case 0xAD: case 0xAE: case 0xAF:
                    out.push_back('i');
                    break;
                // Ñ, ñ
                case 0x91: case 0xB1:
                    out.push_back('n');
                    break;
                // Ç, ç
                case 0x87: case 0xA7:
                    out.push_back('c');
                    break;
                // Ý, ý, ÿ
                case 0x9D: case 0xBD: case 0xBF:
                    out.push_back('y');
                    break;
                default:
                    out.push_back(static_cast<char>(c));
                    out.push_back(static_cast<char>(b2));
                    break;
            }
        } else {
            out.push_back(static_cast<char>(c));
        }
    }
    return out;
}

// Returns true if `a` and `b` are within Damerau-Levenshtein distance <= 1 (1 sub, transposition, ins, or del).
bool is_within_one_edit(const std::string & a, const std::string & b) {
    const size_t n = a.size();
    const size_t m = b.size();
    if (n == m) {
        size_t i = 0;
        while (i < n && a[i] == b[i]) ++i;
        if (i == n) return true;
        // 1 substitution
        size_t j = i + 1;
        while (j < n && a[j] == b[j]) ++j;
        if (j == n) return true;
        // 1 adjacent transposition
        if (i + 1 < n && a[i] == b[i + 1] && a[i + 1] == b[i]) {
            size_t k = i + 2;
            while (k < n && a[k] == b[k]) ++k;
            return k == n;
        }
        return false;
    }
    if (n + 1 == m) {
        size_t i = 0;
        while (i < n && a[i] == b[i]) ++i;
        while (i < n && a[i] == b[i + 1]) ++i;
        return i == n;
    }
    if (m + 1 == n) {
        size_t i = 0;
        while (i < m && a[i] == b[i]) ++i;
        while (i < m && a[i + 1] == b[i]) ++i;
        return i == m;
    }
    return false;
}

// True if `query` (len >= 4) is within 1 edit of `cand` or of a matching-length prefix of `cand`.
bool matches_fuzzy_prefix_one_edit(const std::string & query, const std::string & cand) {
    const size_t qlen = query.size();
    const size_t clen = cand.size();
    if (qlen < 4 || clen + 1 < qlen) return false;
    // Compare against full candidate if lengths are within 1
    if (clen <= qlen + 1 && is_within_one_edit(query, cand)) {
        return true;
    }
    // Compare against same-length prefix of longer candidate (e.g., `geszrah` -> `gestrahlt`)
    if (clen > qlen && is_within_one_edit(query, cand.substr(0, qlen))) {
        return true;
    }
    // Compare against (qlen - 1) prefix (extra char typed in prefix)
    if (clen >= qlen - 1 && qlen >= 5 && is_within_one_edit(query, cand.substr(0, qlen - 1))) {
        return true;
    }
    return false;
}

double compute_log_sum_exp(const float * logits, int32_t n) {
    float max_v = logits[0];
    for (int32_t i = 1; i < n; ++i) {
        if (logits[i] > max_v) max_v = logits[i];
    }
    double sum = 0.0;
    for (int32_t i = 0; i < n; ++i) {
        sum += std::exp(static_cast<double>(logits[i] - max_v));
    }
    return static_cast<double>(max_v) + std::log(sum);
}

std::vector<std::pair<llama_token, float>> top_k_probs(const float * logits, int32_t n, int32_t k) {
    if (n <= 0 || k <= 0) return {};
    const int32_t actual_k = std::min(n, k);
    std::vector<int32_t> indices(static_cast<size_t>(n));
    std::iota(indices.begin(), indices.end(), 0);
    auto cmp = [logits](int32_t a, int32_t b) { return logits[a] > logits[b]; };
    std::nth_element(indices.begin(), indices.begin() + actual_k, indices.end(), cmp);
    std::sort(indices.begin(), indices.begin() + actual_k, cmp);

    const double lse = compute_log_sum_exp(logits, n);
    std::vector<std::pair<llama_token, float>> out;
    out.reserve(static_cast<size_t>(actual_k));
    for (int32_t i = 0; i < actual_k; ++i) {
        llama_token tok = indices[static_cast<size_t>(i)];
        float prob = static_cast<float>(std::exp(static_cast<double>(logits[tok]) - lse));
        out.emplace_back(tok, prob);
    }
    return out;
}

std::string jstring_to_utf8(JNIEnv * env, jstring jstr) {
    if (jstr == nullptr) return {};
    const char * chars = env->GetStringUTFChars(jstr, nullptr);
    if (chars == nullptr) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_de_teamknowledge_myboard_llm_MyboardLlmNative_nativeLoadModel(
    JNIEnv * env,
    jobject /*thiz*/,
    jstring jPath,
    jint nCtx,
    jint nThreads,
    jboolean useMmap
) {
    std::lock_guard<std::mutex> lock(g_engine.mu);

    if (!g_engine.backend_initialized) {
        llama_log_set(silent_log_callback, nullptr);
        llama_backend_init();
        g_engine.backend_initialized = true;
    }

    unload_locked();

    const std::string path = jstring_to_utf8(env, jPath);
    if (path.empty()) {
        LOGE("Empty model path");
        return JNI_FALSE;
    }

    const int32_t clamped_ctx = std::clamp(static_cast<int32_t>(nCtx), kMinCtx, kMaxCtx);
    const int32_t clamped_threads = std::clamp(static_cast<int32_t>(nThreads), 1, 6);

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    // Never mlock on 4 GB devices; use mmap by default so OS page cache manages resident pages.
    mparams.load_mode = useMmap ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;
    mparams.check_tensors = false;

    llama_model * model = llama_model_load_from_file(path.c_str(), mparams);
    if (model == nullptr) {
        LOGE("Failed to load GGUF model from %s", path.c_str());
        return JNI_FALSE;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(clamped_ctx);
    cparams.n_batch = static_cast<uint32_t>(clamped_ctx);
    cparams.n_ubatch = static_cast<uint32_t>(clamped_ctx);
    cparams.n_seq_max = 1;
    cparams.n_threads = clamped_threads;
    cparams.n_threads_batch = clamped_threads;
    cparams.type_k = GGML_TYPE_F16;
    cparams.type_v = GGML_TYPE_F16;
    cparams.swa_full = true;
    cparams.no_perf = true;
    cparams.offload_kqv = false;
    cparams.op_offload = false;

    llama_context * ctx = llama_init_from_model(model, cparams);
    if (ctx == nullptr) {
        LOGE("Failed to initialize llama_context");
        llama_model_free(model);
        return JNI_FALSE;
    }

    llama_batch_ext * batch = llama_batch_ext_init(ctx);
    if (batch == nullptr) {
        LOGE("Failed to allocate llama_batch_ext");
        llama_free(ctx);
        llama_model_free(model);
        return JNI_FALSE;
    }

    char desc_buf[256] = {0};
    llama_model_desc(model, desc_buf, sizeof(desc_buf));

    g_engine.model = model;
    g_engine.vocab = llama_model_get_vocab(model);
    g_engine.ctx = ctx;
    g_engine.batch = batch;
    g_engine.n_ctx = static_cast<int32_t>(llama_n_ctx(ctx));
    g_engine.n_threads = clamped_threads;
    g_engine.model_path = path;
    g_engine.model_desc = desc_buf;
    g_engine.model_size_bytes = llama_model_size(model);
    g_engine.model_n_params = llama_model_n_params(model);
    g_engine.vocab_size = llama_vocab_n_tokens(g_engine.vocab);

    LOGI(
        "Loaded model '%s' (params=%llu, size=%llu B, vocab=%d, n_ctx=%d, threads=%d)",
        g_engine.model_desc.c_str(),
        static_cast<unsigned long long>(g_engine.model_n_params),
        static_cast<unsigned long long>(g_engine.model_size_bytes),
        g_engine.vocab_size,
        g_engine.n_ctx,
        g_engine.n_threads
    );
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_de_teamknowledge_myboard_llm_MyboardLlmNative_nativeUnloadModel(
    JNIEnv * /*env*/,
    jobject /*thiz*/
) {
    std::lock_guard<std::mutex> lock(g_engine.mu);
    unload_locked();
    LOGI("Unloaded model");
}

JNIEXPORT void JNICALL
Java_de_teamknowledge_myboard_llm_MyboardLlmNative_nativeClearKvCache(
    JNIEnv * /*env*/,
    jobject /*thiz*/
) {
    std::lock_guard<std::mutex> lock(g_engine.mu);
    clear_kv_locked();
}

JNIEXPORT jstring JNICALL
Java_de_teamknowledge_myboard_llm_MyboardLlmNative_nativeGetModelInfo(
    JNIEnv * env,
    jobject /*thiz*/
) {
    std::lock_guard<std::mutex> lock(g_engine.mu);
    std::ostringstream oss;
    oss << (g_engine.model != nullptr ? "1" : "0") << "|"
        << g_engine.model_desc << "|"
        << g_engine.model_size_bytes << "|"
        << g_engine.model_n_params << "|"
        << g_engine.n_ctx << "|"
        << g_engine.n_threads << "|"
        << g_engine.vocab_size;
    return env->NewStringUTF(oss.str().c_str());
}

JNIEXPORT jobjectArray JNICALL
Java_de_teamknowledge_myboard_llm_MyboardLlmNative_nativePredictNextWords(
    JNIEnv * env,
    jobject /*thiz*/,
    jstring jContextUtf8,
    jint maxWords,
    jint maxSubwordsPerWord
) {
    std::lock_guard<std::mutex> lock(g_engine.mu);

    jclass string_class = env->FindClass("java/lang/String");
    if (g_engine.ctx == nullptr || g_engine.vocab == nullptr || maxWords <= 0) {
        return env->NewObjectArray(0, string_class, nullptr);
    }

    const auto start_tp = Clock::now();
    std::string context = jstring_to_utf8(env, jContextUtf8);

    // Trim a single trailing ASCII space so SentencePiece/BPE predicts word-initial space tokens
    // matching the model's training distribution.
    bool expect_leading_space = false;
    if (!context.empty() && context.back() == ' ') {
        expect_leading_space = true;
        while (!context.empty() && context.back() == ' ') {
            context.pop_back();
        }
    }

    std::vector<llama_token> prompt_tokens = tokenize_locked(context, true);
    if (!sync_kv_and_logits_locked(std::move(prompt_tokens))) {
        return env->NewObjectArray(0, string_class, nullptr);
    }

    const size_t base_len = g_engine.cached_tokens.size();
    const int32_t clamped_max_words = std::clamp(static_cast<int32_t>(maxWords), 1, 8);
    const int32_t clamped_subwords = std::clamp(static_cast<int32_t>(maxSubwordsPerWord), 1, 3);

    auto top_initial = top_k_probs(g_engine.cached_logits.data(), g_engine.vocab_size, kTopKNextTokens);

    struct PredictedWord {
        std::string word;
        float prob;
    };
    std::vector<PredictedWord> results;
    std::unordered_set<std::string> seen_lower;
    int32_t extended_count = 0;

    for (const auto & [tok, prob] : top_initial) {
        if (static_cast<int32_t>(results.size()) >= clamped_max_words) break;
        if (llama_vocab_is_eog(g_engine.vocab, tok)) continue;
        if (prob < 0.005f) break;

        std::string piece = token_to_piece_locked(tok);
        if (piece.empty()) continue;

        bool starts_with_space = is_ascii_space_or_newline(static_cast<unsigned char>(piece[0]));
        if (expect_leading_space && !starts_with_space) {
            // Skip mid-word continuations when predicting after a space.
            continue;
        }
        if (piece.find('\n') != std::string::npos || piece.find('\r') != std::string::npos) {
            continue;
        }

        std::string word = strip_leading_spaces(piece);
        if (!is_word_byte_or_utf8_letter(word)) continue;

        float combined_prob = prob;

        // Speculative 1-2 subword continuation when time budget allows and piece looks short/subword.
        if (clamped_subwords > 1 && extended_count < 3 && (base_len + static_cast<size_t>(clamped_subwords) < static_cast<size_t>(g_engine.n_ctx))) {
            auto elapsed_ms = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - start_tp).count();
            if (elapsed_ms < kSoftDeadlineMs - 30) {
                ++extended_count;
                std::vector<llama_token> ext_tokens = {tok};
                int32_t cur_pos = static_cast<int32_t>(base_len);
                int32_t last_idx = -1;
                bool ok = decode_range_locked(ext_tokens, cur_pos, false, last_idx);
                cur_pos += 1;
                for (int32_t step = 1; ok && step < clamped_subwords; ++step) {
                    const float * step_logits = llama_get_logits_ith(g_engine.ctx, last_idx);
                    if (step_logits == nullptr) break;
                    auto best1 = top_k_probs(step_logits, g_engine.vocab_size, 1);
                    if (best1.empty()) break;
                    llama_token next_tok = best1[0].first;
                    float next_prob = best1[0].second;
                    if (llama_vocab_is_eog(g_engine.vocab, next_tok) || next_prob < 0.35f) break;
                    std::string next_piece = token_to_piece_locked(next_tok);
                    if (next_piece.empty() || is_ascii_space_or_newline(static_cast<unsigned char>(next_piece[0]))) {
                        // Model wants to end the word with whitespace.
                        break;
                    }
                    if (!is_word_byte_or_utf8_letter(next_piece)) break;
                    word += next_piece;
                    combined_prob *= next_prob;
                    if (step + 1 < clamped_subwords) {
                        std::vector<llama_token> one = {next_tok};
                        ok = decode_range_locked(one, cur_pos, false, last_idx);
                        cur_pos += 1;
                    }
                }
                rollback_kv_to_locked(base_len);
            }
        }

        if (word.size() < 2 && word != "I" && word != "a") continue;
        std::string lower_key = to_ascii_lower_key(word);
        if (seen_lower.insert(lower_key).second) {
            results.push_back({std::move(word), combined_prob});
        }
    }

    jobjectArray out = env->NewObjectArray(static_cast<jsize>(results.size()), string_class, nullptr);
    for (size_t i = 0; i < results.size(); ++i) {
        std::ostringstream oss;
        oss << results[i].word << "\t" << results[i].prob;
        jstring item = env->NewStringUTF(oss.str().c_str());
        env->SetObjectArrayElement(out, static_cast<jsize>(i), item);
        env->DeleteLocalRef(item);
    }
    return out;
}

JNIEXPORT jobjectArray JNICALL
Java_de_teamknowledge_myboard_llm_MyboardLlmNative_nativePredictPrefixWords(
    JNIEnv * env,
    jobject /*thiz*/,
    jstring jContextBeforeWordUtf8,
    jstring jPrefixUtf8,
    jint maxWords,
    jint maxSubwordsPerWord
) {
    std::lock_guard<std::mutex> lock(g_engine.mu);

    jclass string_class = env->FindClass("java/lang/String");
    if (g_engine.ctx == nullptr || g_engine.vocab == nullptr || maxWords <= 0) {
        return env->NewObjectArray(0, string_class, nullptr);
    }

    const std::string prefix_raw = jstring_to_utf8(env, jPrefixUtf8);
    if (prefix_raw.empty()) {
        return env->NewObjectArray(0, string_class, nullptr);
    }
    const std::string prefix_stripped = to_umlaut_stripped_lower_key(prefix_raw);

    const auto start_tp = Clock::now();
    std::string context = jstring_to_utf8(env, jContextBeforeWordUtf8);
    bool expect_leading_space = false;
    if (!context.empty() && context.back() == ' ') {
        expect_leading_space = true;
        while (!context.empty() && context.back() == ' ') {
            context.pop_back();
        }
    }

    std::vector<llama_token> prompt_tokens = tokenize_locked(context, true);
    if (!sync_kv_and_logits_locked(std::move(prompt_tokens))) {
        return env->NewObjectArray(0, string_class, nullptr);
    }

    const size_t base_len = g_engine.cached_tokens.size();
    const int32_t clamped_max_words = std::clamp(static_cast<int32_t>(maxWords), 1, 8);
    const int32_t clamped_subwords = std::clamp(static_cast<int32_t>(maxSubwordsPerWord), 1, 3);

    auto top_scan = top_k_probs(g_engine.cached_logits.data(), g_engine.vocab_size, kTopKPrefixScan);

    struct PredictedWord {
        std::string word;
        float prob;
    };
    std::vector<PredictedWord> results;
    std::unordered_set<std::string> seen_lower;
    int32_t extended_count = 0;

    auto try_emit_token = [&](llama_token tok, float prob, std::string word) {
        float combined_prob = prob;
        if (clamped_subwords > 1 && extended_count < 3 && (base_len + static_cast<size_t>(clamped_subwords) < static_cast<size_t>(g_engine.n_ctx))) {
            auto elapsed_ms = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - start_tp).count();
            if (elapsed_ms < kSoftDeadlineMs - 30) {
                ++extended_count;
                std::vector<llama_token> ext_tokens = {tok};
                int32_t cur_pos = static_cast<int32_t>(base_len);
                int32_t last_idx = -1;
                bool ok = decode_range_locked(ext_tokens, cur_pos, false, last_idx);
                cur_pos += 1;
                for (int32_t step = 1; ok && step < clamped_subwords; ++step) {
                    const float * step_logits = llama_get_logits_ith(g_engine.ctx, last_idx);
                    if (step_logits == nullptr) break;
                    auto best1 = top_k_probs(step_logits, g_engine.vocab_size, 1);
                    if (best1.empty()) break;
                    llama_token next_tok = best1[0].first;
                    float next_prob = best1[0].second;
                    if (llama_vocab_is_eog(g_engine.vocab, next_tok) || next_prob < 0.35f) break;
                    std::string next_piece = token_to_piece_locked(next_tok);
                    if (next_piece.empty() || is_ascii_space_or_newline(static_cast<unsigned char>(next_piece[0]))) {
                        break;
                    }
                    if (!is_word_byte_or_utf8_letter(next_piece)) break;
                    word += next_piece;
                    combined_prob *= next_prob;
                    if (step + 1 < clamped_subwords) {
                        std::vector<llama_token> one = {next_tok};
                        ok = decode_range_locked(one, cur_pos, false, last_idx);
                        cur_pos += 1;
                    }
                }
                rollback_kv_to_locked(base_len);
            }
        }

        std::string final_lower = to_ascii_lower_key(word);
        if (seen_lower.insert(final_lower).second) {
            results.push_back({std::move(word), combined_prob});
        }
    };

    // Pass 1: Exact umlaut-stripped prefix matches (also catches `ubrig` -> `übrigens`, `Platzch` -> `Plätzchen`)
    for (const auto & [tok, prob] : top_scan) {
        if (static_cast<int32_t>(results.size()) >= clamped_max_words) break;
        if (llama_vocab_is_eog(g_engine.vocab, tok)) continue;
        if (prob < 0.0005f) break;

        std::string piece = token_to_piece_locked(tok);
        if (piece.empty()) continue;

        bool starts_with_space = is_ascii_space_or_newline(static_cast<unsigned char>(piece[0]));
        if (expect_leading_space && !starts_with_space) continue;
        if (piece.find('\n') != std::string::npos || piece.find('\r') != std::string::npos) continue;

        std::string word = strip_leading_spaces(piece);
        if (!is_word_byte_or_utf8_letter(word)) continue;

        std::string word_stripped = to_umlaut_stripped_lower_key(word);
        if (word_stripped.size() < prefix_stripped.size() ||
            word_stripped.compare(0, prefix_stripped.size(), prefix_stripped) != 0) {
            continue;
        }
        try_emit_token(tok, prob, std::move(word));
    }

    // Pass 2: 1-edit fuzzy logit rescue (zero extra forward passes) when exact prefix matches are sparse
    if (static_cast<int32_t>(results.size()) < clamped_max_words && prefix_stripped.size() >= 4) {
        for (const auto & [tok, prob] : top_scan) {
            if (static_cast<int32_t>(results.size()) >= clamped_max_words) break;
            if (llama_vocab_is_eog(g_engine.vocab, tok)) continue;
            if (prob < 0.0002f) break;

            std::string piece = token_to_piece_locked(tok);
            if (piece.empty()) continue;

            bool starts_with_space = is_ascii_space_or_newline(static_cast<unsigned char>(piece[0]));
            if (expect_leading_space && !starts_with_space) continue;
            if (piece.find('\n') != std::string::npos || piece.find('\r') != std::string::npos) continue;

            std::string word = strip_leading_spaces(piece);
            if (!is_word_byte_or_utf8_letter(word)) continue;

            std::string word_stripped = to_umlaut_stripped_lower_key(word);
            if (!matches_fuzzy_prefix_one_edit(prefix_stripped, word_stripped)) {
                continue;
            }
            try_emit_token(tok, prob, std::move(word));
        }
    }

    jobjectArray out = env->NewObjectArray(static_cast<jsize>(results.size()), string_class, nullptr);
    for (size_t i = 0; i < results.size(); ++i) {
        std::ostringstream oss;
        oss << results[i].word << "\t" << results[i].prob;
        jstring item = env->NewStringUTF(oss.str().c_str());
        env->SetObjectArrayElement(out, static_cast<jsize>(i), item);
        env->DeleteLocalRef(item);
    }
    return out;
}

JNIEXPORT jfloatArray JNICALL
Java_de_teamknowledge_myboard_llm_MyboardLlmNative_nativeScoreCandidates(
    JNIEnv * env,
    jobject /*thiz*/,
    jstring jContextBeforeWordUtf8,
    jobjectArray jCandidates
) {
    std::lock_guard<std::mutex> lock(g_engine.mu);

    const jsize count = (jCandidates != nullptr) ? env->GetArrayLength(jCandidates) : 0;
    jfloatArray out = env->NewFloatArray(count);
    if (count == 0) return out;

    std::vector<float> scores(static_cast<size_t>(count), -100.0f);
    if (g_engine.ctx == nullptr || g_engine.vocab == nullptr) {
        env->SetFloatArrayRegion(out, 0, count, scores.data());
        return out;
    }

    const auto start_tp = Clock::now();
    std::string context = jstring_to_utf8(env, jContextBeforeWordUtf8);
    bool add_leading_space = false;
    if (!context.empty() && context.back() == ' ') {
        add_leading_space = true;
        while (!context.empty() && context.back() == ' ') {
            context.pop_back();
        }
    }

    std::vector<llama_token> prompt_tokens = tokenize_locked(context, true);
    if (!sync_kv_and_logits_locked(std::move(prompt_tokens))) {
        env->SetFloatArrayRegion(out, 0, count, scores.data());
        return out;
    }

    const size_t base_len = g_engine.cached_tokens.size();
    const double base_lse = compute_log_sum_exp(g_engine.cached_logits.data(), g_engine.vocab_size);

    for (jsize i = 0; i < count; ++i) {
        auto elapsed_ms = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - start_tp).count();
        if (i > 0 && elapsed_ms >= kSoftDeadlineMs) {
            break;
        }

        auto jCand = static_cast<jstring>(env->GetObjectArrayElement(jCandidates, i));
        std::string cand = jstring_to_utf8(env, jCand);
        env->DeleteLocalRef(jCand);
        if (cand.empty()) continue;

        std::string surface = add_leading_space ? (" " + cand) : cand;
        std::vector<llama_token> cand_tokens = tokenize_locked(surface, false);
        if (cand_tokens.empty()) continue;
        if (cand_tokens.size() > static_cast<size_t>(kMaxCandidateTokens)) {
            cand_tokens.resize(static_cast<size_t>(kMaxCandidateTokens));
        }

        // First token log-probability is FREE from cached base logits (0 forward passes for 1-token words!).
        llama_token t0 = cand_tokens[0];
        if (t0 < 0 || t0 >= g_engine.vocab_size) continue;
        double total_logp = static_cast<double>(g_engine.cached_logits[static_cast<size_t>(t0)]) - base_lse;

        if (cand_tokens.size() > 1 && base_len + cand_tokens.size() < static_cast<size_t>(g_engine.n_ctx)) {
            // Evaluate prefix tokens [0 .. k-2] in a single batch and read logits for [1 .. k-1].
            std::vector<llama_token> prefix(cand_tokens.begin(), cand_tokens.end() - 1);
            int32_t last_idx = -1;
            if (decode_range_locked(prefix, static_cast<int32_t>(base_len), true, last_idx)) {
                for (size_t k = 0; k < prefix.size(); ++k) {
                    const float * step_logits = llama_get_logits_ith(g_engine.ctx, static_cast<int32_t>(k));
                    if (step_logits == nullptr) {
                        total_logp = -100.0;
                        break;
                    }
                    llama_token next_tok = cand_tokens[k + 1];
                    if (next_tok < 0 || next_tok >= g_engine.vocab_size) {
                        total_logp = -100.0;
                        break;
                    }
                    double step_lse = compute_log_sum_exp(step_logits, g_engine.vocab_size);
                    total_logp += static_cast<double>(step_logits[next_tok]) - step_lse;
                }
                rollback_kv_to_locked(base_len);
            }
        }

        // Gentle subword length normalization so multi-token German compounds are scored fairly.
        const double denom = std::pow(static_cast<double>(cand_tokens.size()), 0.70);
        scores[static_cast<size_t>(i)] = static_cast<float>(total_logp / denom);
    }

    env->SetFloatArrayRegion(out, 0, count, scores.data());
    return out;
}

} // extern "C"
