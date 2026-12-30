package com.vinci.tinyrecorder;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** 纯逻辑单测（不依赖 Android 运行时）；数据库迁移/FTS/触发器见 docs/TEST_PLAN.md 的真机与仪器测试清单。 */
public class MemoryDbTest {
    @Test public void schemaVersionIs3() {
        assertEquals(3, MemoryDb.SCHEMA_VERSION);
    }

    @Test public void splitTagsHandlesSpacesAndEmpty() {
        assertArrayEquals(new String[]{"录音", "茶"}, MemoryDb.splitTags("录音  茶 "));
        assertArrayEquals(new String[0], MemoryDb.splitTags(""));
        assertArrayEquals(new String[0], MemoryDb.splitTags(null));
        assertArrayEquals(new String[]{"生活"}, MemoryDb.splitTags("生活"));
    }
}
