package com.ljk.wbmobile;

import static org.junit.Assert.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 旧版 Markdown 记忆文件：只读扫描、来源识别、预览、内容哈希（去重依据）。 */
public class LegacyMemoryScannerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private File write(File dir, String name, String content) throws Exception {
        if (!dir.exists()) assertTrue(dir.mkdirs());
        File f = new File(dir, name);
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return f;
    }

    @Test public void scansThreeLegacyLocations() throws Exception {
        File home = tmp.newFolder(".codebuddy");
        write(new File(home, "projects/sdcard/memory"), "MEMORY.md", "# 总览\n- 第一行\n- 第二行");
        write(new File(home, "memories/global"), "prefs.md", "偏好：报告用 Word\n第二行");
        write(new File(home, "memories/-sdcard"), "old.md", "老回退目录里的笔记");

        List<LegacyMemoryScanner.Entry> entries = LegacyMemoryScanner.scan(home);
        assertEquals(3, entries.size());
        java.util.Set<String> scopes = new java.util.HashSet<>();
        for (LegacyMemoryScanner.Entry e : entries) scopes.add(e.scope);
        assertTrue(scopes.contains("project:sdcard"));
        assertTrue(scopes.contains("global"));
        assertTrue(scopes.contains("project:-sdcard"));
    }

    @Test public void previewTakesFirstLinesAndIsBounded() throws Exception {
        File home = tmp.newFolder(".codebuddy2");
        write(new File(home, "memories/global"), "a.md", "\n\n# 标题\n第二条内容\n第三条\n第四条");
        List<LegacyMemoryScanner.Entry> entries = LegacyMemoryScanner.scan(home);
        assertEquals(1, entries.size());
        String p = entries.get(0).preview;
        assertTrue(p.contains("标题"));
        assertTrue(p.contains("第二条内容"));
        assertFalse(p.contains("第四条"));
        assertTrue(p.length() <= 120);
    }

    @Test public void sameContentSameHashDifferentPathSameHash() throws Exception {
        File home = tmp.newFolder(".codebuddy3");
        write(new File(home, "memories/global"), "a.md", "一样的内容");
        write(new File(home, "memories/global"), "b.md", "一样的内容");
        write(new File(home, "memories/global"), "c.md", "不一样的内容");
        List<LegacyMemoryScanner.Entry> entries = LegacyMemoryScanner.scan(home);
        assertEquals(3, entries.size());
        LegacyMemoryScanner.Entry a = null, b = null, c = null;
        for (LegacyMemoryScanner.Entry e : entries) {
            if (e.name.equals("a.md")) a = e;
            if (e.name.equals("b.md")) b = e;
            if (e.name.equals("c.md")) c = e;
        }
        assertNotNull(a);
        assertNotNull(b);
        assertNotNull(c);
        assertEquals(a.hash, b.hash);
        assertNotEquals(a.hash, c.hash);
        assertFalse(a.hash.isEmpty());
    }

    @Test public void missingAndEmptyDirsAreSafe() throws Exception {
        File missing = new File(tmp.getRoot(), "nope");
        assertTrue(LegacyMemoryScanner.scan(missing).isEmpty());
        File empty = tmp.newFolder(".codebuddy4");
        assertTrue(LegacyMemoryScanner.scan(empty).isEmpty());
    }

    @Test public void nonMdFilesAreIgnored() throws Exception {
        File home = tmp.newFolder(".codebuddy5");
        write(new File(home, "memories/global"), "note.txt", "忽略我");
        assertTrue(LegacyMemoryScanner.scan(home).isEmpty());
    }

    @Test public void interruptedOrUnconfirmedSaveKeepsOriginal() throws Exception {
        File f = write(tmp.getRoot(), "memory.md", "original");
        try {
            MemoryFiles.write(f, new byte[]{1}, false);
            fail("must not replace");
        } catch (java.nio.file.FileAlreadyExistsException expected) {
            assertEquals("original", new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        }
        MemoryFiles.write(f, "updated".getBytes(StandardCharsets.UTF_8), true);
        assertEquals("updated", new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        assertEquals(1, tmp.getRoot().list().length);
    }

    @Test public void oversizedImportMustNotKeepOnlyThePrefix() throws Exception {
        File path = tmp.newFile("large.md");
        Files.write(path.toPath(), new byte[(int) LegacyMemoryScanner.MAX_READ+1]);
        try {
            LegacyMemoryScanner.readAll(path);
            fail("large files require explicit handling");
        } catch (java.io.IOException expected) {
            assertEquals(LegacyMemoryScanner.MAX_READ+1, path.length());
        }
    }
}
