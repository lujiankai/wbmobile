package com.ljk.wbmobile;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 网关调试日志：写到应用私有目录的 gateway-events.log。
 *
 * 为什么不用 android.util.Log：这台机器是 Android 16，adb logcat 看不到本应用的日志，
 * 排查网关问题只能靠这个文件（用 run-as 就能读）。
 */
public final class GwLog {
    private static final Object LOCK = new Object();
    private static File file;

    static void init(File dir) {
        // 旧版日志可能含 Authorization、请求体或引擎登录链接，不沿用它们。
        for (String old : new String[]{"gw.log", "diag.log", "diag.old.log", "engine.log"}) {
            File legacy = new File(dir, old);
            if (legacy.isFile()) legacy.delete();
        }
        file = new File(dir, "gateway-events.log");
    }

    public static void i(String msg) {
        synchronized (LOCK) {
            if (file == null) return;
            try (FileOutputStream fos = new FileOutputStream(file, file.length() < 65536)) {
                String line = msg.substring(0, Math.min(msg.length(), 256)).replace('\n', ' ').replace('\r', ' ');
                fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignored) {
            }
        }
    }
}
