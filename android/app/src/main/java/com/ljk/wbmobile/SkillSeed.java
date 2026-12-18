package com.ljk.wbmobile;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/* loaded from: classes.dex */
final class SkillSeed {
    private static final String MARK = "wb-seed:v2";
    private static final String NAME = "vscreen";

    private SkillSeed() {
    }

    static void install(Context context) {
        String readAsset;
        String readText;
        try {
            File file = new File(Engine.homeDir(context), ".codebuddy");
            if (new File(new File(file, "skills-disabled"), NAME).exists() || (readAsset = readAsset(context, "vscreen/SKILL.md")) == null || readAsset.isEmpty()) {
                return;
            }
            if (readAsset.indexOf(MARK) < 0) {
                readAsset = readAsset + "\n<!-- " + MARK + " -->\n";
            }
            File file2 = new File(new File(file, "skills"), NAME);
            File file3 = new File(file2, "SKILL.md");
            boolean replace = file3.exists();
            if (replace) {
                readText = readText(file3);
                if (readText == null || readText.equals(readAsset)) return;
                // 只更新已知的原版 v1。即使用户保留了标记，也不覆盖改写的技能。
                String digest = LegacyMemoryScanner.sha256(
                        readText.replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8));
                if (!"4db3568e7d5be7d83c582cb636aa2a0e3643e2a2fd7cc64f8acd8b3eaa5ecc61".equals(digest)) return;
            }
            if (!file2.isDirectory() && !file2.mkdirs()) {
                return;
            }
            MemoryFiles.write(file3, readAsset.getBytes(StandardCharsets.UTF_8), replace);
        } catch (Throwable th2) {
        }
    }

    private static String readAsset(Context context, String str) {
        try {
            InputStream open = context.getAssets().open(str);
            try {
                ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
                byte[] bArr = new byte[8192];
                while (true) {
                    int read = open.read(bArr);
                    if (read > 0) {
                        byteArrayOutputStream.write(bArr, 0, read);
                    } else {
                        return new String(byteArrayOutputStream.toByteArray(), StandardCharsets.UTF_8);
                    }
                }
            } finally {
                open.close();
            }
        } catch (Throwable th) {
            return null;
        }
    }

    private static String readText(File file) {
        try {
            FileInputStream fileInputStream = new FileInputStream(file);
            try {
                ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
                byte[] bArr = new byte[4096];
                while (true) {
                    int read = fileInputStream.read(bArr);
                    if (read > 0) {
                        byteArrayOutputStream.write(bArr, 0, read);
                    } else {
                        return new String(byteArrayOutputStream.toByteArray(), StandardCharsets.UTF_8);
                    }
                }
            } finally {
                fileInputStream.close();
            }
        } catch (Throwable th) {
            return null;
        }
    }
}
