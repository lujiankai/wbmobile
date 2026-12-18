package com.ljk.wbmobile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 旧版 Markdown 记忆文件的只读扫描（升级迁移用）。
 *
 * 覆盖三种历史目录（都在 &lt;filesDir&gt;/home/.codebuddy 下）：
 *   projects/&lt;目录标识&gt;/memory/*.md   —— 引擎 PathUtils.getProjectMemoryDir 的默认位置，也是 /_memory 管的地方
 *   memories/global/*.md              —— 全局
 *   memories/&lt;目录标识&gt;/*.md        —— 引擎的老回退目录（getProjectMemoryDir 里 memoris/&lt;dir&gt; 分支）
 *
 * 只读，不改原文件；不在这里决定归属——返回来源、大小、内容哈希和摘要预览，交给用户挑。
 */
final class LegacyMemoryScanner {
    static final int PREVIEW_BYTES = 65536;
    static final long MAX_READ = 2L * 1024 * 1024;

    private LegacyMemoryScanner() {
    }

    static class Entry {
        String path;
        String scope;     // global | project:<目录标识>
        String name;
        long bytes;
        long mtime;
        String hash;
        String preview;
        boolean oversized;
    }

    static List<Entry> scan(File codebuddyHome) {
        List<Entry> out = new ArrayList<>();
        if (codebuddyHome == null || !codebuddyHome.isDirectory()) return out;
        File projects = new File(codebuddyHome, "projects");
        File[] dirs = projects.listFiles();
        if (dirs != null) {
            Arrays.sort(dirs);
            for (File dir : dirs) {
                if (dir.isDirectory()) {
                    scanDir(out, new File(dir, "memory"), "project:" + dir.getName());
                }
            }
        }
        File memories = new File(codebuddyHome, "memories");
        File[] sub = memories.listFiles();
        if (sub != null) {
            Arrays.sort(sub);
            for (File dir : sub) {
                if (!dir.isDirectory()) continue;
                if ("global".equals(dir.getName())) {
                    scanDir(out, dir, "global");
                } else {
                    scanDir(out, dir, "project:" + dir.getName());
                }
            }
        }
        return out;
    }

    private static void scanDir(List<Entry> out, File dir, String scope) {
        File[] files = dir.listFiles();
        if (files == null) return;
        Arrays.sort(files);
        for (File f : files) {
            if (!f.isFile() || !f.getName().endsWith(".md")) continue;
            Entry e = readEntry(f, scope);
            if (e != null) out.add(e);
        }
    }

    private static Entry readEntry(File f, String scope) {
        try {
            if (!f.getCanonicalFile().equals(f.getAbsoluteFile())) return null;
            long len = f.length();
            int cap = (int) Math.min(len == 0 ? 1 : len, MAX_READ);
            byte[] buf = new byte[cap];
            int off = 0;
            FileInputStream in = new FileInputStream(f);
            try {
                while (off < cap) {
                    int n = in.read(buf, off, cap - off);
                    if (n <= 0) break;
                    off += n;
                }
            } finally {
                in.close();
            }
            Entry e = new Entry();
            e.path = f.getAbsolutePath();
            e.scope = scope;
            e.name = f.getName();
            e.bytes = len;
            e.mtime = f.lastModified();
            e.oversized = len > MAX_READ;
            byte[] data = Arrays.copyOf(buf, off);
            e.hash = sha256(data);
            e.preview = preview(data);
            return e;
        } catch (Throwable th) {
            return null; // 读失败就跳过，不做空写
        }
    }

    /** 预览：前几条非空行，裁到 120 字以内。 */
    static String preview(byte[] data) {
        int n = Math.min(data.length, PREVIEW_BYTES);
        String text = new String(data, 0, n, StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        int lines = 0;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" / ");
            sb.append(line);
            lines++;
            if (lines >= 3 || sb.length() >= 120) break;
        }
        return MemoryRanking.oneLine(sb.toString(), 120);
    }

    static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    static byte[] readAll(File f) throws java.io.IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() + n > MAX_READ) throw new java.io.IOException("旧文件超过允许读取的大小");
                bos.write(buf, 0, n);
            }
        } finally {
            in.close();
        }
        return bos.toByteArray();
    }
}
