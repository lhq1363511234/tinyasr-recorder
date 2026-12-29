package com.vinci.tinyrecorder;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.*;

/** 提醒/日程：表结构、闹钟调度、到点通知。提醒全部在本 App 内，不依赖别的软件。 */
public class Reminders {
    public static final String CHANNEL = "reminders";
    public static final String ACTION_FIRE = "com.vinci.tinyrecorder.REMINDER_FIRE";
    public static final String ACTION_DONE = "com.vinci.tinyrecorder.REMINDER_DONE";
    public static final String ACTION_SNOOZE = "com.vinci.tinyrecorder.REMINDER_SNOOZE";
    public static final int REPEAT_NONE = 0, REPEAT_DAILY = 1, REPEAT_WEEKLY = 2;
    public static final int PRI_LOW = 0, PRI_NORMAL = 1, PRI_HIGH = 2;

    public static SQLiteDatabase openDb(Context ctx) {
        SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(
                new File(ctx.getFilesDir(), "kb.db"), null);
        ensureTable(db);
        return db;
    }
    public static void ensureTable(SQLiteDatabase db) {
        // 原地升级：只加表，不动已有 entries/categories/recordings
        db.execSQL("CREATE TABLE IF NOT EXISTS reminders(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "title TEXT,note TEXT,trigger_at INTEGER,repeat_type INTEGER DEFAULT 0,"
                + "remind INTEGER DEFAULT 1,done INTEGER DEFAULT 0,entry_id INTEGER DEFAULT 0,"
                + "created INTEGER,updated INTEGER,priority INTEGER DEFAULT 1)");
        // 模块5 原地升级：旧表补 priority 列（默认普通），不动已有数据
        boolean hasPri = false;
        Cursor pc = db.rawQuery("PRAGMA table_info(reminders)", null);
        while (pc.moveToNext()) if ("priority".equals(pc.getString(1))) hasPri = true;
        pc.close();
        if (!hasPri) db.execSQL("ALTER TABLE reminders ADD COLUMN priority INTEGER DEFAULT 1");
    }
    public static String priorityName(int pri) {
        return pri == PRI_HIGH ? "高" : pri == PRI_LOW ? "低" : "普通";
    }
    public static String repeatName(int r) {
        return r == REPEAT_DAILY ? "每天" : r == REPEAT_WEEKLY ? "每周" : "不重复";
    }
    public static String fmt(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(ms));
    }
    /** 下一次触发时间（重复提醒推进到未来；不重复原样返回） */
    public static long nextTrigger(long triggerAt, int repeat) {
        long now = System.currentTimeMillis();
        if (repeat == REPEAT_NONE) return triggerAt;
        // 按本地时区日历推进（Calendar 加天/周），夏令时切换后仍保持同一钟点，
        // 不用固定毫秒步长（GPT 提醒层：重复规则和时区处理）
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(triggerAt);
        int field = repeat == REPEAT_DAILY ? Calendar.DAY_OF_MONTH : Calendar.WEEK_OF_YEAR;
        while (c.getTimeInMillis() <= now) c.add(field, 1);
        return c.getTimeInMillis();
    }

    public static boolean canExact(Context ctx) {
        if (Build.VERSION.SDK_INT < 31) return true;
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        return am != null && am.canScheduleExactAlarms();
    }
    static PendingIntent fireIntent(Context ctx, long id) {
        Intent i = new Intent(ctx, ReminderReceiver.class);
        i.setAction(ACTION_FIRE); i.putExtra("id", id);
        i.setData(Uri.parse("tinyrecorder://reminder/" + id));
        return PendingIntent.getBroadcast(ctx, (int) id, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
    /** 排闹钟：有精确权限用精确闹钟，没有降级非精确（可能延迟几分钟）兜底 */
    public static void schedule(Context ctx, long id, long triggerAt, boolean remind, boolean done) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = fireIntent(ctx, id);
        am.cancel(pi);
        if (!remind || done || triggerAt <= System.currentTimeMillis()) return;
        if (canExact(ctx)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
    }
    public static void cancel(Context ctx, long id) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.cancel(fireIntent(ctx, id));
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel((int) id);
    }
    /** 开机/启动后恢复：未来的重新排；重复的推进到下一次；已错过的一次性提醒补发通知 */
    public static void rescheduleAll(Context ctx) {
        SQLiteDatabase db = openDb(ctx);
        Cursor c = db.rawQuery("SELECT id,trigger_at,repeat_type FROM reminders WHERE remind=1 AND done=0", null);
        long now = System.currentTimeMillis();
        while (c.moveToNext()) {
            long id = c.getLong(0), t = c.getLong(1); int rep = c.getInt(2);
            if (rep != REPEAT_NONE && t <= now) {
                t = nextTrigger(t, rep);
                ContentValues cv = new ContentValues(); cv.put("trigger_at", t); cv.put("updated", now);
                db.update("reminders", cv, "id=?", new String[]{String.valueOf(id)});
            }
            if (t > now) schedule(ctx, id, t, true, false);
            else { // 一次性且已错过：补发通知并标记完成，避免静默丢失
                fireNow(ctx, db, id, true);
                ContentValues cv = new ContentValues(); cv.put("done", 1); cv.put("updated", now);
                db.update("reminders", cv, "id=?", new String[]{String.valueOf(id)});
            }
        }
        c.close(); db.close();
    }

    public static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "提醒/闹钟",
                NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("到点提醒：通知 + 铃声 + 震动");
        Uri sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        if (sound == null) sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        ch.setSound(sound, new android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
        ch.enableVibration(true);
        ch.setVibrationPattern(new long[]{0, 500, 300, 500, 300, 500});
        nm.createNotificationChannel(ch);
    }
    static PendingIntent actionIntent(Context ctx, String action, long id, int req) {
        Intent i = new Intent(ctx, ReminderReceiver.class);
        i.setAction(action); i.putExtra("id", id);
        i.setData(Uri.parse("tinyrecorder://reminder/" + id + "/" + action));
        return PendingIntent.getBroadcast(ctx, req, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
    /** 弹通知（heads-up + 全屏意图 + 完成/延后按钮），missed=true 表示开机补发 */
    public static void fireNow(Context ctx, SQLiteDatabase db, long id, boolean missed) {
        Cursor c = db.rawQuery("SELECT title,note,trigger_at,repeat_type,entry_id FROM reminders WHERE id=?",
                new String[]{String.valueOf(id)});
        if (!c.moveToFirst()) { c.close(); return; }
        String title = c.getString(0), note = c.getString(1);
        long t = c.getLong(2); int rep = c.getInt(3); long entryId = c.getLong(4); c.close();
        ensureChannel(ctx);
        Intent open = new Intent(ctx, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        open.putExtra("open_tab", "calendar");
        if (entryId > 0) open.putExtra("open_entry", entryId);
        PendingIntent contentPi = PendingIntent.getActivity(ctx, (int) (100000 + id), open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String text = (missed ? "（错过的提醒）" : "") + fmt(t)
                + (rep != REPEAT_NONE ? " · " + repeatName(rep) : "")
                + (note == null || note.isEmpty() ? "" : "\n" + note);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, CHANNEL) : new Notification.Builder(ctx);
        b.setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("⏰ " + (title == null ? "提醒" : title))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setCategory(Notification.CATEGORY_ALARM)
                .setPriority(Notification.PRIORITY_HIGH)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(contentPi)
                .setFullScreenIntent(contentPi, true)
                .setAutoCancel(true)
                .addAction(android.R.drawable.checkbox_on_background, "完成",
                        actionIntent(ctx, ACTION_DONE, id, (int) (200000 + id)))
                .addAction(android.R.drawable.ic_lock_idle_alarm, "延后10分钟",
                        actionIntent(ctx, ACTION_SNOOZE, id, (int) (300000 + id)));
        if (Build.VERSION.SDK_INT < 26) {
            Uri sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
            if (sound != null) b.setSound(sound);
            b.setVibrate(new long[]{0, 500, 300, 500});
        }
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify((int) id, b.build());
    }
}
