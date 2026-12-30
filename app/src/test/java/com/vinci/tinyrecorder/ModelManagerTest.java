package com.vinci.tinyrecorder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;

/** 模型元数据与校验单测：锁定版本/哈希形态、SHA-256 计算正确性。 */
public class ModelManagerTest {

    @Test public void tiersPinnedWithRealMetadata() {
        assertEquals(2, ModelManager.TIERS.length);
        assertTrue(ModelManager.TIER_06B.isDefault);
        assertEquals(484220320L, ModelManager.TIER_06B.sizeBytes);
        assertEquals(1282439584L, ModelManager.TIER_17B.sizeBytes);
        for (ModelManager.Tier t : ModelManager.TIERS) {
            assertTrue(t.url.startsWith("https://huggingface.co/bartowski/"));
            assertTrue("URL 须锁定 revision 而非 main", !t.url.contains("/resolve/main/"));
            assertEquals(64, t.sha256.length());
            assertTrue(t.sha256.matches("[0-9a-f]{64}"));
            assertEquals("Apache-2.0", t.license);
            assertTrue(t.origin().contains(LlmEngine.LLAMA_CPP_VERSION));
            assertTrue(t.fileName.endsWith(".gguf"));
        }
        assertEquals(ModelManager.TIER_06B, ModelManager.tierById("unknown"));
        assertEquals(ModelManager.TIER_17B, ModelManager.tierById("qwen3-1.7b"));
    }

    @Test public void sha256HexMatchesKnownVector() throws Exception {
        File f = Files.createTempFile("sha-test", ".bin").toFile();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write("abc".getBytes("UTF-8"));
        }
        // NIST 已知向量：SHA-256("abc")
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                ModelManager.sha256Hex(f));
        f.delete();
    }
}
