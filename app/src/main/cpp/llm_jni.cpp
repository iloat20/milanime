// 可选小 LLM 增强包 JNI：llama.cpp 纯 CPU 本地推理，只暴露模型加载 / 候选平均 log-prob 打分 / 释放。
// 不联网、不写任何输入内容到磁盘；由 Kotlin 侧 MiniIME-llm 单线程调用。
#include <jni.h>
#include <android/log.h>
#include <llama.h>
#include <cmath>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

namespace {
constexpr const char* TAG = "MiniIME-llm";
constexpr jfloat kScoreError = -1e30f;

void quiet_log(enum ggml_log_level, const char*, void*) {}

struct LlmHandle {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    const llama_vocab* vocab = nullptr;
    int n_ctx = 512;
    int n_vocab = 0;
    std::mutex mu;
};

std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* p = env->GetStringUTFChars(s, nullptr);
    if (!p) return {};
    std::string out(p);
    env->ReleaseStringUTFChars(s, p);
    return out;
}

bool tokenize(const llama_vocab* vocab, const std::string& text, bool add_special,
              std::vector<llama_token>& out, int max_tokens) {
    if (!vocab || text.empty()) return false;
    int n = llama_tokenize(vocab, text.data(), (int) text.size(), nullptr, 0, add_special, true);
    if (n < 0) n = -n;
    if (n == 0 || n > max_tokens) {
        if (n > max_tokens) return false;
        return false;
    }
    out.resize((size_t) n);
    int rc = llama_tokenize(vocab, text.data(), (int) text.size(), out.data(), n, add_special, true);
    if (rc < 0 || rc > n) return false;
    out.resize((size_t) rc);
    return !out.empty();
}

int32_t decode_tokens(llama_context* ctx, const llama_token* tokens, int n, int start_pos) {
    if (n <= 0) return -1;
    llama_batch batch = llama_batch_init(n, 0, 1);
    batch.n_tokens = n;
    for (int i = 0; i < n; ++i) {
        batch.token[i] = tokens[i];
        batch.pos[i] = start_pos + i;
        batch.n_seq_id[i] = 1;
        batch.seq_id[i][0] = 0;
        batch.logits[i] = (i == n - 1) ? 1 : 0;
    }
    int32_t rc = llama_decode(ctx, batch);
    llama_batch_free(batch);
    return rc;
}

float log_softmax_token(const float* logits, int n_vocab, llama_token tok) {
    if (!logits || tok < 0 || tok >= n_vocab) return logf(1e-30f);
    float mx = logits[0];
    for (int i = 1; i < n_vocab; ++i) {
        if (logits[i] > mx) mx = logits[i];
    }
    double sum = 0.0;
    for (int i = 0; i < n_vocab; ++i) {
        sum += exp((double) (logits[i] - mx));
    }
    return (logits[tok] - mx) - (float) log(sum);
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_miniime_LlmNative_nativeLoadModel(JNIEnv* env, jclass, jstring jpath, jint n_ctx, jint threads) {
    std::string path = jstr(env, jpath);
    if (path.empty()) return 0;
    static std::once_flag init_once;
    std::call_once(init_once, []() {
        llama_log_set(quiet_log, nullptr);
        llama_backend_init();
    });

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    mp.check_tensors = false;
    llama_model* model = llama_model_load_from_file(path.c_str(), mp);
    if (!model) {
        __android_log_print(ANDROID_LOG_WARN, TAG, "model load failed");
        return 0;
    }
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) (n_ctx > 0 ? n_ctx : 512);
    cp.n_batch = cp.n_ctx;
    cp.n_ubatch = cp.n_ctx < 128 ? cp.n_ctx : 128;
    cp.n_threads = threads > 0 ? threads : 2;
    cp.n_threads_batch = cp.n_threads;
    cp.n_seq_max = 1;
    cp.no_perf = true;
    llama_context* ctx = llama_init_from_model(model, cp);
    if (!ctx) {
        llama_model_free(model);
        __android_log_print(ANDROID_LOG_WARN, TAG, "context init failed");
        return 0;
    }
    auto* h = new LlmHandle();
    h->model = model;
    h->ctx = ctx;
    h->vocab = llama_model_get_vocab(model);
    h->n_ctx = (int) cp.n_ctx;
    h->n_vocab = llama_vocab_n_tokens(h->vocab);
    return reinterpret_cast<jlong>(h);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_example_miniime_LlmNative_nativeScoreCandidates(JNIEnv* env, jclass, jlong handle, jstring jprompt, jobjectArray jcandidates) {
    auto* h = reinterpret_cast<LlmHandle*>(handle);
    jsize n_cand = jcandidates ? env->GetArrayLength(jcandidates) : 0;
    if (n_cand > 8) n_cand = 8;
    jfloatArray result = env->NewFloatArray(n_cand > 0 ? n_cand : 1);
    if (!result) return nullptr;
    std::vector<jfloat> out((size_t) (n_cand > 0 ? n_cand : 1), kScoreError);
    if (!h || !h->ctx || !h->vocab || !jprompt || n_cand <= 0) {
        env->SetFloatArrayRegion(result, 0, (jsize) out.size(), out.data());
        return result;
    }
    std::string prompt = jstr(env, jprompt);
    if (prompt.empty()) {
        env->SetFloatArrayRegion(result, 0, (jsize) out.size(), out.data());
        return result;
    }

    std::lock_guard<std::mutex> lock(h->mu);
    const int max_cand = 16;
    std::vector<llama_token> ptoks;
    if (!tokenize(h->vocab, prompt, true, ptoks, h->n_ctx - 8)) {
        env->SetFloatArrayRegion(result, 0, (jsize) out.size(), out.data());
        return result;
    }
    // 预留最长候选的 token 空间；上下文过长时从左侧截断，保留 prompt 尾部
    int max_prompt = h->n_ctx - max_cand - 2;
    if (max_prompt < 8) {
        env->SetFloatArrayRegion(result, 0, (jsize) out.size(), out.data());
        return result;
    }
    if ((int) ptoks.size() > max_prompt) ptoks.erase(ptoks.begin(), ptoks.end() - max_prompt);
    int n_prompt = (int) ptoks.size();

    // prompt 只前向一次并复制末位 logits；之后每个候选只解码自身 token 并从 KV 回滚候选段。
    llama_memory_clear(llama_get_memory(h->ctx), true);
    if (decode_tokens(h->ctx, ptoks.data(), n_prompt, 0) != 0) {
        env->SetFloatArrayRegion(result, 0, (jsize) out.size(), out.data());
        return result;
    }
    const int n_vocab = h->n_vocab;
    std::vector<float> prompt_logits((size_t) n_vocab);
    {
        const float* logits = llama_get_logits_ith(h->ctx, -1);
        if (!logits) {
            env->SetFloatArrayRegion(result, 0, (jsize) out.size(), out.data());
            return result;
        }
        memcpy(prompt_logits.data(), logits, (size_t) n_vocab * sizeof(float));
    }

    llama_memory_t mem = llama_get_memory(h->ctx);
    for (jsize ci = 0; ci < n_cand; ++ci) {
        jstring jc = reinterpret_cast<jstring>(env->GetObjectArrayElement(jcandidates, ci));
        std::string candidate = jstr(env, jc);
        if (jc) env->DeleteLocalRef(jc);
        if (candidate.empty()) continue;
        std::vector<llama_token> ctoks;
        if (!tokenize(h->vocab, candidate, false, ctoks, max_cand) || ctoks.empty()) continue;
        float total = log_softmax_token(prompt_logits.data(), n_vocab, ctoks[0]);
        bool ok = std::isfinite(total) && total > -1e20f;
        for (size_t i = 1; ok && i < ctoks.size(); ++i) {
            if (decode_tokens(h->ctx, &ctoks[i - 1], 1, n_prompt + (int) i - 1) != 0) {
                ok = false;
                break;
            }
            const float* logits = llama_get_logits_ith(h->ctx, -1);
            float lp = log_softmax_token(logits, n_vocab, ctoks[i]);
            if (!std::isfinite(lp) || lp < -1e20f) { ok = false; break; }
            total += lp;
        }
        // 回滚候选自己的 KV 段，让下一个候选复用 prompt KV
        llama_memory_seq_rm(mem, 0, n_prompt, -1);
        if (ok) out[(size_t) ci] = total / (float) ctoks.size();
    }
    env->SetFloatArrayRegion(result, 0, (jsize) out.size(), out.data());
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_miniime_LlmNative_nativeUnloadModel(JNIEnv*, jclass, jlong handle) {
    auto* h = reinterpret_cast<LlmHandle*>(handle);
    if (!h) return;
    {
        std::lock_guard<std::mutex> lock(h->mu);
        if (h->ctx) llama_free(h->ctx);
        if (h->model) llama_model_free(h->model);
        h->ctx = nullptr;
        h->model = nullptr;
        h->vocab = nullptr;
    }
    delete h;
}
