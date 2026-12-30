package com.vinci.tinyrecorder;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 「记得」记忆层数据库升级（schema v2）。
 *
 * 设计原则（与 docs/MIGRATION_PLAN.md 一致）：
 * - 只增不改：不删表、不删列、不清空数据；旧表 entries/categories/recordings/reminders 原样保留，
 *   旧版 App 仍可读同一库文件（新表对旧代码不可见）。
 * - 原话不可改：transcripts.raw_text 由触发器保护，任何 UPDATE/DELETE 直接拒绝；
 *   整理稿/摘要走 edited_notes，与原文分开存。
 * - 迁移前自动备份 kb.db 到 files/backups/；迁移在事务内执行，失败回滚、旧数据不动。
 * - 幂等：schema_meta 记录版本，重复调用 migrate() 不重复回填、不重复备份。
 * - FTS5 全文检索：优先 trigram 分词（中文子串可搜），设备 SQLite 不支持时降级 unicode61，
 *   再不支持则不建 FTS、搜索回退 LIKE（searchIds 返回 null 表示回退）。
 */
public final class MemoryDb {
    // v3（本地小模型升级）：extracted_events 候选行程表 + entries.title_manual 手动标题标记
    public static final int SCHEMA_VERSION = 3;

    private MemoryDb() {}

    /** 启动时调用一次。db 必须已含旧表（entries 等由 MainActivity 先建）。 */
    public static synchronized void migrate(Context ctx, SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS schema_meta(key TEXT PRIMARY KEY, value TEXT)");
        int version = metaInt(db, "schema_version", 1);
        if (version >= SCHEMA_VERSION) {
            ensureV3(db); // v3 表/列自愈（幂等）
            ensureFts(db); // FTS 触发器/索引自愈（幂等）
            return;
        }
        backupBeforeMigration(ctx, db, version);
        db.beginTransaction();
        try {
            createTables(db);
            backfill(db);
            ensureV3(db);
            putMeta(db, "schema_version", String.valueOf(SCHEMA_VERSION));
            putMeta(db, "migrated_at", String.valueOf(System.currentTimeMillis()));
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        ensureFts(db);
    }

    /**
     * v3 只增不改：
     * - extracted_events：模型/MCP 抽取的候选行程，用户逐条确认后才写 reminders；
     *   status=pending/confirmed/dismissed，确认前 reminders 新增数必须为 0。
     * - entries.title_manual：用户手动改过的标题标记，自动改名永不覆盖。
     */
    static void ensureV3(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS extracted_events("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "entry_id INTEGER NOT NULL REFERENCES entries(id) ON DELETE CASCADE,"
                + "title TEXT NOT NULL, start_at INTEGER, end_at INTEGER,"
                + "location TEXT, note TEXT, evidence TEXT, confidence REAL DEFAULT 0,"
                + "status TEXT NOT NULL DEFAULT 'pending', origin TEXT,"
                + "reminder_id INTEGER DEFAULT 0, created INTEGER, updated INTEGER)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_extracted_entry "
                + "ON extracted_events(entry_id, status)");
        boolean hasManual = false;
        Cursor pc = db.rawQuery("PRAGMA table_info(entries)", null);
        while (pc.moveToNext()) if ("title_manual".equals(pc.getString(1))) hasManual = true;
        pc.close();
        if (!hasManual)
            db.execSQL("ALTER TABLE entries ADD COLUMN title_manual INTEGER DEFAULT 0");
    }

    static void createTables(SQLiteDatabase db) {
        db.execSQL("PRAGMA foreign_keys=ON");
        // 原始忠实转写：一记录一份，raw_text 不可改（触发器在下）
        db.execSQL("CREATE TABLE IF NOT EXISTS transcripts("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "entry_id INTEGER NOT NULL UNIQUE REFERENCES entries(id) ON DELETE CASCADE,"
                + "raw_text TEXT NOT NULL, language TEXT DEFAULT 'zh-Hans',"
                + "model TEXT, source TEXT, created INTEGER)");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS transcripts_no_update "
                + "BEFORE UPDATE OF raw_text ON transcripts "
                + "BEGIN SELECT RAISE(ABORT,'raw transcript is immutable'); END");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS transcripts_no_delete "
                + "BEFORE DELETE ON transcripts "
                + "BEGIN SELECT RAISE(ABORT,'raw transcript is immutable'); END");
        // 整理稿/摘要/要点/待办/关键词：独立字段、带版本，永不覆盖原文
        db.execSQL("CREATE TABLE IF NOT EXISTS edited_notes("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "entry_id INTEGER NOT NULL REFERENCES entries(id) ON DELETE CASCADE,"
                + "kind TEXT NOT NULL, content TEXT NOT NULL, version INTEGER NOT NULL DEFAULT 1,"
                + "origin TEXT, created INTEGER, updated INTEGER,"
                + "UNIQUE(entry_id, kind, version))");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_notes_entry ON edited_notes(entry_id, kind)");
        // 标签多对多（旧 entries.tags 文本列保留兼容）
        db.execSQL("CREATE TABLE IF NOT EXISTS tags("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE, created INTEGER)");
        db.execSQL("CREATE TABLE IF NOT EXISTS entry_tags("
                + "entry_id INTEGER NOT NULL REFERENCES entries(id) ON DELETE CASCADE,"
                + "tag_id INTEGER NOT NULL REFERENCES tags(id) ON DELETE CASCADE,"
                + "PRIMARY KEY(entry_id, tag_id))");
        // 音频资产索引：文件与数据库分离，这里只存相对/绝对路径与校验信息
        db.execSQL("CREATE TABLE IF NOT EXISTS audio_assets("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "entry_id INTEGER REFERENCES entries(id) ON DELETE SET NULL,"
                + "path TEXT NOT NULL UNIQUE, format TEXT, duration_ms INTEGER,"
                + "size_bytes INTEGER, sha256 TEXT, created INTEGER, deleted INTEGER DEFAULT 0)");
        // MCP/敏感操作审计：只记动作与结果，不记令牌与正文
        db.execSQL("CREATE TABLE IF NOT EXISTS audit_log("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, actor TEXT, action TEXT,"
                + "target TEXT, result TEXT, created INTEGER)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_audit_created ON audit_log(created)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_entries_updated ON entries(updated)");
    }

    /** 从旧数据回填新表；全部 INSERT OR IGNORE，可重复执行。 */
    static void backfill(SQLiteDatabase db) {
        long now = System.currentTimeMillis();
        // 带音频的条目：其 body 即当时的转写，冻结为原始稿
        db.execSQL("INSERT OR IGNORE INTO transcripts(entry_id, raw_text, language, model, source, created) "
                + "SELECT id, IFNULL(body,''), 'zh-Hans', 'tinyasr-legacy', 'legacy-entry', created "
                + "FROM entries WHERE audio IS NOT NULL AND audio<>''");
        db.execSQL("INSERT OR IGNORE INTO audio_assets(entry_id, path, format, created) "
                + "SELECT MIN(id), audio, 'wav', MIN(created) FROM entries "
                + "WHERE audio IS NOT NULL AND audio<>'' GROUP BY audio");
        // 旧 tags 文本（空格分隔）拆入 tags/entry_tags
        Cursor c = db.rawQuery("SELECT id, tags FROM entries WHERE tags IS NOT NULL AND tags<>''", null);
        try {
            while (c.moveToNext()) {
                long entryId = c.getLong(0);
                for (String name : splitTags(c.getString(1))) {
                    long tagId = ensureTag(db, name, now);
                    ContentValues cv = new ContentValues();
                    cv.put("entry_id", entryId); cv.put("tag_id", tagId);
                    db.insertWithOnConflict("entry_tags", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
                }
            }
        } finally { c.close(); }
    }

    static String[] splitTags(String tags) {
        if (tags == null) return new String[0];
        List<String> out = new ArrayList<>();
        for (String t : tags.trim().split("\\s+")) if (!t.isEmpty()) out.add(t);
        return out.toArray(new String[0]);
    }

    static long ensureTag(SQLiteDatabase db, String name, long now) {
        Cursor c = db.rawQuery("SELECT id FROM tags WHERE name=?", new String[]{name});
        try {
            if (c.moveToFirst()) return c.getLong(0);
        } finally { c.close(); }
        ContentValues cv = new ContentValues();
        cv.put("name", name); cv.put("created", now);
        return db.insertWithOnConflict("tags", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
    }

    // FTS 索引列：标题/正文/标签/原始转写/整理稿（模块4 扩列，fts_version=2）
    private static final String FTS_SELECT =
            "SELECT e.id, IFNULL(e.title,''), IFNULL(e.body,''), IFNULL(e.tags,''), "
            + "IFNULL(t.raw_text,''), IFNULL(n.notes,'') FROM entries e "
            + "LEFT JOIN transcripts t ON t.entry_id=e.id "
            + "LEFT JOIN (SELECT entry_id, GROUP_CONCAT(content,' ') notes FROM edited_notes GROUP BY entry_id) n "
            + "ON n.entry_id=e.id";

    private static String ftsRefresh(String idExpr) {
        return "DELETE FROM entries_fts WHERE rowid=" + idExpr + "; "
                + "INSERT INTO entries_fts(rowid,title,body,tags,raw,notes) "
                + FTS_SELECT + " WHERE e.id=" + idExpr + ";";
    }

    /** 建 FTS5 索引与同步触发器；不支持 FTS5 的设备静默跳过（搜索回退 LIKE）。 */
    static synchronized void ensureFts(SQLiteDatabase db) {
        if (tableExists(db, "entries_fts") && metaInt(db, "fts_version", 1) >= 2) return;
        // 旧索引（只有 title/body/tags）升级：删触发器与旧表后按新列重建，只动索引不动数据
        for (String trg : new String[]{"entries_fts_ai", "entries_fts_ad", "entries_fts_au",
                "transcripts_fts_ai", "notes_fts_ai", "notes_fts_au", "notes_fts_ad"})
            db.execSQL("DROP TRIGGER IF EXISTS " + trg);
        db.execSQL("DROP TABLE IF EXISTS entries_fts");
        String mode = null;
        try {
            db.execSQL("CREATE VIRTUAL TABLE entries_fts USING fts5(title, body, tags, raw, notes, tokenize='trigram')");
            mode = "fts5-trigram";
        } catch (Exception e1) {
            try {
                db.execSQL("CREATE VIRTUAL TABLE entries_fts USING fts5(title, body, tags, raw, notes)");
                mode = "fts5-unicode61";
            } catch (Exception e2) {
                putMeta(db, "fts_mode", "none-like-fallback");
                putMeta(db, "fts_version", "2");
                return;
            }
        }
        db.execSQL("INSERT INTO entries_fts(rowid, title, body, tags, raw, notes) " + FTS_SELECT);
        db.execSQL("CREATE TRIGGER entries_fts_ai AFTER INSERT ON entries BEGIN "
                + ftsRefresh("new.id") + " END");
        db.execSQL("CREATE TRIGGER entries_fts_ad AFTER DELETE ON entries BEGIN "
                + "DELETE FROM entries_fts WHERE rowid=old.id; END");
        db.execSQL("CREATE TRIGGER entries_fts_au AFTER UPDATE ON entries BEGIN "
                + ftsRefresh("new.id") + " END");
        // 原始转写入库后同步（raw_text 本身不可改，无 UPDATE/DELETE 触发器需要）
        db.execSQL("CREATE TRIGGER transcripts_fts_ai AFTER INSERT ON transcripts BEGIN "
                + ftsRefresh("new.entry_id") + " END");
        // 整理稿增删改同步
        db.execSQL("CREATE TRIGGER notes_fts_ai AFTER INSERT ON edited_notes BEGIN "
                + ftsRefresh("new.entry_id") + " END");
        db.execSQL("CREATE TRIGGER notes_fts_au AFTER UPDATE ON edited_notes BEGIN "
                + ftsRefresh("new.entry_id") + " END");
        db.execSQL("CREATE TRIGGER notes_fts_ad AFTER DELETE ON edited_notes BEGIN "
                + ftsRefresh("old.entry_id") + " END");
        putMeta(db, "fts_mode", mode);
        putMeta(db, "fts_version", "2");
    }

    /**
     * FTS5 全文搜索，返回命中的 entry id（按相关度）。
     * 返回 null = FTS 不可用或查询太短（trigram 需 ≥3 字），调用方回退 LIKE 子串搜索。
     * 中文边界：trigram 支持任意 ≥3 字子串；1–2 字查询走 LIKE，保证不漏。
     */
    public static List<Long> searchIds(SQLiteDatabase db, String q) {
        if (q == null || q.trim().length() < 3) return null;
        if (!tableExists(db, "entries_fts")) return null;
        String phrase = "\"" + q.trim().replace("\"", "\"\"") + "\"";
        List<Long> ids = new ArrayList<>();
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT rowid FROM entries_fts WHERE entries_fts MATCH ? ORDER BY rank",
                    new String[]{phrase});
            while (c.moveToNext()) ids.add(c.getLong(0));
            return ids;
        } catch (Exception e) {
            return null;
        } finally { if (c != null) c.close(); }
    }

    /** 审计一条 MCP/敏感操作。失败不影响主流程。 */
    public static void audit(SQLiteDatabase db, String actor, String action, String target, String result) {
        try {
            ContentValues cv = new ContentValues();
            cv.put("actor", actor); cv.put("action", action);
            cv.put("target", target); cv.put("result", result);
            cv.put("created", System.currentTimeMillis());
            db.insert("audit_log", null, cv);
        } catch (Exception ignored) {}
    }

    /** 迁移前备份：优先 VACUUM INTO（一致性快照），不支持时文件拷贝。 */
    static void backupBeforeMigration(Context ctx, SQLiteDatabase db, int fromVersion) {
        try {
            File dir = new File(ctx.getFilesDir(), "backups");
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, "kb-before-v" + SCHEMA_VERSION + "-from-v" + fromVersion
                    + "-" + System.currentTimeMillis() + ".db");
            try {
                db.execSQL("VACUUM INTO '" + dst.getAbsolutePath().replace("'", "''") + "'");
                return;
            } catch (Exception vacuumUnsupported) {
                File src = new File(ctx.getFilesDir(), "kb.db");
                if (!src.exists() || src.length() == 0) return;
                try (FileInputStream in = new FileInputStream(src);
                     FileOutputStream out = new FileOutputStream(dst)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
        } catch (Exception ignored) {
            // 备份失败不阻塞迁移本身，但迁移仍是只增不改、事务回滚可恢复
        }
    }

    static boolean tableExists(SQLiteDatabase db, String name) {
        Cursor c = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name=?",
                new String[]{name});
        try { return c.moveToFirst(); } finally { c.close(); }
    }

    static int metaInt(SQLiteDatabase db, String key, int def) {
        Cursor c = db.rawQuery("SELECT value FROM schema_meta WHERE key=?", new String[]{key});
        try {
            if (c.moveToFirst() && c.getString(0) != null)
                return Integer.parseInt(c.getString(0));
        } catch (Exception ignored) {
        } finally { c.close(); }
        return def;
    }

    static void putMeta(SQLiteDatabase db, String key, String value) {
        ContentValues cv = new ContentValues();
        cv.put("key", key); cv.put("value", value);
        db.insertWithOnConflict("schema_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }
}
