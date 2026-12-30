package com.vinci.tinyrecorder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;

/** 录音改名事务单测：清洗、默认标题判定、重名追加、DB 失败回滚。 */
public class RecordingRenameServiceTest {

    @Test public void sanitizeTitle() {
        assertEquals("仓库盘点", RecordingRenameService.sanitizeTitle("仓库/盘点:"));
        assertEquals("a b", RecordingRenameService.sanitizeTitle("  a   b  "));
        assertEquals("", RecordingRenameService.sanitizeTitle("///"));
        assertEquals("", RecordingRenameService.sanitizeTitle(null));
        String long16 = RecordingRenameService.sanitizeTitle("一二三四五六七八九十甲乙丙丁戊己庚辛");
        assertEquals(16, long16.length());
    }

    @Test public void defaultTitleDetection() {
        assertTrue(RecordingRenameService.isDefaultTitle("录音 12-30 07:00"));
        assertTrue(RecordingRenameService.isDefaultTitle("录音 20261230-070000"));
        assertTrue(RecordingRenameService.isDefaultTitle("无题"));
        assertTrue(RecordingRenameService.isDefaultTitle(""));
        assertTrue(RecordingRenameService.isDefaultTitle(null));
        assertFalse(RecordingRenameService.isDefaultTitle("凤凰山看茶"));
        assertFalse(RecordingRenameService.isDefaultTitle("录音 12-30")); // 不完整格式不算默认
    }

    @Test public void renameSuccessAndDuplicateSuffix() throws Exception {
        File dir = Files.createTempDirectory("rename-test").toFile();
        File wav = new File(dir, "20261230-070000.wav");
        write(wav);
        final String[] synced = new String[2];
        RecordingRenameService.Outcome o = RecordingRenameService.renameWithSync(
                wav, "仓库盘点", System.currentTimeMillis(), (oldPath, newPath, title) -> {
                    synced[0] = oldPath; synced[1] = newPath;
                });
        assertEquals(RecordingRenameService.Outcome.RENAMED, o);
        assertFalse(wav.exists());
        assertTrue(new File(synced[1]).exists());
        assertTrue(synced[1].endsWith(".wav"));
        assertTrue(new File(synced[1]).getName().startsWith("仓库盘点_"));

        // 同标题同分钟重名追加序号
        File wav2 = new File(dir, "20261230-070100.wav");
        write(wav2);
        long sameMinute = new File(synced[1]).lastModified();
        final String[] synced2 = new String[1];
        RecordingRenameService.renameWithSync(wav2, "仓库盘点", sameMinute,
                (oldPath, newPath, title) -> synced2[0] = newPath);
        assertTrue(new File(synced2[0]).exists());
        assertFalse(synced[0].equals(synced2[0]));
    }

    @Test public void dbFailureRollsBackFile() throws Exception {
        File dir = Files.createTempDirectory("rename-rollback").toFile();
        File wav = new File(dir, "20261230-080000.wav");
        write(wav);
        RecordingRenameService.Outcome o = RecordingRenameService.renameWithSync(
                wav, "新标题", System.currentTimeMillis(), (oldPath, newPath, title) -> {
                    throw new IllegalStateException("db boom");
                });
        assertEquals(RecordingRenameService.Outcome.FAILED_ROLLED_BACK, o);
        assertTrue("DB 失败后文件必须回到原路径", wav.exists());
        File[] left = dir.listFiles();
        assertEquals(1, left.length);
        assertEquals("20261230-080000.wav", left[0].getName());
    }

    @Test public void missingFileSkipped() {
        RecordingRenameService.Outcome o = RecordingRenameService.renameWithSync(
                new File("/nonexistent/20261230.wav"), "标题",
                System.currentTimeMillis(), (a, b, c) -> {});
        assertEquals(RecordingRenameService.Outcome.SKIPPED_NO_FILE, o);
    }

    private static void write(File f) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(new byte[44]);
        }
    }
}
