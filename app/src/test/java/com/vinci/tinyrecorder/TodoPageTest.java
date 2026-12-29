package com.vinci.tinyrecorder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Calendar;

/** 模块5 纯逻辑单测：待办分组与相对时间说法（本地时区）。 */
public class TodoPageTest {
    private long at(int y, int mo, int d, int h) {
        Calendar c = Calendar.getInstance(); c.clear(); c.set(y, mo, d, h, 0);
        return c.getTimeInMillis();
    }
    @Test public void grouping() {
        long ds = at(2026, 11, 30, 0), de = at(2026, 11, 31, 0);
        assertEquals(0, TodoLogic.groupOf(at(2026, 11, 29, 9), false, ds, de)); // 逾期
        assertEquals(1, TodoLogic.groupOf(at(2026, 11, 30, 9), false, ds, de)); // 今日
        assertEquals(2, TodoLogic.groupOf(at(2027, 0, 2, 9), false, ds, de));   // 即将
        assertEquals(3, TodoLogic.groupOf(at(2026, 11, 29, 9), true, ds, de));  // 已完成优先
    }
    @Test public void labels() {
        long now = at(2026, 11, 30, 10);
        assertTrue(TodoLogic.whenLabel(at(2026, 11, 28, 9), now).startsWith("逾期 2 天"));
        assertEquals("今天 15:00", TodoLogic.whenLabel(at(2026, 11, 30, 15), now));
        assertEquals("明天 09:00", TodoLogic.whenLabel(at(2026, 11, 31, 9), now));
    }
}
