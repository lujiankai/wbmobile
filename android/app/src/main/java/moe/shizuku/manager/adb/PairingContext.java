package moe.shizuku.manager.adb;

/* loaded from: classes.dex */
public final class PairingContext {
    private final long nativePtr;

    private static native long nativeConstructor(boolean z, byte[] bArr);

    private native byte[] nativeDecrypt(long j, byte[] bArr);

    private native void nativeDestroy(long j);

    private native byte[] nativeEncrypt(long j, byte[] bArr);

    private native boolean nativeInitCipher(long j, byte[] bArr);

    private native byte[] nativeMsg(long j);

    static {
        System.loadLibrary("adb");
    }

    private PairingContext(long j) {
        this.nativePtr = j;
    }

    public static PairingContext create(byte[] bArr) {
        long nativeConstructor = nativeConstructor(true, bArr);
        if (nativeConstructor != 0) {
            return new PairingContext(nativeConstructor);
        }
        return null;
    }

    public byte[] getMsg() {
        return nativeMsg(this.nativePtr);
    }

    public boolean initCipher(byte[] bArr) {
        return nativeInitCipher(this.nativePtr, bArr);
    }

    public byte[] encrypt(byte[] bArr) {
        return nativeEncrypt(this.nativePtr, bArr);
    }

    public byte[] decrypt(byte[] bArr) {
        return nativeDecrypt(this.nativePtr, bArr);
    }

    public void destroy() {
        nativeDestroy(this.nativePtr);
    }
}
