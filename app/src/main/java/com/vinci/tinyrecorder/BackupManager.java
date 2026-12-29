package com.vinci.tinyrecorder;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.zip.*;

/**
 * 「记得」备份 / 导出 / 导入 / 恢复（模块6）。
 *
 * 备份包 = zip：manifest.json（schema_version + 每文件 size/sha256 清单）
 *            + database/kb.db（VACUUM INTO 一致性快照）
 *            + recordings/*.wav + export/knowledge.json + export/knowledge.md
 * 恢复先全量校验（清单哈希 + 数据库 integrity_check + 必备表），再留回滚副本才替换，
 * 任一步失败回滚到恢复前状态，不破坏旧数据。导入在事务内执行，失败整体回滚。
 */
public final class BackupManager {
    private BackupManager() {}

    public interface Progress { void on(String stage, int percent); }

    public static final class BackupInfo {
        public File file; public long created; public int schemaVersion;
        public int entryCount; public int recordingCount; public long totalBytes;
        public String summary() {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(created))
                    + " · schema v" + schemaVersion + " · " + entryCount + " 条记忆 · "
                    + recordingCount + " 条录音 · " + humanSize(totalBytes);
        }
    }

    public static final class ImportResult {
        public int added, skipped, conflicts, remindersAdded;
        public String summary() {
            return "新增 " + added + " 条，跳过重复 " + skipped + " 条，冲突另存 " + conflicts
                    + " 条，提醒新增 " + remindersAdded + " 条";
        }
    }

    public static File backupDir(Context ctx) {
        File base = ctx.getExternalFilesDir(null);
        File dir = new File(base != null ? base : ctx.getFilesDir(), "backups");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static List<File> listBackups(Context ctx) {
        File[] fs = backupDir(ctx).listFiles((d, n) -> n.endsWith(".zip"));
        List<File> out = new ArrayList<>();
        if (fs != null) { Arrays.sort(fs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            out.addAll(Arrays.asList(fs)); }
        return out;
    }

    public static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0);
    }

    // ---------- 创建备份 ----------
    public static BackupInfo createBackup(Context ctx, SQLiteDatabase db, File recDir,
                                          Progress progress) throws Exception {
        long now = System.currentTimeMillis();
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date(now));
        File out = new File(backupDir(ctx), "jide-backup-" + stamp + ".zip");
        File tmpDb = new File(ctx.getCacheDir(), "backup-kb-" + now + ".db");
        try {
            if (progress != null) progress.on("生成数据库快照", 5);
            try {
                db.execSQL("VACUUM INTO '" + tmpDb.getAbsolutePath().replace("'", "''") + "'");
            } catch (Exception vacuumUnsupported) {
                copyFile(new File(ctx.getFilesDir(), "kb.db"), tmpDb);
            }
            JSONObject export = buildExportJson(db);
            byte[] jsonBytes = export.toString(2).getBytes(StandardCharsets.UTF_8);
            byte[] mdBytes = buildMarkdown(db).getBytes(StandardCharsets.UTF_8);
            List<File> recs = new ArrayList<>();
            File[] fs = recDir == null ? null : recDir.listFiles((d, n) -> n.endsWith(".wav"));
            if (fs != null) { Arrays.sort(fs, Comparator.comparing(File::getName)); recs.addAll(Arrays.asList(fs)); }

            JSONArray manifestFiles = new JSONArray();
            try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(out)))) {
                addToZip(zip, manifestFiles, "database/kb.db", tmpDb);
                addBytesToZip(zip, manifestFiles, "export/knowledge.json", jsonBytes);
                addBytesToZip(zip, manifestFiles, "export/knowledge.md", mdBytes);
                int i = 0;
                for (File f : recs) {
                    addToZip(zip, manifestFiles, "recordings/" + f.getName(), f);
                    i++;
                    if (progress != null)
                        progress.on("打包录音 " + i + "/" + recs.size(), 10 + (int) (80.0 * i / Math.max(1, recs.size())));
                }
                JSONObject manifest = new JSONObject();
                manifest.put("app", "jide-tinyrecorder");
                manifest.put("schema_version", MemoryDb.SCHEMA_VERSION);
                manifest.put("created_at", now);
                manifest.put("entry_count", export.optJSONArray("entries") == null ? 0
                        : export.getJSONArray("entries").length());
                manifest.put("recording_count", recs.size());
                manifest.put("files", manifestFiles);
                zip.putNextEntry(new ZipEntry("manifest.json"));
                zip.write(manifest.toString(2).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            if (progress != null) progress.on("校验备份包", 95);
            BackupInfo info = verify(out, progress);
            ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                    .putLong("last_backup_at", now).apply();
            MemoryDb.audit(db, "user", "backup_create", out.getName(), "ok");
            if (progress != null) progress.on("完成", 100);
            return info;
        } catch (Exception e) {
            if (out.exists()) out.delete();
            throw e;
        } finally {
            if (tmpDb.exists()) tmpDb.delete();
        }
    }

    private static void addToZip(ZipOutputStream zip, JSONArray manifest, String name, File f) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long size = 0;
        try (InputStream in = new BufferedInputStream(new FileInputStream(f))) {
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) { zip.write(buf, 0, n); md.update(buf, 0, n); size += n; }
        }
        zip.closeEntry();
        manifest.put(new JSONObject().put("path", name).put("size", size).put("sha256", hex(md.digest())));
    }

    private static void addBytesToZip(ZipOutputStream zip, JSONArray manifest, String name, byte[] data) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
        manifest.put(new JSONObject().put("path", name).put("size", data.length)
                .put("sha256", hex(MessageDigest.getInstance("SHA-256").digest(data))));
    }

    // ---------- 校验 ----------
    /** 全量校验：清单存在、每文件哈希一致、数据库 integrity_check 通过且含必备表。 */
    public static BackupInfo verify(File zipFile, Progress progress) throws Exception {
        if (zipFile == null || !zipFile.exists() || zipFile.length() == 0)
            throw new IOException("备份文件不存在或为空");
        JSONObject manifest = null;
        Map<String, String> hashes = new HashMap<>();
        File tmpDb = null;
        try (ZipFile zip = new ZipFile(zipFile)) {
            ZipEntry me = zip.getEntry("manifest.json");
            if (me == null) throw new IOException("不是「记得」备份包（缺 manifest.json）");
            manifest = new JSONObject(new String(readAll(zip.getInputStream(me)), StandardCharsets.UTF_8));
            if (!"jide-tinyrecorder".equals(manifest.optString("app")))
                throw new IOException("备份包来源不符");
            int schema = manifest.optInt("schema_version", -1);
            if (schema < 1 || schema > MemoryDb.SCHEMA_VERSION)
                throw new IOException("备份 schema v" + schema + " 与当前 v" + MemoryDb.SCHEMA_VERSION + " 不兼容");
            JSONArray files = manifest.optJSONArray("files");
            if (files == null || files.length() == 0) throw new IOException("备份清单为空");
            for (int i = 0; i < files.length(); i++) {
                JSONObject fo = files.getJSONObject(i);
                String path = fo.getString("path");
                checkSafePath(path);
                ZipEntry e = zip.getEntry(path);
                if (e == null) throw new IOException("备份缺文件：" + path);
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                long size = 0;
                try (InputStream in = new BufferedInputStream(zip.getInputStream(e))) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) { md.update(buf, 0, n); size += n; }
                }
                if (size != fo.optLong("size") || !hex(md.digest()).equals(fo.optString("sha256")))
                    throw new IOException("备份文件校验失败（已损坏）：" + path);
                hashes.put(path, fo.optString("sha256"));
                if (progress != null) progress.on("校验 " + path, (int) (100.0 * (i + 1) / files.length()));
            }
            if (!hashes.containsKey("database/kb.db")) throw new IOException("备份缺数据库");
            // 数据库完整性
            tmpDb = File.createTempFile("verify-kb", ".db");
            try (InputStream in = zip.getInputStream(zip.getEntry("database/kb.db"));
                 OutputStream out = new FileOutputStream(tmpDb)) { copyStream(in, out); }
            SQLiteDatabase ro = SQLiteDatabase.openDatabase(tmpDb.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            try {
                Cursor c = ro.rawQuery("PRAGMA integrity_check", null);
                String r = c.moveToFirst() ? c.getString(0) : "";
                c.close();
                if (!"ok".equalsIgnoreCase(r)) throw new IOException("备份数据库完整性检查失败：" + r);
                for (String t : new String[]{"entries", "categories", "reminders"}) {
                    Cursor tc = ro.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
                            new String[]{t});
                    boolean ok = tc.moveToFirst(); tc.close();
                    if (!ok) throw new IOException("备份数据库缺表：" + t);
                }
            } finally { ro.close(); }
        } finally {
            if (tmpDb != null && tmpDb.exists()) tmpDb.delete();
        }
        BackupInfo info = new BackupInfo();
        info.file = zipFile;
        info.created = manifest.optLong("created_at", zipFile.lastModified());
        info.schemaVersion = manifest.optInt("schema_version");
        info.entryCount = manifest.optInt("entry_count");
        info.recordingCount = manifest.optInt("recording_count");
        info.totalBytes = zipFile.length();
        return info;
    }

    // ---------- 恢复（调用前 Main 必须已关闭 db；失败自动回滚） ----------
    public static void restoreFiles(Context ctx, File zipFile, File recDir, Progress progress) throws Exception {
        verify(zipFile, progress); // 先全量校验，不通过不动现有数据
        File filesDir = ctx.getFilesDir();
        File dbFile = new File(filesDir, "kb.db");
        File rollbackDir = new File(filesDir, "restore-rollback-" + System.currentTimeMillis());
        rollbackDir.mkdirs();
        File staging = new File(ctx.getCacheDir(), "restore-staging-" + System.currentTimeMillis());
        staging.mkdirs();
        boolean swapped = false;
        try {
            if (progress != null) progress.on("留回滚副本", 10);
            if (dbFile.exists()) copyFile(dbFile, new File(rollbackDir, "kb.db"));
            File rollbackRecs = new File(rollbackDir, "recordings");
            copyDir(recDir, rollbackRecs);
            if (progress != null) progress.on("解包备份", 30);
            try (ZipFile zip = new ZipFile(zipFile)) {
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    if (e.isDirectory()) continue;
                    checkSafePath(e.getName());
                    File dst = new File(staging, e.getName());
                    dst.getParentFile().mkdirs();
                    try (InputStream in = zip.getInputStream(e);
                         OutputStream out = new FileOutputStream(dst)) { copyStream(in, out); }
                }
            }
            File stagedDb = new File(staging, "database/kb.db");
            if (!stagedDb.exists()) throw new IOException("备份缺数据库");
            if (progress != null) progress.on("替换数据库与录音", 70);
            // 清掉 WAL/journal 残留，避免旧日志覆盖新库
            for (String suf : new String[]{"-wal", "-shm", "-journal"})
                new File(filesDir, "kb.db" + suf).delete();
            copyFile(stagedDb, dbFile);
            swapped = true;
            deleteDir(recDir);
            recDir.mkdirs();
            copyDir(new File(staging, "recordings"), recDir);
            if (progress != null) progress.on("完成", 100);
        } catch (Exception e) {
            if (swapped || dbFile.exists()) { // 回滚到恢复前
                try {
                    File rb = new File(rollbackDir, "kb.db");
                    if (rb.exists()) copyFile(rb, dbFile);
                    deleteDir(recDir); recDir.mkdirs();
                    copyDir(new File(rollbackDir, "recordings"), recDir);
                } catch (Exception rollbackFailed) {
                    throw new IOException("恢复失败且回滚失败，回滚副本在 " + rollbackDir.getAbsolutePath()
                            + "；原错误：" + e.getMessage());
                }
            }
            throw e;
        } finally {
            deleteDir(staging);
        }
    }

    // ---------- 导出（开放格式） ----------
    public static JSONObject buildExportJson(SQLiteDatabase db) throws Exception {
        JSONObject root = new JSONObject();
        root.put("app", "jide-tinyrecorder");
        root.put("schema_version", MemoryDb.SCHEMA_VERSION);
        root.put("exported_at", System.currentTimeMillis());
        JSONArray cats = new JSONArray();
        Cursor cc = db.rawQuery("SELECT name FROM categories ORDER BY id", null);
        while (cc.moveToNext()) cats.put(cc.getString(0));
        cc.close();
        root.put("categories", cats);
        JSONArray arr = new JSONArray();
        Cursor c = db.rawQuery("SELECT e.id,e.title,e.body,e.tags,e.created,e.updated,e.audio,"
                + "IFNULL(e.category_id,0),e.marks,t.raw_text FROM entries e "
                + "LEFT JOIN transcripts t ON t.entry_id=e.id ORDER BY e.created", null);
        while (c.moveToNext()) {
            JSONObject o = new JSONObject();
            long id = c.getLong(0);
            o.put("id", id);
            o.put("title", nullToEmpty(c.getString(1)));
            o.put("body", nullToEmpty(c.getString(2)));
            o.put("tags", nullToEmpty(c.getString(3)));
            o.put("created", c.getLong(4));
            o.put("updated", c.getLong(5));
            String audio = c.getString(6);
            o.put("audio_file", audio == null ? "" : new File(audio).getName());
            o.put("category", categoryName(db, c.getLong(7)));
            o.put("marks", nullToEmpty(c.getString(8)));
            if (c.getString(9) != null) o.put("raw_transcript", c.getString(9));
            JSONArray notes = new JSONArray();
            try {
                Cursor nc = db.rawQuery("SELECT kind,content,version,origin,created,updated FROM edited_notes "
                        + "WHERE entry_id=? ORDER BY kind,version", new String[]{String.valueOf(id)});
                while (nc.moveToNext()) notes.put(new JSONObject()
                        .put("kind", nc.getString(0)).put("content", nc.getString(1))
                        .put("version", nc.getInt(2)).put("origin", nullToEmpty(nc.getString(3)))
                        .put("created", nc.getLong(4)).put("updated", nc.getLong(5)));
                nc.close();
            } catch (Exception noTable) { /* 旧库无 edited_notes 时跳过 */ }
            o.put("edited_notes", notes);
            arr.put(o);
        }
        c.close();
        root.put("entries", arr);
        JSONArray rems = new JSONArray();
        Cursor rc = db.rawQuery("SELECT title,note,trigger_at,repeat_type,remind,done,entry_id,priority "
                + "FROM reminders ORDER BY trigger_at", null);
        while (rc.moveToNext()) rems.put(new JSONObject()
                .put("title", nullToEmpty(rc.getString(0))).put("note", nullToEmpty(rc.getString(1)))
                .put("trigger_at", rc.getLong(2)).put("repeat_type", rc.getInt(3))
                .put("remind", rc.getInt(4)).put("done", rc.getInt(5))
                .put("entry_id", rc.getLong(6)).put("priority", rc.getInt(7)));
        rc.close();
        root.put("reminders", rems);
        return root;
    }

    public static String buildMarkdown(SQLiteDatabase db) {
        StringBuilder md = new StringBuilder("# 记得 · 我的记忆库\n\n");
        SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        Cursor c = db.rawQuery("SELECT title,body,tags,created,IFNULL(category_id,0) FROM entries ORDER BY created", null);
        while (c.moveToNext()) {
            md.append("## ").append(nullToEmpty(c.getString(0))).append("\n\n")
              .append("- 时间: ").append(df.format(new Date(c.getLong(3)))).append("\n")
              .append("- 分类: ").append(categoryName(db, c.getLong(4))).append("\n")
              .append("- 标签: ").append(nullToEmpty(c.getString(2))).append("\n\n")
              .append(nullToEmpty(c.getString(1))).append("\n\n---\n\n");
        }
        c.close();
        return md.toString();
    }

    // ---------- 导入（事务内，失败整体回滚；去重与冲突另存） ----------
    public static ImportResult importData(SQLiteDatabase db, String text, File recDir) throws Exception {
        String trimmed = text == null ? "" : text.trim();
        ImportResult result = new ImportResult();
        db.beginTransaction();
        try {
            if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
                JSONObject root = trimmed.startsWith("[")
                        ? new JSONObject().put("entries", new JSONArray(trimmed))
                        : new JSONObject(trimmed);
                int schema = root.optInt("schema_version", 1);
                if (schema > MemoryDb.SCHEMA_VERSION)
                    throw new IOException("导入文件 schema v" + schema + " 高于当前 v"
                            + MemoryDb.SCHEMA_VERSION + "，请先升级 App");
                JSONArray cats = root.optJSONArray("categories");
                if (cats != null) for (int i = 0; i < cats.length(); i++)
                    ensureCategory(db, cats.optString(i));
                JSONArray arr = root.optJSONArray("entries");
                if (arr == null) throw new IOException("导入文件里没有 entries");
                Map<Long, Long> idMap = new HashMap<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String title = o.optString("title", "无题");
                    String body = o.optString("body", "");
                    long created = o.optLong("created", System.currentTimeMillis());
                    // 去重：同标题+同创建时间+同正文 = 已有，跳过
                    Cursor dup = db.rawQuery("SELECT id FROM entries WHERE title=? AND created=? AND IFNULL(body,'')=?",
                            new String[]{title, String.valueOf(created), body});
                    if (dup.moveToFirst()) {
                        idMap.put(o.optLong("id", -1), dup.getLong(0));
                        dup.close(); result.skipped++; continue;
                    }
                    dup.close();
                    // 冲突：同标题+同创建时间但正文不同 = 另存一份，不覆盖原有
                    Cursor conf = db.rawQuery("SELECT id FROM entries WHERE title=? AND created=?",
                            new String[]{title, String.valueOf(created)});
                    boolean conflict = conf.moveToFirst(); conf.close();
                    if (conflict) { title = title + "（导入冲突）"; result.conflicts++; }
                    ContentValues cv = new ContentValues();
                    long now = System.currentTimeMillis();
                    cv.put("title", title); cv.put("body", body);
                    cv.put("tags", o.optString("tags", "导入"));
                    cv.put("created", created); cv.put("updated", o.optLong("updated", now));
                    cv.put("category_id", ensureCategory(db, o.optString("category", "")));
                    if (!o.optString("marks", "").isEmpty()) cv.put("marks", o.optString("marks"));
                    String audioFile = o.optString("audio_file", "");
                    if (!audioFile.isEmpty() && recDir != null) {
                        File af = new File(recDir, new File(audioFile).getName());
                        if (af.exists()) cv.put("audio", af.getAbsolutePath());
                    }
                    long newId = db.insertOrThrow("entries", null, cv);
                    idMap.put(o.optLong("id", -1), newId);
                    result.added++;
                    String raw = o.optString("raw_transcript", "");
                    if (!raw.isEmpty()) {
                        ContentValues tv = new ContentValues();
                        tv.put("entry_id", newId); tv.put("raw_text", raw);
                        tv.put("language", "zh-Hans"); tv.put("model", "imported");
                        tv.put("source", "import"); tv.put("created", created);
                        db.insertWithOnConflict("transcripts", null, tv, SQLiteDatabase.CONFLICT_IGNORE);
                    }
                    JSONArray notes = o.optJSONArray("edited_notes");
                    if (notes != null) for (int j = 0; j < notes.length(); j++) {
                        JSONObject no = notes.getJSONObject(j);
                        ContentValues nv = new ContentValues();
                        nv.put("entry_id", newId);
                        nv.put("kind", no.optString("kind", "edited"));
                        nv.put("content", no.optString("content", ""));
                        nv.put("version", no.optInt("version", 1));
                        nv.put("origin", no.optString("origin", "import"));
                        nv.put("created", no.optLong("created", now));
                        nv.put("updated", no.optLong("updated", now));
                        db.insertWithOnConflict("edited_notes", null, nv, SQLiteDatabase.CONFLICT_IGNORE);
                    }
                }
                JSONArray rems = root.optJSONArray("reminders");
                if (rems != null) for (int i = 0; i < rems.length(); i++) {
                    JSONObject o = rems.getJSONObject(i);
                    String title = o.optString("title", "");
                    long trigger = o.optLong("trigger_at", 0);
                    if (title.isEmpty() || trigger <= 0) continue;
                    Cursor dup = db.rawQuery("SELECT id FROM reminders WHERE title=? AND trigger_at=?",
                            new String[]{title, String.valueOf(trigger)});
                    if (dup.moveToFirst()) { dup.close(); continue; }
                    dup.close();
                    ContentValues cv = new ContentValues();
                    long now = System.currentTimeMillis();
                    cv.put("title", title); cv.put("note", o.optString("note", ""));
                    cv.put("trigger_at", trigger); cv.put("repeat_type", o.optInt("repeat_type", 0));
                    cv.put("remind", o.optInt("remind", 1)); cv.put("done", o.optInt("done", 0));
                    Long mapped = idMap.get(o.optLong("entry_id", 0));
                    cv.put("entry_id", mapped == null ? 0 : mapped);
                    cv.put("priority", o.optInt("priority", 1));
                    cv.put("created", now); cv.put("updated", now);
                    db.insertOrThrow("reminders", null, cv);
                    result.remindersAdded++;
                }
            } else if (!trimmed.isEmpty()) {
                ContentValues cv = new ContentValues();
                long now = System.currentTimeMillis();
                cv.put("title", "导入文本 " + new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(now)));
                cv.put("body", text); cv.put("tags", "导入");
                cv.put("created", now); cv.put("updated", now);
                db.insertOrThrow("entries", null, cv);
                result.added = 1;
            } else {
                throw new IOException("导入文件为空");
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        MemoryDb.audit(db, "user", "import", "", result.summary());
        return result;
    }

    static long ensureCategory(SQLiteDatabase db, String name) {
        if (name == null) return 0;
        name = name.trim();
        if (name.isEmpty() || name.equals("未分类")) return 0;
        Cursor c = db.rawQuery("SELECT id FROM categories WHERE name=?", new String[]{name});
        try { if (c.moveToFirst()) return c.getLong(0); } finally { c.close(); }
        ContentValues cv = new ContentValues();
        cv.put("name", name); cv.put("created", System.currentTimeMillis());
        return db.insertWithOnConflict("categories", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
    }

    static String categoryName(SQLiteDatabase db, long id) {
        if (id <= 0) return "未分类";
        Cursor c = db.rawQuery("SELECT name FROM categories WHERE id=?", new String[]{String.valueOf(id)});
        try { return c.moveToFirst() ? c.getString(0) : "未分类"; } finally { c.close(); }
    }

    // ---------- 文件工具 ----------
    static void checkSafePath(String path) throws IOException {
        if (path == null || path.startsWith("/") || path.contains(".."))
            throw new IOException("备份包含不安全路径：" + path);
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        copyStream(in, o);
        return o.toByteArray();
    }

    static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65536]; int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    static void copyFile(File src, File dst) throws IOException {
        dst.getParentFile().mkdirs();
        try (InputStream in = new BufferedInputStream(new FileInputStream(src));
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dst))) {
            copyStream(in, out);
        }
    }

    static void copyDir(File src, File dst) throws IOException {
        if (src == null || !src.exists()) { dst.mkdirs(); return; }
        dst.mkdirs();
        File[] fs = src.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) copyDir(f, new File(dst, f.getName()));
            else copyFile(f, new File(dst, f.getName()));
        }
    }

    static void deleteDir(File f) {
        if (f == null || !f.exists()) return;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteDir(c);
        f.delete();
    }

    static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }

    static String nullToEmpty(String s) { return s == null ? "" : s; }
}
