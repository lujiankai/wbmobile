package com.ljk.wbmobile.adb;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSocket;

/* loaded from: classes.dex */
final class AdbClient implements Closeable {
    private static final int ADB_AUTH_RSAPUBLICKEY = 3;
    private static final int ADB_AUTH_SIGNATURE = 2;
    private static final int ADB_AUTH_TOKEN = 1;
    private static final int ADB_HEADER_LENGTH = 24;
    private static final int A_AUTH = 1213486401;
    private static final int A_CLSE = 1163086915;
    private static final int A_CNXN = 1314410051;
    private static final int A_MAXDATA = 1048576;
    private static final int A_OKAY = 1497451343;
    private static final int A_OPEN = 1313165391;
    private static final int A_STLS = 1397511251;
    private static final int A_VERSION = 16777216;
    private static final int A_WRTE = 1163154007;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 10000;
    private final AdbKey adbKey;
    private volatile boolean connected;
    private final String host;
    private DataInputStream inputStream;
    private DataOutputStream outputStream;
    private final int port;
    private Socket socket;
    private SSLSocket tlsSocket;
    private final AtomicInteger nextLocalId = new AtomicInteger(ADB_AUTH_TOKEN);
    private final java.util.concurrent.locks.ReentrantLock shellLock = new java.util.concurrent.locks.ReentrantLock();

    AdbClient(String str, int i, AdbKey adbKey) {
        this.host = str;
        this.port = i;
        this.adbKey = adbKey;
    }

    boolean isConnected() {
        if (!this.connected) return false;
        Socket s = this.tlsSocket != null ? this.tlsSocket : this.socket;
        return s != null && !s.isClosed() && s.isConnected();
    }

    /**
     * 轻量存活探测：发一条极短的 adb shell 命令，短超时。
     * 如果别的 shell 正在占用锁则直接返回当前连接状态，避免阻塞调用方。
     * 探测失败会关闭套接字并返回 false（调用方据此清空 client / 重置特权缓存）。
     */
    boolean probe(int timeoutMs) {
        if (!isConnected()) return false;
        if (!shellLock.tryLock()) return true;
        try {
            if (!isConnected()) return false;
            Socket s = this.tlsSocket != null ? this.tlsSocket : this.socket;
            if (s == null) return false;
            int oldTimeout;
            try {
                oldTimeout = s.getSoTimeout();
            } catch (Exception e) {
                close();
                return false;
            }
            try {
                s.setSoTimeout(timeoutMs);
                String out = new String(requestService("shell:echo __wb_ping__"), StandardCharsets.UTF_8);
                return out.contains("__wb_ping__");
            } catch (Exception e) {
                close();
                return false;
            } finally {
                try {
                    Socket cur = this.tlsSocket != null ? this.tlsSocket : this.socket;
                    if (cur != null && !cur.isClosed() && isConnected()) cur.setSoTimeout(oldTimeout);
                } catch (Throwable ignored) {}
            }
        } finally {
            shellLock.unlock();
        }
    }

    void connect() throws Exception {
        if (this.connected) {
            return;
        }
        Socket socket = new Socket();
        socket.setTcpNoDelay(true);
        socket.connect(new InetSocketAddress(this.host, this.port), CONNECT_TIMEOUT_MS);
        socket.setSoTimeout(READ_TIMEOUT_MS);
        this.socket = socket;
        this.inputStream = new DataInputStream(socket.getInputStream());
        this.outputStream = new DataOutputStream(socket.getOutputStream());
        writeMessage(A_CNXN, A_VERSION, A_MAXDATA, adbPayload("host::"));
        AdbMessage readMessage = readMessage();
        if (readMessage.command == A_STLS) {
            writeMessage(A_STLS, A_VERSION, 0, null);
            SSLSocket sSLSocket = (SSLSocket) this.adbKey.sslContext().getSocketFactory().createSocket(socket, this.host, this.port, true);
            this.tlsSocket = sSLSocket;
            sSLSocket.setSoTimeout(READ_TIMEOUT_MS);
            sSLSocket.startHandshake();
            this.inputStream = new DataInputStream(sSLSocket.getInputStream());
            this.outputStream = new DataOutputStream(sSLSocket.getOutputStream());
            readMessage = readMessage();
        }
        if (readMessage.command == A_AUTH) {
            readMessage = authenticate(readMessage);
        }
        if (readMessage.command != A_CNXN) {
            if (readMessage.command == A_AUTH) {
                throw new IOException("Wireless debugging rejected the paired ADB key");
            }
            throw new IOException("ADB connection failed: command=" + readMessage.command);
        }
        this.connected = true;
    }

    String shell(String str) throws Exception {
        String str2;
        shellLock.lock();
        try {
            try {
                str2 = new String(requestService("shell:" + str), StandardCharsets.UTF_8);
            } catch (Exception e) {
                close();
                throw e;
            }
        } finally {
            shellLock.unlock();
        }
        return str2;
    }

    private byte[] requestService(String str) throws Exception {
        connect();
        int andIncrement = this.nextLocalId.getAndIncrement();
        ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
        writeMessage(A_OPEN, andIncrement, 0, adbPayload(str));
        boolean z = false;
        while (true) {
            AdbMessage readMessage = readMessage();
            if (readMessage.arg1 == andIncrement) {
                switch (readMessage.command) {
                    case A_CLSE /* 1163086915 */:
                        if (!z) {
                            throw new IOException("ADB service refused: " + str);
                        }
                        writeMessage(A_CLSE, andIncrement, readMessage.arg0, null);
                        return byteArrayOutputStream.toByteArray();
                    case A_WRTE /* 1163154007 */:
                        byteArrayOutputStream.write(readMessage.payload, 0, readMessage.payload.length);
                        writeMessage(A_OKAY, andIncrement, readMessage.arg0, null);
                        break;
                    case A_OKAY /* 1497451343 */:
                        z = true;
                        break;
                    default:
                        throw new IOException("Unexpected ADB shell packet: " + readMessage.command);
                }
            }
        }
    }

    private AdbMessage authenticate(AdbMessage adbMessage) throws Exception {
        if (adbMessage.arg0 != ADB_AUTH_TOKEN) {
            throw new IOException("Unsupported ADB auth type: " + adbMessage.arg0);
        }
        writeMessage(A_AUTH, ADB_AUTH_SIGNATURE, 0, this.adbKey.signToken(adbMessage.payload));
        AdbMessage readMessage = readMessage();
        if (readMessage.command == A_AUTH) {
            writeMessage(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, this.adbKey.publicKeyBytes);
            readMessage = readMessage();
        }
        if (readMessage.command == A_AUTH) {
            throw new IOException("ADB rejected the key or is awaiting user authorization");
        }
        return readMessage;
    }

    private void writeMessage(int i, int i2, int i3, byte[] bArr) throws IOException {
        if (bArr == null) {
            bArr = new byte[0];
        }
        this.outputStream.write(ByteBuffer.allocate(ADB_HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN).putInt(i).putInt(i2).putInt(i3).putInt(bArr.length).putInt(checksum(bArr)).putInt(~i).array());
        if (bArr.length > 0) {
            this.outputStream.write(bArr);
        }
        this.outputStream.flush();
    }

    private AdbMessage readMessage() throws IOException {
        byte[] bArr = new byte[ADB_HEADER_LENGTH];
        this.inputStream.readFully(bArr);
        ByteBuffer order = ByteBuffer.wrap(bArr).order(ByteOrder.LITTLE_ENDIAN);
        int i = order.getInt();
        int i2 = order.getInt();
        int i3 = order.getInt();
        int i4 = order.getInt();
        int i5 = order.getInt();
        if (order.getInt() != (~i)) {
            throw new IOException("Invalid ADB packet magic");
        }
        if (i4 < 0 || i4 > A_MAXDATA) {
            throw new IOException("Invalid ADB payload length: " + i4);
        }
        byte[] bArr2 = new byte[i4];
        if (i4 > 0) {
            this.inputStream.readFully(bArr2);
        }
        if (checksum(bArr2) != i5) {
            throw new IOException("Invalid ADB payload checksum");
        }
        return new AdbMessage(i, i2, i3, bArr2);
    }

    @Override // java.io.Closeable, java.lang.AutoCloseable
    public void close() {
        this.connected = false;
        closeQuietly(this.inputStream);
        closeQuietly(this.outputStream);
        closeQuietly(this.tlsSocket);
        closeQuietly(this.socket);
        this.tlsSocket = null;
        this.socket = null;
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Throwable th) {
            }
        }
    }

    private static byte[] adbPayload(String str) {
        byte[] bytes = str.getBytes(StandardCharsets.UTF_8);
        byte[] bArr = new byte[bytes.length + ADB_AUTH_TOKEN];
        System.arraycopy(bytes, 0, bArr, 0, bytes.length);
        return bArr;
    }

    private static int checksum(byte[] bArr) {
        int length = bArr.length;
        int i = 0;
        for (int i2 = 0; i2 < length; i2 += ADB_AUTH_TOKEN) {
            i += bArr[i2] & 255;
        }
        return i;
    }

    private static final class AdbMessage {
        final int arg0;
        final int arg1;
        final int command;
        final byte[] payload;

        AdbMessage(int i, int i2, int i3, byte[] bArr) {
            this.command = i;
            this.arg0 = i2;
            this.arg1 = i3;
            this.payload = bArr;
        }
    }
}
