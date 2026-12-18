package com.ljk.wbmobile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class Attachments {
    static final int FILE_LIMIT = 25 * 1024 * 1024;
    static final int TOTAL_LIMIT = 100 * 1024 * 1024;
    static final long MAX_AGE = TimeUnit.DAYS.toMillis(7);

    // 串行计算配额及落盘，失败时只清理本次临时文件。
    static synchronized File store(File dir, String name, GatewayRequest request, InputStream in)
            throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create attachment directory");
        File[] files = dir.listFiles();
        if (files == null) throw new IOException("Cannot list attachments");
        long cutoff = System.currentTimeMillis() - MAX_AGE, remaining = TOTAL_LIMIT;
        int count = 0;
        for (File f : files) {
            if (!f.isFile()) continue;
            if (f.lastModified() < cutoff && f.delete()) continue;
            remaining -= f.length();
            count++;
        }
        if (remaining <= 0 || count >= 512) throw new GatewayRequest.Invalid(413);
        File temp = File.createTempFile("upload-", ".part", dir);
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                int bytes = request.copyBody(in, out, (int) Math.min(remaining, FILE_LIMIT));
                if (bytes == 0) throw new GatewayRequest.Invalid(400);
            }
            File result = new File(dir, UUID.randomUUID() + "-" + name);
            if (!temp.renameTo(result)) throw new IOException("Cannot store attachment");
            return result;
        } finally {
            if (temp.exists()) temp.delete();
        }
    }
}
