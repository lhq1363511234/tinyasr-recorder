package com.vinci.tinyrecorder;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 本地小模型管理（定版方案 §三.B）：档位元数据、断点续传下载、SHA-256 校验、
 * 原子落盘、卸载与切换。
 *
 * 模型源（2026-12-30 核实）：官方 Qwen/Qwen3-*-GGUF 仓库只有 Q8_0，
 * Q4_K_M 采用 bartowski 的 imatrix 量化（基于 Qwen/Qwen3-0.6B 与 1.7B，
 * Apache-2.0）。下载 URL 锁定 HF revision，SHA-256 取自 HF LFS 元数据，
 * 不是臆造值；校验不过绝不落盘为可用模型。
 *
 * 存储：getNoBackupFilesDir()/models —— 不进 APK、不进备份包、不进 Auto Backup。
 * 删除模型只删文件，不影响录音、转写与整理数据。
 */
public final class ModelManager {
    private ModelManager() {}

    public static final class Tier {
        public final String id;           // qwen3-0.6b / qwen3-1.7b
        public final String displayName;
        public final String fileName;
        public final String url;          // 锁定 revision 的下载地址
        public final long sizeBytes;
        public final String sha256;
        public final String version;      // origin 标注用
        public final String license;
        public final boolean isDefault;

        Tier(String id, String displayName, String fileName, String url, long sizeBytes,
             String sha256, String version, boolean isDefault) {
            this.id = id; this.displayName = displayName; this.fileName = fileName;
            this.url = url; this.sizeBytes = sizeBytes; this.sha256 = sha256;
            this.version = version; this.license = "Apache-2.0"; this.isDefault = isDefault;
        }

        /** edited_notes.origin 标注：真实引擎名 + 模型版本。 */
        public String origin() {
            return "llama.cpp-" + LlmEngine.LLAMA_CPP_VERSION + "/" + version;
        }
    }

    public static final Tier TIER_06B = new Tier(
            "qwen3-0.6b", "Qwen3-0.6B Q4_K_M（默认档）",
            "Qwen_Qwen3-0.6B-Q4_K_M.gguf",
            "https://huggingface.co/bartowski/Qwen_Qwen3-0.6B-GGUF/resolve/"
                    + "60b85c0e3d8fe0f6474f406922a26d12aca4550d/Qwen_Qwen3-0.6B-Q4_K_M.gguf",
            484220320L,
            "9acfc1e001311f34b4252001b626f2e466d592a42065f66571bff3790d4e1b14",
            "Qwen3-0.6B-Q4_K_M", true);

    public static final Tier TIER_17B = new Tier(
            "qwen3-1.7b", "Qwen3-1.7B Q4_K_M（高质量档）",
            "Qwen_Qwen3-1.7B-Q4_K_M.gguf",
            "https://huggingface.co/bartowski/Qwen_Qwen3-1.7B-GGUF/resolve/"
                    + "dcb19155b962dbb6389f4691a982043a8e651022/Qwen_Qwen3-1.7B-Q4_K_M.gguf",
            1282439584L,
            "72c5c3cb38fa32d5256e2fe30d03e7a64c6c79e668ad84057e3bd66e250b24fb",
            "Qwen3-1.7B-Q4_K_M", false);

    public static final Tier[] TIERS = {TIER_06B, TIER_17B};

    public static Tier tierById(String id) {
        for (Tier t : TIERS) if (t.id.equals(id)) return t;
        return TIER_06B;
    }

    // ---------- 路径与状态 ----------
    public static File modelsDir(Context ctx) {
        File dir = new File(ctx.getNoBackupFilesDir(), "models");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File modelFile(Context ctx, Tier tier) {
        return new File(modelsDir(ctx), tier.fileName);
    }

    private static File partFile(Context ctx, Tier tier) {
        return new File(modelsDir(ctx), tier.fileName + ".part");
    }

    /** 已下载且大小与元数据一致（完整 SHA-256 在下载落盘时已校验）。 */
    public static boolean isInstalled(Context ctx, Tier tier) {
        File f = modelFile(ctx, tier);
        return f.exists() && f.length() == tier.sizeBytes;
    }

    /** 已下载的断点字节数（.part 文件大小），0 = 未开始。 */
    public static long downloadedBytes(Context ctx, Tier tier) {
        if (isInstalled(ctx, tier)) return tier.sizeBytes;
        File p = partFile(ctx, tier);
        return p.exists() ? Math.min(p.length(), tier.sizeBytes) : 0;
    }

    public static long freeBytes(Context ctx) {
        return modelsDir(ctx).getUsableSpace();
    }

    /** 完整 SHA-256 复核（设置页手动校验/怀疑损坏时用；大文件耗时，须后台调用）。 */
    public static boolean verifyInstalled(Context ctx, Tier tier) {
        File f = modelFile(ctx, tier);
        if (!f.exists() || f.length() != tier.sizeBytes) return false;
        try {
            return tier.sha256.equals(sha256Hex(f));
        } catch (IOException e) {
            return false;
        }
    }

    public static String sha256Hex(File f) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[262144];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 不可用", e);
        }
    }

    // ---------- 档位选择 ----------
    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    public static Tier selectedTier(Context ctx) {
        return tierById(prefs(ctx).getString("llm_tier", TIER_06B.id));
    }

    public static void selectTier(Context ctx, Tier tier) {
        prefs(ctx).edit().putString("llm_tier", tier.id).apply();
    }

    /** 当前选中档是否已就绪可用。 */
    public static boolean selectedReady(Context ctx) {
        return isInstalled(ctx, selectedTier(ctx));
    }

    // ---------- 下载（断点续传 + 校验 + 原子落盘） ----------
    public interface Progress {
        void onProgress(Tier tier, long doneBytes, long totalBytes);
        void onDone(Tier tier);
        void onError(Tier tier, String message);
    }

    private static final ExecutorService DOWNLOADER =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "model-download");
                t.setDaemon(true);
                return t;
            });
    private static volatile Future<?> currentDownload;
    private static volatile String downloadingTierId;

    public static boolean isDownloading(String tierId) {
        return tierId != null && tierId.equals(downloadingTierId)
                && currentDownload != null && !currentDownload.isDone();
    }

    /** 后台下载（同一时刻只下 一个）；进度回调在下载线程，UI 侧自行切主线程。 */
    public static synchronized void download(Context ctx, Tier tier, Progress progress) {
        if (isDownloading(tier.id)) return;
        final Context app = ctx.getApplicationContext();
        downloadingTierId = tier.id;
        currentDownload = DOWNLOADER.submit(() -> {
            try {
                downloadBlocking(app, tier, progress);
                progress.onDone(tier);
            } catch (Exception e) {
                progress.onError(tier, e.getMessage() == null ? "下载失败" : e.getMessage());
            } finally {
                downloadingTierId = null;
            }
        });
    }

    public static void cancelDownload() {
        Future<?> f = currentDownload;
        if (f != null) f.cancel(true);  // .part 保留，下次断点续传
    }

    static void downloadBlocking(Context ctx, Tier tier, Progress progress) throws IOException {
        File part = partFile(ctx, tier);
        File dst = modelFile(ctx, tier);
        if (isInstalled(ctx, tier)) return;
        long have = part.exists() ? part.length() : 0;
        if (have > tier.sizeBytes) { part.delete(); have = 0; }
        long need = tier.sizeBytes - have;
        if (freeBytes(ctx) < need + 50L * 1024 * 1024)
            throw new IOException("存储空间不足：还需 " + BackupManager.humanSize(need)
                    + "，可用 " + BackupManager.humanSize(freeBytes(ctx)));

        HttpURLConnection conn = (HttpURLConnection) new URL(tier.url).openConnection();
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(60000);
        conn.setInstanceFollowRedirects(true);
        if (have > 0) conn.setRequestProperty("Range", "bytes=" + have + "-");
        int code = conn.getResponseCode();
        boolean append;
        if (code == HttpURLConnection.HTTP_PARTIAL) {
            append = have > 0;
        } else if (code == HttpURLConnection.HTTP_OK) {
            append = false;  // 服务器忽略 Range：从头下
            have = 0;
        } else {
            conn.disconnect();
            throw new IOException("下载失败 HTTP " + code + "（可重试，断点已保留）");
        }
        long done = have;
        try (InputStream in = conn.getInputStream();
             FileOutputStream out = new FileOutputStream(part, append)) {
            byte[] buf = new byte[262144];
            int n;
            long lastReport = 0;
            while ((n = in.read(buf)) > 0) {
                if (Thread.currentThread().isInterrupted())
                    throw new IOException("下载已取消（断点已保留，可继续）");
                out.write(buf, 0, n);
                done += n;
                if (done - lastReport >= 4L * 1024 * 1024 || done >= tier.sizeBytes) {
                    lastReport = done;
                    progress.onProgress(tier, done, tier.sizeBytes);
                }
            }
            out.flush();
            out.getFD().sync();
        } finally {
            conn.disconnect();
        }
        if (part.length() != tier.sizeBytes)
            throw new IOException("下载不完整：" + part.length() + "/" + tier.sizeBytes
                    + " 字节（可重试续传）");
        // SHA-256 校验：不过则删 .part 防止坏文件被当断点续用
        String hash = sha256Hex(part);
        if (!tier.sha256.equals(hash)) {
            part.delete();
            throw new IOException("SHA-256 校验失败，文件已丢弃，请重新下载");
        }
        // 原子落盘：同目录 rename
        if (dst.exists()) dst.delete();
        if (!part.renameTo(dst))
            throw new IOException("模型落盘失败（rename），校验已通过的 .part 保留");
    }

    /** 卸载：只删模型文件与断点，不动录音/转写/整理数据。调用方须先释放引擎。 */
    public static boolean uninstall(Context ctx, Tier tier) {
        boolean ok = true;
        File f = modelFile(ctx, tier);
        if (f.exists()) ok = f.delete();
        File p = partFile(ctx, tier);
        if (p.exists()) ok = p.delete() && ok;
        return ok;
    }
}
