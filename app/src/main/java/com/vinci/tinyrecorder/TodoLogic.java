package com.vinci.tinyrecorder;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/** 待办分组/相对时间纯逻辑（无 Android 依赖，可桌面单测；模块5）。 */
public final class TodoLogic {
    private TodoLogic() {}

    /** 分组：0逾期 1今日 2即将到期 3已完成（已完成优先，不论时间）。 */
    public static int groupOf(long triggerAt, boolean done, long todayStart, long todayEnd) {
        if (done) return 3;
        if (triggerAt < todayStart) return 0;
        if (triggerAt < todayEnd) return 1;
        return 2;
    }
    public static long startOfDay(long ms) {
        Calendar c = Calendar.getInstance(); c.setTimeInMillis(ms);
        c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }
    /** 相对时间说法（本地时区）：逾期X天/今天 HH:mm/明天/周X/yyyy-MM-dd。 */
    public static String whenLabel(long t, long now) {
        long ds = startOfDay(now);
        Calendar e = Calendar.getInstance(); e.setTimeInMillis(ds); e.add(Calendar.DAY_OF_MONTH, 1);
        long de = e.getTimeInMillis();
        String hm = new SimpleDateFormat("HH:mm", Locale.US).format(new Date(t));
        if (t < ds) {
            long days = Math.round((ds - startOfDay(t)) / 86400000.0);
            return "逾期 " + days + " 天 · "
                    + new SimpleDateFormat("MM-dd", Locale.US).format(new Date(t)) + " " + hm;
        }
        if (t < de) return "今天 " + hm;
        Calendar e2 = Calendar.getInstance(); e2.setTimeInMillis(de); e2.add(Calendar.DAY_OF_MONTH, 1);
        if (t < e2.getTimeInMillis()) return "明天 " + hm;
        Calendar e7 = Calendar.getInstance(); e7.setTimeInMillis(de); e7.add(Calendar.DAY_OF_MONTH, 6);
        if (t < e7.getTimeInMillis())
            return new SimpleDateFormat("E", Locale.CHINA).format(new Date(t)) + " " + hm;
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(t)) + " " + hm;
    }
}
