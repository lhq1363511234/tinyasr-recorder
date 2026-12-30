package com.vinci.tinyrecorder;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 整理结果与候选行程的存储层（定版方案 §二数据边界的 DB 执行者）：
 *
 * - 整理结果只写 edited_notes 新版本，origin 如实标注引擎；transcripts 永不触碰；
 * - 用户手动改过的整理字段（最新版 origin=manual）自动结果不覆盖；
 * - 候选行程只进 extracted_events(status=pending)，用户逐条确认后才由
 *   confirmEvent 写 reminders 并调用 Reminders.schedule——确认前 reminders 零新增；
 * - 无时间事项以 start_at=NULL 的候选保存（todos），不塞入日历；
 * - 全部敏感动作留 audit_log。
 */
public final class OrganizeStore {
    private OrganizeStore() {}

    // ---------- edited_notes ----------
    /** 写一个整理字段的新版本。respectManual=true 时最新版为手动编辑则跳过。返回是否写入。 */
    public static boolean saveNote(SQLiteDatabase db, long entryId, String kind,
                                   String content, String origin, boolean respectManual) {
        if (content == null) content = "";
        Cursor c = db.rawQuery("SELECT content,origin FROM edited_notes WHERE entry_id=? AND kind=?"
                + " ORDER BY version DESC LIMIT 1",
                new String[]{String.valueOf(entryId), kind});
        String cur = null, curOrigin = null;
        if (c.moveToFirst()) { cur = c.getString(0); curOrigin = c.getString(1); }
        c.close();
        if (content.equals(cur == null ? "" : cur)) return false;
        if (respectManual && "manual".equals(curOrigin)) return false;
        Cursor m = db.rawQuery("SELECT IFNULL(MAX(version),0) FROM edited_notes"
                + " WHERE entry_id=? AND kind=?",
                new String[]{String.valueOf(entryId), kind});
        int v = (m.moveToFirst() ? m.getInt(0) : 0) + 1;
        m.close();
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("entry_id", entryId); cv.put("kind", kind); cv.put("content", content);
        cv.put("version", v); cv.put("origin", origin);
        cv.put("created", now); cv.put("updated", now);
        return db.insert("edited_notes", null, cv) > 0;
    }

    public static String latestNoteOrigin(SQLiteDatabase db, long entryId, String kind) {
        Cursor c = db.rawQuery("SELECT origin FROM edited_notes WHERE entry_id=? AND kind=?"
                + " ORDER BY version DESC LIMIT 1",
                new String[]{String.valueOf(entryId), kind});
        String s = c.moveToFirst() ? c.getString(0) : null;
        c.close();
        return s;
    }

    /** 把结构化结果写入 edited_notes（summary/keypoints/todos/keywords）。 */
    public static void saveResultNotes(SQLiteDatabase db, long entryId,
                                       OrganizeTypes.Result r, boolean respectManual) {
        saveNote(db, entryId, "summary", r.summary, r.origin, respectManual);
        saveNote(db, entryId, "keypoints", String.join("\n", r.keyPoints), r.origin, respectManual);
        List<String> todoTitles = new ArrayList<>();
        for (OrganizeTypes.Todo t : r.todos) todoTitles.add(t.title);
        saveNote(db, entryId, "todos", String.join("\n", todoTitles), r.origin, respectManual);
        saveNote(db, entryId, "keywords", String.join(" ", r.tags), r.origin, respectManual);
    }

    /** 标签只增合并（不删用户已有标签），同步 entries.tags 与 entry_tags。 */
    public static void mergeTags(SQLiteDatabase db, long entryId, List<String> newTags) {
        if (newTags == null || newTags.isEmpty()) return;
        Cursor c = db.rawQuery("SELECT tags FROM entries WHERE id=?",
                new String[]{String.valueOf(entryId)});
        String cur = c.moveToFirst() && c.getString(0) != null ? c.getString(0) : "";
        c.close();
        Set<String> all = new HashSet<>();
        List<String> ordered = new ArrayList<>();
        for (String t : MemoryDb.splitTags(cur)) if (all.add(t)) ordered.add(t);
        boolean changed = false;
        for (String t : newTags) if (all.add(t)) { ordered.add(t); changed = true; }
        if (!changed) return;
        ContentValues cv = new ContentValues();
        cv.put("tags", String.join(" ", ordered));
        cv.put("updated", System.currentTimeMillis());
        db.update("entries", cv, "id=?", new String[]{String.valueOf(entryId)});
        db.delete("entry_tags", "entry_id=?", new String[]{String.valueOf(entryId)});
        long now = System.currentTimeMillis();
        for (String name : ordered) {
            long tagId = MemoryDb.ensureTag(db, name, now);
            ContentValues tv = new ContentValues();
            tv.put("entry_id", entryId); tv.put("tag_id", tagId);
            db.insertWithOnConflict("entry_tags", null, tv, SQLiteDatabase.CONFLICT_IGNORE);
        }
    }

    // ---------- 候选行程 extracted_events ----------
    /** 已有未完成提醒（冲突/重复检测输入）。 */
    public static List<OutputValidator.ExistingReminder> existingReminders(SQLiteDatabase db) {
        List<OutputValidator.ExistingReminder> out = new ArrayList<>();
        Cursor c = db.rawQuery("SELECT title,trigger_at FROM reminders WHERE done=0", null);
        while (c.moveToNext()) out.add(new OutputValidator.ExistingReminder(
                c.getString(0), c.getLong(1)));
        c.close();
        return out;
    }

    /**
     * 保存候选行程与无时间待办（status=pending）。
     * 同条目同名同刻的 pending 候选不重复插入（重触发整理不堆重复）。
     * @return 新增候选数
     */
    public static int saveCandidates(SQLiteDatabase db, long entryId,
                                     OrganizeTypes.Result r) {
        int added = 0;
        long now = System.currentTimeMillis();
        for (OrganizeTypes.Event e : r.events) {
            if (candidateExists(db, entryId, e.title, e.startAt)) continue;
            ContentValues cv = eventValues(entryId, e.title, e.startAt, e.endAt,
                    e.location, e.note, e.evidence, e.confidence, r.origin, now);
            long id = db.insert("extracted_events", null, cv);
            if (id > 0) { e.id = id; e.entryId = entryId; added++; }
        }
        for (OrganizeTypes.Todo t : r.todos) {
            if (candidateExists(db, entryId, t.title, -1)) continue;
            ContentValues cv = eventValues(entryId, t.title, -1, -1,
                    "", "", t.evidence, t.confidence, r.origin, now);
            if (db.insert("extracted_events", null, cv) > 0) added++;
        }
        if (added > 0)
            MemoryDb.audit(db, r.origin, "candidates_saved",
                    "entry:" + entryId, "pending+" + added);
        return added;
    }

    private static ContentValues eventValues(long entryId, String title, long startAt,
                                             long endAt, String location, String note,
                                             String evidence, double confidence,
                                             String origin, long now) {
        ContentValues cv = new ContentValues();
        cv.put("entry_id", entryId);
        cv.put("title", title);
        if (startAt > 0) cv.put("start_at", startAt); else cv.putNull("start_at");
        if (endAt > 0) cv.put("end_at", endAt); else cv.putNull("end_at");
        cv.put("location", location == null ? "" : location);
        cv.put("note", note == null ? "" : note);
        cv.put("evidence", evidence == null ? "" : evidence);
        cv.put("confidence", confidence);
        cv.put("status", "pending");
        cv.put("origin", origin);
        cv.put("created", now);
        cv.put("updated", now);
        return cv;
    }

    private static boolean candidateExists(SQLiteDatabase db, long entryId,
                                           String title, long startAt) {
        Cursor c;
        if (startAt > 0) {
            c = db.rawQuery("SELECT id FROM extracted_events WHERE entry_id=? AND title=?"
                    + " AND start_at=? AND status='pending'",
                    new String[]{String.valueOf(entryId), title, String.valueOf(startAt)});
        } else {
            c = db.rawQuery("SELECT id FROM extracted_events WHERE entry_id=? AND title=?"
                    + " AND start_at IS NULL AND status='pending'",
                    new String[]{String.valueOf(entryId), title});
        }
        boolean exists = c.moveToFirst();
        c.close();
        return exists;
    }

    /** 某条目的待确认候选（有时间的在前，按时间升序；无时间的待办在后）。 */
    public static List<OrganizeTypes.Event> pendingCandidates(SQLiteDatabase db, long entryId) {
        List<OrganizeTypes.Event> out = new ArrayList<>();
        Cursor c = db.rawQuery("SELECT id,title,start_at,end_at,location,note,evidence,confidence"
                + " FROM extracted_events WHERE entry_id=? AND status='pending'"
                + " ORDER BY (start_at IS NULL), start_at, id",
                new String[]{String.valueOf(entryId)});
        long now = System.currentTimeMillis();
        List<OutputValidator.ExistingReminder> existing = existingReminders(db);
        while (c.moveToNext()) {
            OrganizeTypes.Event e = new OrganizeTypes.Event();
            e.id = c.getLong(0);
            e.entryId = entryId;
            e.title = c.getString(1) == null ? "" : c.getString(1);
            e.startAt = c.isNull(2) ? -1 : c.getLong(2);
            e.endAt = c.isNull(3) ? -1 : c.getLong(3);
            e.location = c.getString(4) == null ? "" : c.getString(4);
            e.note = c.getString(5) == null ? "" : c.getString(5);
            e.evidence = c.getString(6) == null ? "" : c.getString(6);
            e.confidence = c.getDouble(7);
            if (e.hasTime()) {
                e.past = e.startAt < now;
                for (OutputValidator.ExistingReminder ex : existing) {
                    long diff = Math.abs(ex.triggerAt - e.startAt);
                    if (diff <= OutputValidator.CONFLICT_WINDOW_MS) {
                        if (diff < 60000 && OutputValidator.normTitle(ex.title)
                                .equals(OutputValidator.normTitle(e.title))) e.duplicate = true;
                        else e.conflict = true;
                    }
                }
            }
            e.defaultChecked = e.hasTime() && !e.past && !e.duplicate
                    && e.confidence >= OutputValidator.MIN_CONFIDENCE_CHECKED;
            out.add(e);
        }
        c.close();
        return out;
    }

    public static int pendingCount(SQLiteDatabase db, long entryId) {
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM extracted_events"
                + " WHERE entry_id=? AND status='pending'",
                new String[]{String.valueOf(entryId)});
        int n = c.moveToFirst() ? c.getInt(0) : 0;
        c.close();
        return n;
    }

    /** 用户编辑候选（标题/时间/地点/备注）后保存，仍为 pending。 */
    public static void updateCandidate(SQLiteDatabase db, OrganizeTypes.Event e) {
        ContentValues cv = new ContentValues();
        cv.put("title", e.title);
        if (e.startAt > 0) cv.put("start_at", e.startAt); else cv.putNull("start_at");
        if (e.endAt > 0) cv.put("end_at", e.endAt); else cv.putNull("end_at");
        cv.put("location", e.location);
        cv.put("note", e.note);
        cv.put("updated", System.currentTimeMillis());
        db.update("extracted_events", cv, "id=? AND status='pending'",
                new String[]{String.valueOf(e.id)});
    }

    public static void dismissCandidate(SQLiteDatabase db, long candidateId, String actor) {
        ContentValues cv = new ContentValues();
        cv.put("status", "dismissed");
        cv.put("updated", System.currentTimeMillis());
        int rows = db.update("extracted_events", cv, "id=? AND status='pending'",
                new String[]{String.valueOf(candidateId)});
        if (rows > 0) MemoryDb.audit(db, actor, "candidate_dismissed",
                "candidate:" + candidateId, "ok");
    }

    /**
     * 用户逐条确认后写入提醒——全系统唯一把候选变成 reminders 的入口。
     * 无时间的候选拒绝确认（必须先在确认页补时间），绝不塞入日历。
     * @return 新 reminders id，-1 = 拒绝/失败
     */
    public static long confirmCandidate(Context ctx, SQLiteDatabase db,
                                        OrganizeTypes.Event e, String actor) {
        if (!e.hasTime()) return -1;
        long now = System.currentTimeMillis();
        long reminderId = -1;
        db.beginTransaction();
        try {
            // 防重复确认：候选必须仍为 pending
            Cursor c = db.rawQuery("SELECT status FROM extracted_events WHERE id=?",
                    new String[]{String.valueOf(e.id)});
            boolean pending = c.moveToFirst() && "pending".equals(c.getString(0));
            c.close();
            if (!pending) return -1;
            StringBuilder note = new StringBuilder();
            if (!e.location.isEmpty()) note.append("地点：").append(e.location);
            if (!e.note.isEmpty()) {
                if (note.length() > 0) note.append('\n');
                note.append(e.note);
            }
            if (e.endAt > e.startAt) {
                if (note.length() > 0) note.append('\n');
                note.append("结束：").append(Reminders.fmt(e.endAt));
            }
            ContentValues cv = new ContentValues();
            cv.put("title", e.title);
            cv.put("note", note.toString());
            cv.put("trigger_at", e.startAt);
            cv.put("repeat_type", Reminders.REPEAT_NONE);
            cv.put("remind", 1);
            cv.put("done", 0);
            cv.put("entry_id", e.entryId);
            cv.put("priority", Reminders.PRI_NORMAL);
            cv.put("created", now);
            cv.put("updated", now);
            reminderId = db.insert("reminders", null, cv);
            if (reminderId <= 0) return -1;
            ContentValues up = new ContentValues();
            up.put("status", "confirmed");
            up.put("reminder_id", reminderId);
            up.put("updated", now);
            db.update("extracted_events", up, "id=?", new String[]{String.valueOf(e.id)});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        Reminders.schedule(ctx, reminderId, e.startAt, true, false);
        MemoryDb.audit(db, actor, "candidate_confirmed",
                "candidate:" + e.id, "reminder:" + reminderId);
        return reminderId;
    }
}
