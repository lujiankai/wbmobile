package com.ljk.wbmobile.adb;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/* loaded from: classes.dex */
final class AdbKey {
    private static final int KEY_LENGTH_BITS = 2048;
    private static final int KEY_LENGTH_BYTES = 256;
    private static final int KEY_LENGTH_WORDS = 64;
    private static final int PUBLIC_KEY_STRUCT_SIZE = 524;
    private final RSAPrivateCrtKey privateKey;
    private final RSAPublicKey publicKey;
    final byte[] publicKeyBytes;
    private volatile SSLContext sslContext;

    private AdbKey(RSAPrivateCrtKey rSAPrivateCrtKey, RSAPublicKey rSAPublicKey, byte[] bArr) {
        this.privateKey = rSAPrivateCrtKey;
        this.publicKey = rSAPublicKey;
        this.publicKeyBytes = bArr;
    }

    SSLContext sslContext() throws Exception {
        SSLContext sSLContext = this.sslContext;
        if (sSLContext == null) {
            synchronized (this) {
                sSLContext = this.sslContext;
                if (sSLContext == null) {
                    sSLContext = createSslContext();
                    this.sslContext = sSLContext;
                }
            }
        }
        return sSLContext;
    }

    byte[] signToken(byte[] bArr) throws Exception {
        byte[] concat = concat(new byte[]{48, 33, 48, 9, 6, 5, 43, 14, 3, 2, 26, 5, 0, 4, 20}, bArr);
        byte[] bArr2 = new byte[KEY_LENGTH_BYTES];
        bArr2[0] = 0;
        bArr2[1] = 1;
        int length = (256 - concat.length) - 1;
        Arrays.fill(bArr2, 2, length, (byte) -1);
        bArr2[length] = 0;
        System.arraycopy(concat, 0, bArr2, KEY_LENGTH_BYTES - concat.length, concat.length);
        Cipher cipher = Cipher.getInstance("RSA/ECB/NoPadding");
        cipher.init(1, this.privateKey);
        return cipher.doFinal(bArr2);
    }

    private SSLContext createSslContext() throws Exception {
        final X509Certificate createSelfSignedCertificate = createSelfSignedCertificate(this.privateKey, this.publicKey);
        X509ExtendedKeyManager x509ExtendedKeyManager = new X509ExtendedKeyManager() { // from class: com.ljk.wbmobile.adb.AdbKey.1
            private final String alias = "adb";

            @Override // javax.net.ssl.X509KeyManager
            public String chooseClientAlias(String[] strArr, Principal[] principalArr, Socket socket) {
                if (hasRsa(strArr)) {
                    return "adb";
                }
                return null;
            }

            @Override // javax.net.ssl.X509ExtendedKeyManager
            public String chooseEngineClientAlias(String[] strArr, Principal[] principalArr, SSLEngine sSLEngine) {
                if (hasRsa(strArr)) {
                    return "adb";
                }
                return null;
            }

            @Override // javax.net.ssl.X509KeyManager
            public String chooseServerAlias(String str, Principal[] principalArr, Socket socket) {
                return null;
            }

            @Override // javax.net.ssl.X509ExtendedKeyManager
            public String chooseEngineServerAlias(String str, Principal[] principalArr, SSLEngine sSLEngine) {
                return null;
            }

            @Override // javax.net.ssl.X509KeyManager
            public String[] getClientAliases(String str, Principal[] principalArr) {
                return null;
            }

            @Override // javax.net.ssl.X509KeyManager
            public String[] getServerAliases(String str, Principal[] principalArr) {
                return null;
            }

            @Override // javax.net.ssl.X509KeyManager
            public X509Certificate[] getCertificateChain(String str) {
                if ("adb".equals(str)) {
                    return new X509Certificate[]{createSelfSignedCertificate};
                }
                return null;
            }

            @Override // javax.net.ssl.X509KeyManager
            public PrivateKey getPrivateKey(String str) {
                if ("adb".equals(str)) {
                    return AdbKey.this.privateKey;
                }
                return null;
            }

            private boolean hasRsa(String[] strArr) {
                if (strArr == null) {
                    return false;
                }
                for (String str : strArr) {
                    if ("RSA".equals(str)) {
                        return true;
                    }
                }
                return false;
            }
        };
        X509TrustManager x509TrustManager = new X509TrustManager() { // from class: com.ljk.wbmobile.adb.AdbKey.2
            @Override // javax.net.ssl.X509TrustManager
            public void checkClientTrusted(X509Certificate[] x509CertificateArr, String str) {
            }

            @Override // javax.net.ssl.X509TrustManager
            public void checkServerTrusted(X509Certificate[] x509CertificateArr, String str) {
            }

            @Override // javax.net.ssl.X509TrustManager
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        SSLContext sSLContext = SSLContext.getInstance("TLS");
        sSLContext.init(new KeyManager[]{x509ExtendedKeyManager}, new TrustManager[]{x509TrustManager}, null);
        return sSLContext;
    }

    static AdbKey loadOrCreate(File file) throws Exception {
        File file2 = new File(file, "adbkey");
        File file3 = new File(file, "adbkey.pub");
        if (!file2.exists()) {
            generate(file2, file3);
        }
        RSAPrivateCrtKey readPrivateKey = readPrivateKey(file2);
        RSAPublicKey derivePublicKey = derivePublicKey(readPrivateKey);
        byte[] adbPublicKeyFileBytes = adbPublicKeyFileBytes(derivePublicKey);
        if (!file3.exists() || !Arrays.equals(readFile(file3), adbPublicKeyFileBytes)) {
            writeFile(file3, adbPublicKeyFileBytes);
        }
        return new AdbKey(readPrivateKey, derivePublicKey, Arrays.copyOf(adbPublicKeyFileBytes, adbPublicKeyFileBytes.length + 1));
    }

    private static void generate(File file, File file2) throws Exception {
        KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance("RSA");
        keyPairGenerator.initialize(KEY_LENGTH_BITS);
        KeyPair generateKeyPair = keyPairGenerator.generateKeyPair();
        file.getParentFile().mkdirs();
        writeFile(file, ("-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(KEY_LENGTH_WORDS, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(generateKeyPair.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----").getBytes(StandardCharsets.UTF_8));
        writeFile(file2, adbPublicKeyFileBytes((RSAPublicKey) generateKeyPair.getPublic()));
    }

    private static RSAPrivateCrtKey readPrivateKey(File file) throws Exception {
        return (RSAPrivateCrtKey) KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(new String(readFile(file), StandardCharsets.UTF_8).replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", ""))));
    }

    private static RSAPublicKey derivePublicKey(RSAPrivateCrtKey rSAPrivateCrtKey) throws Exception {
        return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(rSAPrivateCrtKey.getModulus(), rSAPrivateCrtKey.getPublicExponent()));
    }

    private static byte[] adbPublicKeyFileBytes(RSAPublicKey rSAPublicKey) throws Exception {
        return (Base64.getEncoder().encodeToString(convertRsaPublicKeyToAdbFormat(rSAPublicKey)) + " unknown@unknown").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] convertRsaPublicKeyToAdbFormat(RSAPublicKey rSAPublicKey) {
        BigInteger bit = BigInteger.ZERO.setBit(32);
        BigInteger modulus = rSAPublicKey.getModulus();
        BigInteger negate = modulus.remainder(bit).modInverse(bit).negate();
        BigInteger modPow = BigInteger.ZERO.setBit(KEY_LENGTH_BITS).modPow(BigInteger.valueOf(2L), modulus);
        ByteBuffer order = ByteBuffer.allocate(PUBLIC_KEY_STRUCT_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        order.putInt(KEY_LENGTH_WORDS);
        order.putInt(negate.intValue());
        for (int i : toAdbWords(modulus)) {
            order.putInt(i);
        }
        for (int i2 : toAdbWords(modPow)) {
            order.putInt(i2);
        }
        order.putInt(rSAPublicKey.getPublicExponent().intValue());
        return order.array();
    }

    private static int[] toAdbWords(BigInteger bigInteger) {
        int[] iArr = new int[KEY_LENGTH_WORDS];
        BigInteger bit = BigInteger.ZERO.setBit(32);
        for (int i = 0; i < KEY_LENGTH_WORDS; i++) {
            BigInteger[] divideAndRemainder = bigInteger.divideAndRemainder(bit);
            iArr[i] = divideAndRemainder[1].intValue();
            bigInteger = divideAndRemainder[0];
        }
        return iArr;
    }

    private static X509Certificate createSelfSignedCertificate(RSAPrivateCrtKey rSAPrivateCrtKey, RSAPublicKey rSAPublicKey) throws Exception {
        byte[] derSequence = derSequence(derOid("1.2.840.113549.1.1.11"), derNull());
        byte[] derSequence2 = derSequence(derSet(derSequence(derOid("2.5.4.3"), derUtf8String("WorkBuddy AIR"))));
        byte[] derSequence3 = derSequence(derInteger(BigInteger.ONE), derSequence, derSequence2, derSequence(derGeneralizedTime("20200101000000Z"), derGeneralizedTime("20491231235959Z")), derSequence2, rSAPublicKey.getEncoded());
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(rSAPrivateCrtKey);
        signature.update(derSequence3);
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(derSequence(derSequence3, derSequence, derBitString(signature.sign()))));
    }

    private static byte[] derSequence(byte[]... bArr) {
        return derTagged(48, concat(bArr));
    }

    private static byte[] derSet(byte[]... bArr) {
        return derTagged(49, concat(bArr));
    }

    private static byte[] derNull() {
        return new byte[]{5, 0};
    }

    private static byte[] derUtf8String(String str) {
        return derTagged(12, str.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] derGeneralizedTime(String str) {
        return derTagged(24, str.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] derBitString(byte[] bArr) {
        return derTagged(3, concat(new byte[]{0}, bArr));
    }

    private static byte[] derInteger(BigInteger bigInteger) {
        return derTagged(2, bigInteger.toByteArray());
    }

    private static byte[] derOid(String str) {
        int i;
        String[] split = str.split("\\.");
        ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
        byteArrayOutputStream.write((int) ((Long.parseLong(split[0]) * 40) + Long.parseLong(split[1])));
        for (int i2 = 2; i2 < split.length; i2++) {
            long parseLong = Long.parseLong(split[i2]);
            byte[] bArr = new byte[10];
            int i3 = 0;
            while (true) {
                i = i3 + 1;
                bArr[i3] = (byte) (127 & parseLong);
                parseLong >>>= 7;
                if (parseLong <= 0) {
                    break;
                }
                i3 = i;
            }
            for (int i4 = i - 1; i4 >= 0; i4--) {
                int i5 = bArr[i4] & 255;
                if (i4 > 0) {
                    i5 |= 128;
                }
                byteArrayOutputStream.write(i5);
            }
        }
        return derTagged(6, byteArrayOutputStream.toByteArray());
    }

    private static byte[] derTagged(int i, byte[] bArr) {
        return concat(new byte[]{(byte) i}, derLength(bArr.length), bArr);
    }

    private static byte[] derLength(int i) {
        int i2 = 0;
        if (i < 128) {
            return new byte[]{(byte) i};
        }
        byte[] bArr = new byte[4];
        int i3 = 0;
        while (i > 0) {
            bArr[i3] = (byte) (i & 255);
            i >>>= 8;
            i3++;
        }
        byte[] bArr2 = new byte[i3 + 1];
        bArr2[0] = (byte) (i3 | 128);
        while (i2 < i3) {
            int i4 = i2 + 1;
            bArr2[i4] = bArr[(i3 - 1) - i2];
            i2 = i4;
        }
        return bArr2;
    }

    private static byte[] concat(byte[]... bArr) {
        ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
        for (byte[] bArr2 : bArr) {
            byteArrayOutputStream.write(bArr2, 0, bArr2.length);
        }
        return byteArrayOutputStream.toByteArray();
    }

    private static byte[] readFile(File file) throws Exception {
        int length = (int) file.length();
        byte[] bArr = new byte[length];
        FileInputStream fileInputStream = new FileInputStream(file);
        int i = 0;
        while (i < length) {
            int read = fileInputStream.read(bArr, i, length - i);
            if (read < 0) {
                break;
            }
            i += read;
        }
        fileInputStream.close();
        return bArr;
    }

    private static void writeFile(File file, byte[] bArr) throws Exception {
        file.getParentFile().mkdirs();
        FileOutputStream fileOutputStream = new FileOutputStream(file);
        fileOutputStream.write(bArr);
        fileOutputStream.close();
    }
}
