package com.vinci.tinyrecorder;

import java.io.File;

/**
 * llama.cpp + GGUF 本地推理引擎的 Java/JNI 封装（定版方案 §三.A）。
 *
 * - 与 TinyASR 共用同一个 libtinyrecorder.so（CMake 静态链接 llama/ggml），
 *   符号前缀 Java_com_vinci_tinyrecorder_LlmEngine_*，与 ASR 无冲突；只构建 arm64-v8a。
 * - 上下文固定 4096、贪心采样（温度 0）；模型文件独立下载，不进 APK。
 * - generate 在调用线程同步执行，必须由串行队列调用（与 ASR 互斥，不同时高负载）；
 *   cancel() 可从任意线程调用，native 在每个 token 与 decode 中止回调里检查。
 * - 超时由调用方负责：到时调用 cancel()，generate 返回 null 且 lastError 含 cancelled。
 */
public final class LlmEngine implements AutoCloseable {
    static { System.loadLibrary("tinyrecorder"); }

    public static final int N_CTX = 4096;
    /** llama.cpp 锁定版本（CMake FetchContent 同步锁定，改一处必须改两处）。 */
    public static final String LLAMA_CPP_VERSION = "v1.2.0";

    private final File modelFile;
    private final String originLabel;
    private long handle = 0;
    private volatile boolean generating = false;

    public LlmEngine(File modelFile, String originLabel) {
        this.modelFile = modelFile;
        this.originLabel = originLabel;
    }

    public String originLabel() { return originLabel; }
    public File modelFile() { return modelFile; }
    public boolean isLoaded() { return handle != 0; }
    public boolean isGenerating() { return generating; }

    static int defaultThreads() {
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(2, Math.min(4, cores));
    }

    /** 加载模型（幂等）。失败抛 MODEL_LOAD_FAILED，调用方回退 LocalOrganizer。 */
    public synchronized void load() throws OrganizeTypes.OrganizeException {
        if (handle != 0) return;
        if (modelFile == null || !modelFile.exists() || modelFile.length() == 0)
            throw new OrganizeTypes.OrganizeException(
                    OrganizeTypes.Failure.MODEL_NOT_DOWNLOADED,
                    "模型文件不存在: " + (modelFile == null ? "null" : modelFile.getName()));
        long h = nativeLoad(modelFile.getAbsolutePath(), N_CTX, defaultThreads());
        if (h == 0)
            throw new OrganizeTypes.OrganizeException(
                    OrganizeTypes.Failure.MODEL_LOAD_FAILED,
                    "llama.cpp 加载失败（文件损坏或内存不足）: " + modelFile.getName());
        handle = h;
    }

    /**
     * 同步生成。prompt 为完整 ChatML 文本。
     * @return 生成文本；取消/超时/原生错误时抛 OrganizeException（failure 区分原因）
     */
    public String generate(String prompt, int maxTokens)
            throws OrganizeTypes.OrganizeException {
        load();
        generating = true;
        try {
            String out = nativeGenerate(handle, prompt, maxTokens);
            if (out == null) {
                String err = nativeLastError(handle);
                if (err != null && err.contains("cancelled"))
                    throw new OrganizeTypes.OrganizeException(
                            OrganizeTypes.Failure.CANCELLED, "生成已取消");
                throw new OrganizeTypes.OrganizeException(
                        OrganizeTypes.Failure.NATIVE_ERROR,
                        err == null || err.isEmpty() ? "native 生成失败" : err);
            }
            return out;
        } finally {
            generating = false;
        }
    }

    /** 任意线程可调用；正在生成的 generate 会尽快返回并抛 CANCELLED。 */
    public void cancel() {
        long h = handle;
        if (h != 0) nativeCancel(h);
    }

    @Override
    public synchronized void close() {
        if (handle != 0) {
            nativeCancel(handle);
            nativeFree(handle);
            handle = 0;
        }
    }

    // ---- JNI（llm.cpp） ----
    private native long nativeLoad(String modelPath, int nCtx, int threads);
    private native String nativeGenerate(long handle, String prompt, int maxTokens);
    private native void nativeCancel(long handle);
    private native void nativeFree(long handle);
    private native String nativeLastError(long handle);
}
