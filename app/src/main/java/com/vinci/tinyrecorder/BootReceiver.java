package com.vinci.tinyrecorder;

import android.content.*;

/** 开机后恢复未触发的提醒（错过的补发通知） */
public class BootReceiver extends BroadcastReceiver {
    public void onReceive(Context ctx, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                || "android.intent.action.QUICKBOOT_POWERON".equals(intent.getAction()))
            Reminders.rescheduleAll(ctx);
    }
}
