#include <jni.h>
#include <string>
#include <vector>
#include <cstdio>
#include <cstring>
#include <strings.h>
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "JideASR", __VA_ARGS__)
#include "tinyasr.h"

// Extract "text" fields from tinyasr JSON word arrays and join them.
// Chinese units are per-character: join directly; add a space only between
// two ASCII alphanumeric runs (English words inside Chinese speech).
static std::string extractText(const char* json) {
    std::string out;
    if (!json) return out;
    const char* p = json;
    while ((p = strstr(p, "\"text\"")) != nullptr) {
        p = strchr(p + 6, ':');
        if (!p) break;
        p++;
        while (*p == ' ' || *p == '\t') p++;
        if (*p != '"') continue;
        p++;
        std::string word;
        while (*p && *p != '"') {
            if (*p == '\\' && p[1]) {
                p++;
                if (*p == 'n') word += '\n';
                else if (*p == 't') word += '\t';
                else if (*p == 'u') {
                    // minimal \uXXXX -> UTF-8
                    unsigned code = 0;
                    for (int i = 1; i <= 4 && p[i]; i++) {
                        char c = p[i]; code <<= 4;
                        if (c >= '0' && c <= '9') code += c - '0';
                        else if (c >= 'a' && c <= 'f') code += c - 'a' + 10;
                        else if (c >= 'A' && c <= 'F') code += c - 'A' + 10;
                    }
                    p += 4;
                    if (code < 0x80) word += (char)code;
                    else if (code < 0x800) { word += (char)(0xC0 | (code >> 6)); word += (char)(0x80 | (code & 0x3F)); }
                    else { word += (char)(0xE0 | (code >> 12)); word += (char)(0x80 | ((code >> 6) & 0x3F)); word += (char)(0x80 | (code & 0x3F)); }
                } else word += *p;
                p++;
            } else { word += *p; p++; }
        }
        if (!word.empty()) {
            if (!out.empty() && word != "\n" && word != "\n\n") {
                char last = out.back(), first = word[0];
                bool lastAlnum = (last >= '0' && last <= '9') || (last >= 'a' && last <= 'z') || (last >= 'A' && last <= 'Z');
                bool firstAlnum = (first >= '0' && first <= '9') || (first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z');
                if (lastAlnum && firstAlnum) out += ' ';
            }
            out += word;
        }
        if (*p) p++;
    }
    return out;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_vinci_tinyrecorder_MainActivity_nativeTranscribe(JNIEnv* env, jobject, jstring modelPath, jstring vadPath, jstring paraPath, jfloatArray pcm) {
    const char* mp = env->GetStringUTFChars(modelPath, nullptr);
    const char* vp = env->GetStringUTFChars(vadPath, nullptr);
    const char* pp = paraPath ? env->GetStringUTFChars(paraPath, nullptr) : nullptr;
    char err[512] = {0};
    tinyasr_models* m = tinyasr_load_file(mp, vp, err, sizeof err);
    std::string result;
    if (!m) {
        result = std::string("模型加载失败: ") + err;
    } else {
        if (pp && pp[0]) { char e2[256] = {0}; tinyasr_set_para_file(m, pp, e2, sizeof e2); }
        tinyasr_set_threads(m, 2);
        // 语言码以模型实际清单为准：优先 zh-Hans，其次任一 zh*，再退第一个
        const char* lang = "zh-Hans";
        uint32_t nl = tinyasr_lang_count(m);
        bool hasZhHans = false; const char* firstZh = nullptr; const char* first = nullptr;
        for (uint32_t i = 0; i < nl; i++) {
            const char* l = tinyasr_lang(m, i);
            if (!l) continue;
            if (!first) first = l;
            if (strcasecmp(l, "zh-Hans") == 0) hasZhHans = true;
            if (!firstZh && strncasecmp(l, "zh", 2) == 0) firstZh = l;
            LOGI("model lang[%u]=%s", i, l);
        }
        if (!hasZhHans) lang = firstZh ? firstZh : (first ? first : "zh-Hans");
        LOGI("transcribe lang=%s samples=%d", lang, (int)env->GetArrayLength(pcm));
        tinyasr_file* f = tinyasr_file_new(m, lang, 0, err, sizeof err);
        if (!f) {
            result = std::string("转写初始化失败: ") + err;
        } else {
            jsize n = env->GetArrayLength(pcm);
            std::vector<float> buf(16000);
            for (jsize off = 0; off < n; off += 16000) {
                jsize chunk = n - off < 16000 ? n - off : 16000;
                env->GetFloatArrayRegion(pcm, off, chunk, buf.data());
                tinyasr_file_push(f, buf.data(), (size_t)chunk);
                const char* j;
                while ((j = tinyasr_file_next(f)) != nullptr) { LOGI("piece json=%s", j); result += extractText(j); }
            }
            tinyasr_file_finish(f);
            const char* j;
            while ((j = tinyasr_file_next(f)) != nullptr) { LOGI("final json=%s", j); result += extractText(j); }
            LOGI("result chars=%d", (int)result.size());
            tinyasr_file_free(f);
        }
        tinyasr_free(m);
    }
    env->ReleaseStringUTFChars(modelPath, mp);
    env->ReleaseStringUTFChars(vadPath, vp);
    if (pp) env->ReleaseStringUTFChars(paraPath, pp);
    return env->NewStringUTF(result.c_str());
}
