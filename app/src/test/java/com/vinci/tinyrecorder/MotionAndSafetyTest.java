package com.vinci.tinyrecorder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.IOException;
import java.util.Calendar;

/** 模块8 纯逻辑单测：减少动态判定、提醒推进、备份路径安全与校验工具。 */
public class MotionAndSafetyTest {

    @Test public void reducedMotionWhenScaleZero() {
        assertTrue(Design.reducedMotion(0f, 1f));
        assertTrue(Design.reducedMotion(1f, 0f));
        assertTrue(Design.reducedMotion(0f, 0f));
        assertFalse(Design.reducedMotion(1f, 1f));
        assertFalse(Design.reducedMotion(0.5f, 1f)); // 调慢不等于关闭
    }

    @Test public void nextTriggerAdvancesToFutureKeepingClockTime() {
        Calendar past = Calendar.getInstance();
        past.add(Calendar.DAY_OF_MONTH, -3);
        past.set(Calendar.HOUR_OF_DAY, 9); past.set(Calendar.MINUTE, 30);
        long next = Reminders.nextTrigger(past.getTimeInMillis(), Reminders.REPEAT_DAILY);
        assertTrue(next > System.currentTimeMillis());
        Calendar c = Calendar.getInstance(); c.setTimeInMillis(next);
        assertEquals(9, c.get(Calendar.HOUR_OF_DAY));
        assertEquals(30, c.get(Calendar.MINUTE));
        // 不重复原样返回（哪怕已过去，调度层另行处理）
        assertEquals(past.getTimeInMillis(),
                Reminders.nextTrigger(past.getTimeInMillis(), Reminders.REPEAT_NONE));
        assertEquals("高", Reminders.priorityName(Reminders.PRI_HIGH));
        assertEquals("每周", Reminders.repeatName(Reminders.REPEAT_WEEKLY));
    }

    @Test public void backupPathSafety() throws Exception {
        BackupManager.checkSafePath("recordings/a.wav"); // 正常相对路径放行
        for (String bad : new String[]{"/etc/passwd", "../secret", "a/../../b", null}) {
            try {
                BackupManager.checkSafePath(bad);
                fail("应拒绝不安全路径: " + bad);
            } catch (IOException expected) { /* 预期 */ }
        }
    }

    @Test public void hexAndHumanSize() {
        assertEquals("00ff10", BackupManager.hex(new byte[]{0, (byte) 0xff, 0x10}));
        assertEquals("", BackupManager.hex(new byte[0]));
        assertTrue(BackupManager.humanSize(500).contains("500"));
        assertTrue(BackupManager.humanSize(5L * 1024 * 1024).contains("MB"));
    }
}
