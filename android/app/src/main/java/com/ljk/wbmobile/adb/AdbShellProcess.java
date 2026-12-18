package com.ljk.wbmobile.adb;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/* loaded from: classes.dex */
final class AdbShellProcess extends Process {
    private final int code;
    private final ByteArrayInputStream input;

    AdbShellProcess(byte[] bArr, int i) {
        this.input = new ByteArrayInputStream(bArr == null ? new byte[0] : bArr);
        this.code = i;
    }

    @Override // java.lang.Process
    public OutputStream getOutputStream() {
        return new ByteArrayOutputStream();
    }

    @Override // java.lang.Process
    public InputStream getInputStream() {
        return this.input;
    }

    @Override // java.lang.Process
    public InputStream getErrorStream() {
        return new ByteArrayInputStream(new byte[0]);
    }

    @Override // java.lang.Process
    public int waitFor() {
        return this.code;
    }

    @Override // java.lang.Process
    public int exitValue() {
        return this.code;
    }

    @Override // java.lang.Process
    public void destroy() {
    }
}
