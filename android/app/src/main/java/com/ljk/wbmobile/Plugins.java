package com.ljk.wbmobile;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONObject;

/* loaded from: classes.dex */
final class Plugins {
    private Plugins() {
    }

    static File settingsFile(Context context) {
        return new File(new File(context.getFilesDir(), "home/.codebuddy"), "settings.json");
    }

    static JSONObject read(Context context) {
        File file = settingsFile(context);
        if (!file.isFile()) {
            return new JSONObject();
        }
        try {
            FileInputStream fileInputStream = new FileInputStream(file);
            try {
                ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
                byte[] bArr = new byte[8192];
                while (true) {
                    int read = fileInputStream.read(bArr);
                    if (read <= 0) {
                        break;
                    }
                    byteArrayOutputStream.write(bArr, 0, read);
                }
                String trim = new String(byteArrayOutputStream.toByteArray(), StandardCharsets.UTF_8).trim();
                if (!trim.isEmpty()) {
                    JSONObject jSONObject = new JSONObject(trim);
                    fileInputStream.close();
                    return jSONObject;
                }
                JSONObject jSONObject2 = new JSONObject();
                fileInputStream.close();
                return jSONObject2;
            } finally {
            }
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    static boolean write(Context context, JSONObject jSONObject) {
        File file = settingsFile(context);
        File parentFile = file.getParentFile();
        if (parentFile != null && !parentFile.isDirectory() && !parentFile.mkdirs()) {
            return false;
        }
        if (writeRaw(file, jSONObject)) {
            return true;
        }
        return takeOwnership(context, file) && writeRaw(file, jSONObject);
    }

    private static boolean writeRaw(File file, JSONObject jSONObject) {
        try {
            FileOutputStream fileOutputStream = new FileOutputStream(file);
            try {
                fileOutputStream.write(jSONObject.toString(2).getBytes(StandardCharsets.UTF_8));
                fileOutputStream.flush();
                fileOutputStream.close();
                return true;
            } finally {
            }
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean takeOwnership(Context context, File file) {
        if (!file.isFile()) {
            return false;
        }
        try {
            int myUid = android.os.Process.myUid();
            Priv.exec(context, "chown " + myUid + ":" + myUid + " '" + file.getAbsolutePath().replace("'", "'\\''") + "'", null).waitFor();
        } catch (Exception e) {
        }
        return file.canWrite();
    }

    static List<String> enabledIds(Context context) {
        ArrayList arrayList = new ArrayList();
        JSONObject optJSONObject = read(context).optJSONObject("enabledPlugins");
        if (optJSONObject == null) {
            return arrayList;
        }
        Iterator<String> keys = optJSONObject.keys();
        while (keys.hasNext()) {
            String next = keys.next();
            if (optJSONObject.optBoolean(next, false)) {
                arrayList.add(next);
            }
        }
        return arrayList;
    }

    static boolean setEnabled(Context context, String str, boolean z) {
        if (str == null || str.indexOf(64) <= 0) {
            return false;
        }
        JSONObject read = read(context);
        try {
            JSONObject optJSONObject = read.optJSONObject("enabledPlugins");
            if (optJSONObject == null) {
                optJSONObject = new JSONObject();
                read.put("enabledPlugins", optJSONObject);
            }
            if (z) {
                optJSONObject.put(str, true);
            } else {
                optJSONObject.remove(str);
            }
            return write(context, read);
        } catch (Exception e) {
            return false;
        }
    }

    private static JSONObject installedMap(Context context) {
        File file = new File(new File(context.getFilesDir(), "home/.codebuddy/plugins"), "installed_plugins.json");
        if (!file.isFile()) {
            return new JSONObject();
        }
        try {
            FileInputStream fileInputStream = new FileInputStream(file);
            try {
                ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
                byte[] bArr = new byte[8192];
                while (true) {
                    int read = fileInputStream.read(bArr);
                    if (read <= 0) {
                        break;
                    }
                    byteArrayOutputStream.write(bArr, 0, read);
                }
                JSONObject optJSONObject = new JSONObject(new String(byteArrayOutputStream.toByteArray(), StandardCharsets.UTF_8)).optJSONObject("plugins");
                if (optJSONObject == null) {
                    optJSONObject = new JSONObject();
                }
                fileInputStream.close();
                return optJSONObject;
            } finally {
            }
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    static String stateJson(Context context) {
        List<String> enabledIds = enabledIds(context);
        JSONObject installedMap = installedMap(context);
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"enabled\":[");
        for (int i = 0; i < enabledIds.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('\"').append(esc(enabledIds.get(i))).append('\"');
        }
        sb.append("],\"installed\":[");
        Iterator<String> keys = installedMap.keys();
        boolean z = true;
        while (keys.hasNext()) {
            String next = keys.next();
            if (!z) {
                sb.append(',');
            }
            sb.append('\"').append(esc(next)).append('\"');
            z = false;
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String esc(String str) {
        StringBuilder sb = new StringBuilder(str.length() + 8);
        for (int i = 0; i < str.length(); i++) {
            char charAt = str.charAt(i);
            switch (charAt) {
                case '\t':
                    sb.append("\\t");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                default:
                    if (charAt < ' ') {
                        sb.append(String.format("\\u%04x", Integer.valueOf(charAt)));
                        break;
                    } else {
                        sb.append(charAt);
                        break;
                    }
            }
        }
        return sb.toString();
    }
}
