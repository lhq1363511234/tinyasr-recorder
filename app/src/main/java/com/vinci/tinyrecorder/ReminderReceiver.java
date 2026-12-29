package com.vinci.tinyrecorder;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

/** 闹钟到点 / 通知按钮（完成、延后10分钟） */
public class ReminderReceiver extends BroadcastReceiver {
    public void onReceive(Context ctx, Intent intent) {
        long id = intent.getLongExtra("id", -1);
        if (id < 0) return;
        String action = intent.getAction();
        SQLiteDatabase db = Reminders.openDb(ctx);
        try {
            if (Reminders.ACTION_DONE.equals(action)) {
                ContentValues cv = new ContentValues();
                cv.put("done", 1); cv.put("updated", System.currentTimeMillis());
                db.update("reminders", cv, "id=?", new String[]{String.valueOf(id)});
                Reminders.cancel(ctx, id);
            } else if (Reminders.ACTION_SNOOZE.equals(action)) {
                long t = System.currentTimeMillis() + 10 * 60000L;
                ContentValues cv = new ContentValues();
                cv.put("trigger_at", t); cv.put("done", 0); cv.put("updated", System.currentTimeMillis());
                db.update("reminders", cv, "id=?", new String[]{String.valueOf(id)});
                Reminders.cancel(ctx, id); // 先撤通知，再排延后的闹钟
                Reminders.schedule(ctx, id, t, true, false);
            } else { // ACTION_FIRE 到点
                Cursor c = db.rawQuery(
                        "SELECT trigger_at,repeat_type,remind,done FROM reminders WHERE id=?",
                        new String[]{String.valueOf(id)});
                if (!c.moveToFirst()) { c.close(); return; }
                long t = c.getLong(0); int rep = c.getInt(1);
                boolean remind = c.getInt(2) == 1, done = c.getInt(3) == 1; c.close();
                if (!remind || done) return;
                Reminders.fireNow(ctx, db, id, false);
                if (rep != Reminders.REPEAT_NONE) { // 重复：推进并排下一次
                    long next = Reminders.nextTrigger(t, rep);
                    ContentValues cv = new ContentValues();
                    cv.put("trigger_at", next); cv.put("updated", System.currentTimeMillis());
                    db.update("reminders", cv, "id=?", new String[]{String.valueOf(id)});
                    Reminders.schedule(ctx, id, next, true, false);
                } else { // 一次性：标记完成（通知上的延后可再激活）
                    ContentValues cv = new ContentValues();
                    cv.put("done", 1); cv.put("updated", System.currentTimeMillis());
                    db.update("reminders", cv, "id=?", new String[]{String.valueOf(id)});
                }
            }
        } finally { db.close(); }
    }
}
