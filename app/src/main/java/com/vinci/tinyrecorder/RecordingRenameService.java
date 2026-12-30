package com.vinci.tinyrecorder;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 录音改名事务（定版方案 §三.D）：
 *
 * - 标题清洗非法字符、限约 16 个汉字；文件名 {标题}_{yyyyMMdd-HHmm}.wav，重名追加序号；
 * - 只自动改系统默认标题（录音 MM-dd HH:mm / 录音 yyyyMMdd-HHmmss / 无题 / 空），
 *   用户手动改名（entries.title_manual=1）永不覆盖；
 * - 先安全 rename 真实文件，再开 DB 事务同步 entries（title/audio）、
 *   recordings（path 主键）、audio_assets（path）；DB 失败把文件回滚到原路径；
 * - 文件不存在/权限失败/重名/进程中断都不能留下「文件路径与 DB 路径不一致」：
 *   rename 失败不动 DB；DB 失败回滚文件；回滚也失败时 audit 记录待人工修复。
 */
public final class RecordingRenameService {
    private RecordingRenameService() {}

    public static final int MAX_TITLE_CHARS = 16;

    private static final Pattern DEFAULT_TITLE = Pattern.compile(
            "^(录音 \\d{2}-\\d{2} \\d{2}:\\d{2}|录音 \\d{8}-\\d{6}|无题|)$");

    public static boolean isDefaultTitle(String title) {
        return title == null || DEFAULT_TITLE.matcher(title.trim()).matches();
    }

    /** 清洗标题：去非法文件名字符与控制字符、折叠空白、限 16 字。空结果返回空串。 */
    public static String sanitizeTitle(String title) {
        if (title == null) return "";
        String s = title.replaceAll("[\\\\/:*?\"<>|\\u0000-\\u001F\\u007F]", "")
                .replaceAll("\\s+", " ")
                .trim()
                .replaceAll("^[. ]+|[. ]+$", "");
        if (s.length() > MAX_TITLE_CHARS) s = s.substring(0, MAX_TITLE_CHARS).trim();
        return s;
    }

    /** 目标文件名（不含目录）：{标题}_{yyyyMMdd-HHmm}.wav，createdAt 为录音创建时刻。 */
    public static String targetFileName(String cleanTitle, long createdAtMs) {
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
                .format(new Date(createdAtMs));
        return cleanTitle + "_" + stamp + ".wav";
    }

    /** 在目录内找不冲突的文件：重名追加 -2/-3…（current 自身不算冲突）。 */
    static File uniqueFile(File dir, String fileName, File current) {
        File candidate = new File(dir, fileName);
        if (!candidate.exists() || sameFile(candidate, current)) return candidate;
        String base = fileName.endsWith(".wav")
                ? fileName.substring(0, fileName.length() - 4) : fileName;
        for (int i = 2; i < 1000; i++) {
            candidate = new File(dir, base + "-" + i + ".wav");
            if (!candidate.exists() || sameFile(candidate, current)) return candidate;
        }
        return candidate;
    }

    private static boolean sameFile(File a, File b) {
        return b != null && a.getAbsolutePath().equals(b.getAbsolutePath());
    }

    /** DB 同步回调：抽成接口便于单测注入失败验证回滚。 */
    public interface DbSync {
        void sync(String oldPath, String newPath, String newTitle) throws Exception;
    }

    public enum Outcome {
        RENAMED,          // 文件与 DB 已同步改名
        SKIPPED_MANUAL,   // 手动标题，永不覆盖
        SKIPPED_TITLE,    // 非默认标题或清洗后为空
        SKIPPED_NO_FILE,  // 录音文件不存在
        FAILED_ROLLED_BACK, // DB 失败，文件已回滚原路径
        FAILED            // rename 本身失败，DB 未动
    }

    /**
     * 核心事务（文件系统 + 回调式 DB 同步），可桌面单测。
     * 先 rename 文件，再 sync DB；sync 抛异常则把文件改回原名。
     */
    public static Outcome renameWithSync(File current, String rawTitle, long createdAtMs,
                                         DbSync sync) {
        String clean = sanitizeTitle(rawTitle);
        if (clean.isEmpty()) return Outcome.SKIPPED_TITLE;
        if (current == null || !current.exists()) return Outcome.SKIPPED_NO_FILE;
        File dir = current.getParentFile();
        if (dir == null) return Outcome.FAILED;
        File target = uniqueFile(dir, targetFileName(clean, createdAtMs), current);
        boolean sameName = sameFile(target, current);
        if (!sameName && !current.renameTo(target)) return Outcome.FAILED;
        try {
            sync.sync(current.getAbsolutePath(), target.getAbsolutePath(), clean);
            return Outcome.RENAMED;
        } catch (Exception e) {
            if (!sameName) target.renameTo(current);  // 回滚：真实路径与 DB 路径重新一致
            return Outcome.FAILED_ROLLED_BACK;
        }
    }

    /**
     * 对一条录音条目执行自动改名（LLM 标题产生后调用）。
     * 只处理默认标题且非手动的条目；结果与失败都留 audit_log。
     */
    public static Outcome renameEntry(SQLiteDatabase db, long entryId, String llmTitle) {
        String title = "", audio = null;
        long created = System.currentTimeMillis();
        int titleManual = 0;
        Cursor c = db.rawQuery("SELECT title,audio,created,IFNULL(title_manual,0)"
                + " FROM entries WHERE id=?", new String[]{String.valueOf(entryId)});
        if (!c.moveToFirst()) { c.close(); return Outcome.SKIPPED_NO_FILE; }
        title = c.getString(0) == null ? "" : c.getString(0);
        audio = c.getString(1);
        created = c.getLong(2);
        titleManual = c.getInt(3);
        c.close();

        if (titleManual == 1) return Outcome.SKIPPED_MANUAL;
        if (!isDefaultTitle(title)) return Outcome.SKIPPED_TITLE;
        if (audio == null || audio.isEmpty()) return Outcome.SKIPPED_NO_FILE;

        File current = new File(audio);
        final long fCreated = created;
        Outcome outcome = renameWithSync(current, llmTitle, fCreated,
                (oldPath, newPath, newTitle) -> {
                    db.beginTransaction();
                    try {
                        long now = System.currentTimeMillis();
                        android.content.ContentValues cv = new android.content.ContentValues();
                        cv.put("title", newTitle);
                        cv.put("audio", newPath);
                        cv.put("updated", now);
                        int rows = db.update("entries", cv, "id=?",
                                new String[]{String.valueOf(entryId)});
                        if (rows == 0) throw new IllegalStateException("entry gone");
                        // recordings 以 path 为主键：先查分类再删旧插新（同事务）
                        Cursor rc = db.rawQuery("SELECT category_id FROM recordings WHERE path=?",
                                new String[]{oldPath});
                        if (rc.moveToFirst()) {
                            long cat = rc.getLong(0);
                            rc.close();
                            db.delete("recordings", "path=?", new String[]{oldPath});
                            android.content.ContentValues rv = new android.content.ContentValues();
                            rv.put("path", newPath);
                            rv.put("category_id", cat);
                            db.insertWithOnConflict("recordings", null, rv,
                                    SQLiteDatabase.CONFLICT_REPLACE);
                        } else {
                            rc.close();
                        }
                        android.content.ContentValues av = new android.content.ContentValues();
                        av.put("path", newPath);
                        db.update("audio_assets", av, "path=?", new String[]{oldPath});
                        db.setTransactionSuccessful();
                    } finally {
                        db.endTransaction();
                    }
                });
        MemoryDb.audit(db, "llm-organizer", "rename_recording",
                "entry:" + entryId, outcome.name());
        return outcome;
    }
}
