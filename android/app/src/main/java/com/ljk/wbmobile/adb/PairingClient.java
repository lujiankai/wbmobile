package com.ljk.wbmobile.adb;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLSocket;
import moe.shizuku.manager.adb.PairingContext;

/* loaded from: classes.dex */
final class PairingClient {
    private static final byte ADB_RSA_PUB_KEY = 0;
    private static final byte HEADER_VERSION = 1;
    private static final String KEYING_MATERIAL_LABEL = "adb-label\u0000";
    private static final int KEYING_MATERIAL_LENGTH = 64;
    private static final int PEER_DATA_SIZE = 8191;
    private static final byte PEER_INFO = 1;
    private static final int PEER_INFO_SIZE = 8192;
    private static final byte SPAKE2_MSG = 0;
    private final AdbKey adbKey;
    private final String host;
    private DataInputStream inputStream;
    private DataOutputStream outputStream;
    private final String pairCode;
    private PairingContext pairingContext;
    private final int port;
    private Socket socket;

    PairingClient(String str, int i, String str2, AdbKey adbKey) {
        this.host = str;
        this.port = i;
        this.pairCode = str2;
        this.adbKey = adbKey;
    }

    /**
     * 手工还原自 smali：jadx 没能重建 try/finally，原逻辑是
     * 建 TLS -> 交换 SPAKE2+ 消息 -> 交换 peer info，无论成败都释放资源。
     */
    boolean pair() throws Exception {
        try {
            setupTlsConnection();
            return doExchangeMsgs() && doExchangePeerInfo();
        } finally {
            if (this.pairingContext != null) {
                this.pairingContext.destroy();
            }
            closeQuietly(this.inputStream);
            closeQuietly(this.outputStream);
            closeQuietly(this.socket);
        }
    }

    private void setupTlsConnection() throws Exception {
        Socket socket = new Socket(this.host, this.port);
        socket.setTcpNoDelay(true);
        this.socket = socket;
        SSLSocket sSLSocket = (SSLSocket) this.adbKey.sslContext().getSocketFactory().createSocket(socket, this.host, this.port, true);
        sSLSocket.startHandshake();
        this.inputStream = new DataInputStream(sSLSocket.getInputStream());
        this.outputStream = new DataOutputStream(sSLSocket.getOutputStream());
        byte[] bytes = this.pairCode.getBytes(StandardCharsets.UTF_8);
        byte[] exportKeyingMaterial = exportKeyingMaterial(sSLSocket);
        byte[] bArr = new byte[bytes.length + exportKeyingMaterial.length];
        System.arraycopy(bytes, 0, bArr, 0, bytes.length);
        System.arraycopy(exportKeyingMaterial, 0, bArr, bytes.length, exportKeyingMaterial.length);
        this.pairingContext = PairingContext.create(bArr);
        if (this.pairingContext == null) {
            throw new IllegalStateException("Failed to create SPAKE2+ PairingContext");
        }
    }

    private boolean doExchangeMsgs() throws Exception {
        writePacket(ADB_RSA_PUB_KEY, this.pairingContext.getMsg());
        Packet readPacket = readPacket();
        if (readPacket == null || readPacket.type != 0) {
            return false;
        }
        return this.pairingContext.initCipher(readPacket.payload);
    }

    private boolean doExchangePeerInfo() throws Exception {
        byte[] decrypt;
        ByteBuffer order = ByteBuffer.allocate(PEER_INFO_SIZE).order(ByteOrder.BIG_ENDIAN);
        order.put(ADB_RSA_PUB_KEY);
        byte[] bArr = new byte[PEER_DATA_SIZE];
        System.arraycopy(this.adbKey.publicKeyBytes, 0, bArr, 0, Math.min(this.adbKey.publicKeyBytes.length, PEER_DATA_SIZE));
        order.put(bArr);
        byte[] encrypt = this.pairingContext.encrypt(order.array());
        if (encrypt == null) {
            return false;
        }
        writePacket((byte) 1, encrypt);
        Packet readPacket = readPacket();
        if (readPacket == null || readPacket.type != 1 || (decrypt = this.pairingContext.decrypt(readPacket.payload)) == null || decrypt.length != PEER_INFO_SIZE) {
            return false;
        }
        return true;
    }

    private void writePacket(byte b, byte[] bArr) throws Exception {
        this.outputStream.write(ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN).put((byte) 1).put(b).putInt(bArr.length).array());
        this.outputStream.write(bArr);
        this.outputStream.flush();
    }

    private Packet readPacket() throws Exception {
        byte[] bArr = new byte[6];
        this.inputStream.readFully(bArr);
        ByteBuffer order = ByteBuffer.wrap(bArr).order(ByteOrder.BIG_ENDIAN);
        byte b = order.get();
        byte b2 = order.get();
        int i = order.getInt();
        if (b != 1 || i <= 0 || i > 16384) {
            return null;
        }
        byte[] bArr2 = new byte[i];
        this.inputStream.readFully(bArr2);
        return new Packet(b2, bArr2);
    }

    private static byte[] exportKeyingMaterial(SSLSocket sSLSocket) throws Exception {
        Method method;
        Method[] declaredMethods = Class.forName("android.net.ssl.SSLSockets").getDeclaredMethods();
        int length = declaredMethods.length;
        int i = 0;
        while (true) {
            if (i >= length) {
                method = null;
                break;
            }
            method = declaredMethods[i];
            if (method.getName().equals("exportKeyingMaterial")) {
                break;
            }
            i++;
        }
        if (method == null) {
            throw new NoSuchMethodException("SSLSockets.exportKeyingMaterial");
        }
        method.setAccessible(true);
        Object invoke = method.invoke(null, sSLSocket, KEYING_MATERIAL_LABEL, null, Integer.valueOf(KEYING_MATERIAL_LENGTH));
        if (invoke == null) {
            throw new IOException("exportKeyingMaterial returned null");
        }
        return (byte[]) invoke;
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Throwable th) {
            }
        }
    }

    private static final class Packet {
        final byte[] payload;
        final byte type;

        Packet(byte b, byte[] bArr) {
            this.type = b;
            this.payload = bArr;
        }
    }
}
