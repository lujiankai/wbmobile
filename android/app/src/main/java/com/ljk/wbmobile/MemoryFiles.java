package com.ljk.wbmobile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** 临时文件和目标位于同一目录，写入或同步失败时保留原文件。 */
final class MemoryFiles {
    private MemoryFiles() {}

    static void write(File target, byte[] content, boolean replace) throws IOException {
        File tmp = File.createTempFile(".wb-memory-", ".tmp", target.getParentFile());
        try {
            try (FileOutputStream stream = new FileOutputStream(tmp)) {
                stream.write(content);
                stream.getFD().sync();
            }
            if (replace) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(tmp.toPath(), target.toPath());
            }
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }
}
