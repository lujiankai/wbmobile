package com.ljk.wbmobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** 加密字段与原偏好在同一个事务中迁移。密钥不可用时禁止回退到明文。 */
final class Secrets {
    private static final String ALIAS = "wb.local.v1";
    private static final String PREFIX = "sealed.v1.";
    private static SecretKey key;
    private final SharedPreferences prefs;
    private final String scope;

    Secrets(Context context, String scope) {
        this.scope = scope;
        prefs = context.getSharedPreferences(scope, Context.MODE_PRIVATE);
    }

    private static synchronized SecretKey key() throws Exception {
        if (key == null) {
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            key = (SecretKey) store.getKey(ALIAS, null);
            if (key == null) {
                KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                gen.init(new KeyGenParameterSpec.Builder(ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
                key = gen.generateKey();
            }
        }
        return key;
    }

    private byte[] aad(String name) {
        return (scope + "/" + name).getBytes(StandardCharsets.UTF_8);
    }

    SharedPreferences.Editor put(SharedPreferences.Editor edit, String name, String value) {
        edit.remove(name);
        if (value == null || value.isEmpty()) return edit.remove(PREFIX + name);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key());
            c.updateAAD(aad(name));
            byte[] iv = c.getIV();
            if (iv.length != 12) throw new IllegalStateException("Invalid IV size");
            byte[] encrypted = c.doFinal(value.getBytes(StandardCharsets.UTF_8));
            byte[] data = Arrays.copyOf(iv, iv.length + encrypted.length);
            System.arraycopy(encrypted, 0, data, iv.length, encrypted.length);
            return edit.putString(PREFIX + name, Base64.encodeToString(data, Base64.NO_WRAP));
        } catch (Exception e) {
            throw new IllegalStateException("无法加密本地凭证", e);
        }
    }

    void save(String name, String value) {
        if (!put(prefs.edit(), name, value).commit()) throw new IllegalStateException("凭证保存失败");
    }

    String read(String name) {
        String encoded = prefs.getString(PREFIX + name, null);
        if (encoded == null) return "";
        try {
            byte[] data = Base64.decode(encoded, Base64.NO_WRAP);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, data, 0, 12));
            c.updateAAD(aad(name));
            return new String(c.doFinal(data, 12, data.length - 12), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("无法解密本地凭证", e);
        }
    }

    private void migrate(String... names) {
        SharedPreferences.Editor edit = prefs.edit();
        for (String name : names) {
            if (!prefs.contains(name)) continue;
            if (prefs.contains(PREFIX + name)) edit.remove(name);
            else put(edit, name, prefs.getString(name, ""));
        }
        if (!edit.commit()) throw new IllegalStateException("凭证迁移失败");
    }

    static synchronized void migrateLegacy(Context app) {
        new Secrets(app, "wb").migrate("password");
        new Secrets(app, "engine").migrate("password");
        new Secrets(app, "priv").migrate("openai_token");
        new Secrets(app, "vscreen").migrate("vscreen_token");
        new Secrets(app, "connectors").migrate("feishu_app_id", "feishu_app_secret",
                "feishu_user_token", "feishu_refresh_token");
        app.getSharedPreferences("priv", 0).edit().remove("exec_token").commit();
        app.getSharedPreferences("connectors", 0).edit().remove("feishu_oauth_state").commit();
    }
}
