// 「记得」本地小模型 JNI 推理引擎：llama.cpp（锁定 v1.2.0，见 CMakeLists.txt）+ GGUF。
//
// 边界（定版方案 §二/§三.A）：
// - 只做纯文本生成：读 TinyASR 转写结果产出候选 JSON，绝不碰数据库/提醒/文件系统；
// - 上下文 4096、贪心采样（温度 0）；与 TinyASR 同 .so、符号不冲突，只构建 arm64-v8a；
// - 可取消：atomic 标志在每个 token 与 ggml abort 回调中检查（超时由 Java 侧触发 cancel）；
// - UTF-8 正确拼装：Java 字符串手工编为标准 UTF-8 送入分词器，生成字节流整体累积后
//   再解码回 UTF-16（token 边界可能切断多字节字符，逐 token 转 String 会乱码）；
// - 资源可靠释放：handle 析构顺序 sampler -> ctx -> model；JNI 异常一律检查并转 lastError。
#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "JideLLM", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "JideLLM", __VA_ARGS__)

namespace {

struct LlmHandle {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    llama_sampler * smpl = nullptr;
    std::atomic<bool> cancel{false};
    std::mutex mutex;          // 串行化 generate/free，防并发释放
    std::string lastError;
    int nCtx = 4096;

    ~LlmHandle() {
        if (smpl) llama_sampler_free(smpl);
        if (ctx) llama_free(ctx);
        if (model) llama_model_free(model);
    }
};

std::once_flag g_backendOnce;
void ensureBackend() {
    std::call_once(g_backendOnce, []() { llama_backend_init(); });
}

bool abortCallback(void * data) {
    auto * h = static_cast<LlmHandle *>(data);
    return h != nullptr && h->cancel.load();
}

// Java UTF-16 -> 标准 UTF-8（处理代理对；GetStringUTFChars 是 modified UTF-8，不能直接用）
std::string jstringToUtf8(JNIEnv * env, jstring s) {
    std::string out;
    if (!s) return out;
    const jchar * chars = env->GetStringChars(s, nullptr);
    if (!chars) return out;
    jsize n = env->GetStringLength(s);
    out.reserve(n * 2);
    for (jsize i = 0; i < n; i++) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < n
                && chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
            cp = 0x10000 + ((cp - 0xD800) << 10) + (chars[i + 1] - 0xDC00);
            i++;
        }
        if (cp < 0x80) {
            out += static_cast<char>(cp);
        } else if (cp < 0x800) {
            out += static_cast<char>(0xC0 | (cp >> 6));
            out += static_cast<char>(0x80 | (cp & 0x3F));
        } else if (cp < 0x10000) {
            out += static_cast<char>(0xE0 | (cp >> 12));
            out += static_cast<char>(0x80 | ((cp >> 6) & 0x3F));
            out += static_cast<char>(0x80 | (cp & 0x3F));
        } else {
            out += static_cast<char>(0xF0 | (cp >> 18));
            out += static_cast<char>(0x80 | ((cp >> 12) & 0x3F));
            out += static_cast<char>(0x80 | ((cp >> 6) & 0x3F));
            out += static_cast<char>(0x80 | (cp & 0x3F));
        }
    }
    env->ReleaseStringChars(s, chars);
    return out;
}

// 标准 UTF-8 -> Java UTF-16（非法字节跳过，不让坏输出拖垮 JNI）
jstring utf8ToJstring(JNIEnv * env, const std::string & s) {
    std::vector<jchar> out;
    out.reserve(s.size());
    size_t i = 0;
    while (i < s.size()) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        uint32_t cp = 0;
        size_t len = 0;
        if (c < 0x80) { cp = c; len = 1; }
        else if ((c & 0xE0) == 0xC0) { cp = c & 0x1F; len = 2; }
        else if ((c & 0xF0) == 0xE0) { cp = c & 0x0F; len = 3; }
        else if ((c & 0xF8) == 0xF0) { cp = c & 0x07; len = 4; }
        else { i++; continue; }
        if (i + len > s.size()) break;  // 末尾截断的多字节字符丢弃
        bool ok = true;
        for (size_t k = 1; k < len; k++) {
            unsigned char cc = static_cast<unsigned char>(s[i + k]);
            if ((cc & 0xC0) != 0x80) { ok = false; break; }
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (!ok) { i++; continue; }
        i += len;
        if (cp < 0x10000) {
            out.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            out.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
    }
    return env->NewString(out.data(), static_cast<jsize>(out.size()));
}

// 把 tokens 以 pos0 为起点填入 batch，仅最后一个输出 logits
bool batchSetTokens(llama_batch_ext * batch, const llama_token * tokens,
                    int32_t nTokens, llama_pos pos0) {
    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < nTokens; i++) {
        int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
        if (idx < 0) return false;
        llama_pos pos = pos0 + i;
        if (!llama_batch_ext_set_pos(batch, idx, &pos)) return false;
    }
    return llama_batch_ext_set_output_logits(batch, nTokens - 1, true);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_vinci_tinyrecorder_LlmEngine_nativeLoad(
        JNIEnv * env, jobject, jstring modelPath, jint nCtx, jint threads) {
    ensureBackend();
    std::string path = jstringToUtf8(env, modelPath);
    if (env->ExceptionCheck()) { env->ExceptionClear(); return 0; }
    auto * h = new LlmHandle();
    h->nCtx = nCtx > 0 ? nCtx : 4096;

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;  // 纯 CPU，手机无可用 GPU 后端时最稳
    h->model = llama_model_load_from_file(path.c_str(), mp);
    if (!h->model) {
        LOGE("model load failed: %s", path.c_str());
        delete h;
        return 0;
    }
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = static_cast<uint32_t>(h->nCtx);
    cp.n_batch = 512;
    cp.n_ubatch = 512;
    cp.n_seq_max = 1;
    cp.n_threads = threads > 0 ? threads : 4;
    cp.n_threads_batch = cp.n_threads;
    cp.embeddings = false;
    cp.abort_callback = abortCallback;
    cp.abort_callback_data = h;
    h->ctx = llama_init_from_model(h->model, cp);
    if (!h->ctx) {
        LOGE("context init failed (n_ctx=%d)", h->nCtx);
        delete h;
        return 0;
    }
    auto sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    h->smpl = llama_sampler_chain_init(sparams);
    if (!h->smpl) { delete h; return 0; }
    llama_sampler_chain_add(h->smpl, llama_sampler_init_greedy());  // 温度 0
    LOGI("loaded %s n_ctx=%d threads=%d llama=%s", path.c_str(), h->nCtx,
         cp.n_threads, llama_version());
    return reinterpret_cast<jlong>(h);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_vinci_tinyrecorder_LlmEngine_nativeGenerate(
        JNIEnv * env, jobject, jlong handle, jstring prompt, jint maxTokens) {
    auto * h = reinterpret_cast<LlmHandle *>(handle);
    if (!h || !h->ctx || !h->model) return nullptr;
    std::lock_guard<std::mutex> lock(h->mutex);
    h->cancel.store(false);
    h->lastError.clear();

    std::string promptUtf8 = jstringToUtf8(env, prompt);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        h->lastError = "prompt conversion failed";
        return nullptr;
    }
    const llama_vocab * vocab = llama_model_get_vocab(h->model);
    int32_t nPrompt = -llama_tokenize(vocab, promptUtf8.c_str(),
                                      static_cast<int32_t>(promptUtf8.size()),
                                      nullptr, 0, false, true);
    if (nPrompt <= 0) { h->lastError = "tokenize failed"; return nullptr; }
    if (nPrompt + maxTokens > h->nCtx) {
        h->lastError = "prompt too long: " + std::to_string(nPrompt)
                + " tokens + " + std::to_string(maxTokens)
                + " > n_ctx " + std::to_string(h->nCtx);
        return nullptr;
    }
    std::vector<llama_token> tokens(nPrompt);
    if (llama_tokenize(vocab, promptUtf8.c_str(),
                       static_cast<int32_t>(promptUtf8.size()),
                       tokens.data(), nPrompt, false, true) < 0) {
        h->lastError = "tokenize failed";
        return nullptr;
    }

    llama_memory_clear(llama_get_memory(h->ctx), true);
    llama_sampler_reset(h->smpl);
    llama_batch_ext * batch = llama_batch_ext_init(h->ctx);
    if (!batch) { h->lastError = "batch init failed"; return nullptr; }

    std::string out;
    std::string error;
    // prompt 分块 prefill（每块 ≤ n_batch），只有最后一块需要 logits
    const int32_t chunk = 512;
    llama_pos pos = 0;
    for (int32_t off = 0; off < nPrompt && error.empty(); off += chunk) {
        if (h->cancel.load()) { error = "cancelled"; break; }
        int32_t n = std::min(chunk, nPrompt - off);
        if (!batchSetTokens(batch, tokens.data() + off, n, pos)) {
            error = "batch fill failed";
            break;
        }
        if (llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            error = h->cancel.load() ? "cancelled" : "prompt decode failed";
            break;
        }
        pos += n;
    }
    // 贪心生成
    for (int32_t i = 0; i < maxTokens && error.empty(); i++) {
        if (h->cancel.load()) { error = "cancelled"; break; }
        llama_token id = llama_sampler_sample(h->smpl, h->ctx, -1);
        if (llama_vocab_is_eog(vocab, id)) break;
        char buf[256];
        int32_t n = llama_token_to_piece(vocab, id, buf, sizeof(buf), 0, false);
        if (n < 0) {  // piece 超长：扩容重试一次
            std::vector<char> big(-n);
            n = llama_token_to_piece(vocab, id, big.data(),
                                     static_cast<int32_t>(big.size()), 0, false);
            if (n > 0) out.append(big.data(), n);
        } else {
            out.append(buf, n);
        }
        if (!batchSetTokens(batch, &id, 1, pos)) { error = "batch fill failed"; break; }
        if (llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            error = h->cancel.load() ? "cancelled" : "decode failed";
            break;
        }
        pos += 1;
    }
    llama_batch_ext_free(batch);
    if (!error.empty()) {
        h->lastError = error;
        LOGE("generate failed: %s", error.c_str());
        return nullptr;
    }
    LOGI("generated %zu bytes, prompt %d tokens", out.size(), nPrompt);
    jstring result = utf8ToJstring(env, out);
    if (env->ExceptionCheck()) { env->ExceptionClear(); h->lastError = "result conversion failed"; return nullptr; }
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_vinci_tinyrecorder_LlmEngine_nativeCancel(JNIEnv *, jobject, jlong handle) {
    auto * h = reinterpret_cast<LlmHandle *>(handle);
    if (h) h->cancel.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_vinci_tinyrecorder_LlmEngine_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto * h = reinterpret_cast<LlmHandle *>(handle);
    if (!h) return;
    h->cancel.store(true);
    {
        std::lock_guard<std::mutex> lock(h->mutex);  // 等正在进行的 generate 退出
    }
    delete h;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_vinci_tinyrecorder_LlmEngine_nativeLastError(JNIEnv * env, jobject, jlong handle) {
    auto * h = reinterpret_cast<LlmHandle *>(handle);
    if (!h) return env->NewStringUTF("");
    std::lock_guard<std::mutex> lock(h->mutex);
    return utf8ToJstring(env, h->lastError);
}
