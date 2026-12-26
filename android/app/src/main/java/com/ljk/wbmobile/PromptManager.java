package com.ljk.wbmobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * 手机版系统提示词管理器。
 *
 * 文件位置：<Engine HOME>/.codebuddy/wb-system-prompt.md
 * 引擎通过 --system-prompt-file 指向它；引擎脚本在每次模型调用时重新
 * readFileSync 该文件（Agent.getSystemPrompt -> getCliSystemPromptOverride），
 * 因此权限/连接状态或预设变化后，原子改写文件即可在下一轮生效，无需重启引擎。
 */
public final class PromptManager {
    private PromptManager() {}

    static final String PREF = "wb_ui";
    static final String K_CONFIG = "sysprompt.config";
    static final String FILE_NAME = "wb-system-prompt.md";
    static final int MAX_PRESETS = 20;
    static final int MAX_NAME = 60;
    static final int MAX_CONTENT = 20000;

    private static final Object LOCK = new Object();
    private static volatile String lastFileContent = "";
    private static volatile File lastFile;
    private static String lastEnvSig = null;
    private static String lastEnvAt = "";

    // ------------------------------------------------------------------ 配置

    private static JSONObject defaults() {
        try {
            return new JSONObject().put("mode", PromptComposer.MODE_DEFAULT)
                    .put("active", "").put("presets", new JSONArray());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    static JSONObject loadConfig(Context context) {
        String raw = pref(context).getString(K_CONFIG, "");
        if (raw == null || raw.isEmpty()) return defaults();
        try {
            return normalize(new JSONObject(raw), false);
        } catch (Throwable e) {
            return defaults();
        }
    }

    private static SharedPreferences pref(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static String newId() {
        return "p_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private static JSONObject normalize(JSONObject in, boolean strict) throws Exception {
        if (in == null) in = new JSONObject();
        String mode = PromptComposer.normalizeMode(in.optString("mode", PromptComposer.MODE_DEFAULT));
        JSONArray src = in.optJSONArray("presets");
        if (src == null) src = new JSONArray();
        if (src.length() > MAX_PRESETS) throw new IllegalArgumentException("presets too many");
        List<JSONObject> list = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < src.length(); i++) {
            JSONObject p = src.optJSONObject(i);
            if (p == null) {
                if (strict) throw new IllegalArgumentException("invalid preset");
                continue;
            }
            String id = p.optString("id", "").trim();
            if (id.isEmpty() || ids.contains(id) || id.length() > 40) {
                if (strict) throw new IllegalArgumentException("invalid preset id");
                id = newId();
            }
            ids.add(id);
            String name = p.optString("name", "").trim();
            if (name.length() > MAX_NAME) {
                if (strict) throw new IllegalArgumentException("preset name too long");
                name = name.substring(0, MAX_NAME);
            }
            if (strict && name.isEmpty()) throw new IllegalArgumentException("preset name required");
            if (name.isEmpty()) name = "Preset " + (i + 1);
            // 保留用户原文（不裁剪、不改写空白/模板符号），仅做长度与空白校验。
            String content = p.optString("content", "");
            if (content.length() > MAX_CONTENT) throw new IllegalArgumentException("preset content too long");
            if (strict && content.trim().isEmpty()) throw new IllegalArgumentException("preset content required");
            list.add(new JSONObject().put("id", id).put("name", name).put("content", content));
        }
        String active = in.optString("active", "").trim();
        JSONObject activePreset = null;
        for (JSONObject p : list) {
            if (p.getString("id").equals(active)) {
                activePreset = p;
                break;
            }
        }
        if (activePreset == null || activePreset.optString("content", "").trim().isEmpty()) {
            if (strict && !PromptComposer.MODE_DEFAULT.equals(mode)) {
                throw new IllegalArgumentException("active preset missing");
            }
            active = "";
            if (!PromptComposer.MODE_DEFAULT.equals(mode)) mode = PromptComposer.MODE_DEFAULT;
        }
        if (PromptComposer.MODE_DEFAULT.equals(mode)) active = "";
        return new JSONObject().put("mode", mode).put("active", active).put("presets", new JSONArray(list));
    }

    static String saveConfigJson(Context context, String json) throws Exception {
        JSONObject in = new JSONObject(json == null ? "{}" : json);
        JSONObject cfg = normalize(in, true);
        pref(context).edit().putString(K_CONFIG, cfg.toString()).commit();
        return stateJson(context);
    }

    static String resetDefault(Context context) throws Exception {
        JSONObject cfg = loadConfig(context);
        JSONObject out = new JSONObject().put("mode", PromptComposer.MODE_DEFAULT)
                .put("active", "").put("presets", cfg.optJSONArray("presets") == null ? new JSONArray() : cfg.optJSONArray("presets"));
        pref(context).edit().putString(K_CONFIG, out.toString()).commit();
        return stateJson(context);
    }

    private static void stampEnv(PromptEnv e) {
        String sig = e.signature();
        if (sig.equals(lastEnvSig) && !lastEnvAt.isEmpty()) {
            e.updatedAt = lastEnvAt;
        } else {
            lastEnvSig = sig;
            lastEnvAt = e.updatedAt;
        }
    }

    private static String activeContent(JSONObject cfg) {
        String active = cfg.optString("active", "");
        JSONArray ps = cfg.optJSONArray("presets");
        if (ps == null) return "";
        for (int i = 0; i < ps.length(); i++) {
            JSONObject p = ps.optJSONObject(i);
            if (p != null && active.equals(p.optString("id", ""))) return p.optString("content", "");
        }
        return "";
    }

    // ------------------------------------------------------------------ 环境快照

    /** 采集当前实际运行环境；LocalServer /_env 与系统提示词共用这一份结果，避免面板和实际通道不一致。 */
    static PromptEnv collectEnv(Context context, boolean memoryEnabled) {
        PromptEnv e = new PromptEnv();
        try {
            e.updatedAt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(new Date());
        } catch (Throwable ignored) {
            e.updatedAt = String.valueOf(System.currentTimeMillis());
        }
        try {
            e.versionName = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
            e.versionName = "?";
        }
        e.androidRelease = Build.VERSION.RELEASE == null ? "?" : Build.VERSION.RELEASE;
        e.sdkInt = Build.VERSION.SDK_INT;
        e.uid = Process.myUid();
        // 每次刷新都让通道重新探测，避免 Shizuku 授权变化后一直用旧缓存。
        Priv.reset();
        int level = Priv.level(context);
        e.level = level;
        e.levelName = Priv.name(level);
        e.mode = Priv.mode(context);
        e.privUid = Priv.uid(context);
        e.cwd = Engine.engineCwd(context);
        e.home = Engine.homeDir(context).getAbsolutePath();
        e.allFiles = Priv.allFiles();
        boolean canWriteSd = false;
        try {
            canWriteSd = new File("/sdcard").canWrite();
        } catch (Throwable ignored) {}
        e.sdcardWritable = e.allFiles || canWriteSd;
        e.rootAvailable = Priv.probeRoot();
        e.shizukuInstalled = Priv.shizukuInstalled(context);
        e.shizukuAlive = e.shizukuInstalled && Priv.shizukuAlive();
        e.shizukuGranted = e.shizukuAlive && Priv.shizukuGranted();
        e.shizukuUid = Priv.shizukuUid();
        e.shizukuVersion = Priv.shizukuVersion();
        e.adbConnected = Priv.adbConnected(context);
        try {
            e.adbState = Priv.adbState(context);
        } catch (Throwable ignored) {
            e.adbState = "";
        }
        e.vscreenAvailable = level != Priv.APP;
        try {
            e.vscreenRunning = VScreen.alive(context);
        } catch (Throwable ignored) {
            e.vscreenRunning = false;
        }
        e.memoryEnabled = memoryEnabled;
        return e;
    }

    // ------------------------------------------------------------------ 文件写入

    static File promptFile(File home) {
        return new File(new File(home, ".codebuddy"), FILE_NAME);
    }

    static File promptFile(Context context) {
        return promptFile(Engine.homeDir(context));
    }

    static String launchArgs(File home) {
        String path = promptFile(home).getAbsolutePath();
        return " --system-prompt-file '" + path.replace("'", "'\\''") + "'";
    }

    /** 引擎启动脚本使用：按指定 HOME 与记忆开关写入提示词文件。 */
    static void syncForEngineStart(Context context, File home, boolean useMemory) {
        synchronized (LOCK) {
            PromptEnv env = collectEnv(context, useMemory);
            stampEnv(env);
            JSONObject cfg = loadConfig(context);
            PromptComposer.Layered l = PromptComposer.compose(env, useMemory, cfg.optString("mode"), activeContent(cfg));
            writeIfChanged(promptFile(home), l.effective);
        }
    }

    /** 普通刷新：环境刷新、预设保存、权限变化时调用；内容不变则不写文件。 */
    static void sync(Context context) {
        synchronized (LOCK) {
            boolean mem = Engine.memoryEnabled(context);
            PromptEnv env = collectEnv(context, mem);
            stampEnv(env);
            JSONObject cfg = loadConfig(context);
            PromptComposer.Layered l = PromptComposer.compose(env, mem, cfg.optString("mode"), activeContent(cfg));
            writeIfChanged(promptFile(context), l.effective);
        }
    }

    /** 使用已采集的环境快照刷新提示词（LocalServer.envJson 用，避免重复探测）。 */
    static void applyEnvSync(Context context, PromptEnv env) {
        synchronized (LOCK) {
            stampEnv(env);
            JSONObject cfg = loadConfig(context);
            PromptComposer.Layered l = PromptComposer.compose(env, env.memoryEnabled, cfg.optString("mode"), activeContent(cfg));
            writeIfChanged(promptFile(context), l.effective);
        }
    }

    public static void refreshAsync(final Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                sync(app);
            } catch (Throwable ignored) {
            }
        }, "wb-prompt-sync");
        t.setDaemon(true);
        t.start();
    }

    private static void writeIfChanged(File target, String text) {
        if (target == null || text == null) return;
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        try {
            if (target.isFile() && target.length() == data.length) {
                FileInputStream in = new FileInputStream(target);
                try {
                    byte[] old = readAllBytes(in);
                    if (java.util.Arrays.equals(old, data)) {
                        lastFile = target;
                        lastFileContent = text;
                        return;
                    }
                } finally {
                    in.close();
                }
            }
        } catch (Throwable ignored) {}
        try {
            File dir = target.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            File tmp = new File(dir, FILE_NAME + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(data);
                out.flush();
            } finally {
                out.close();
            }
            tmp.setReadable(false, false);
            tmp.setReadable(true, true);
            if (!tmp.renameTo(target)) {
                FileOutputStream direct = new FileOutputStream(target);
                try {
                    direct.write(data);
                    direct.flush();
                } finally {
                    direct.close();
                }
                tmp.delete();
            }
            lastFile = target;
            lastFileContent = text;
        } catch (Throwable e) {
            GwLog.i("system prompt write failed");
        }
    }

    private static byte[] readAllBytes(FileInputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    // ------------------------------------------------------------------ 状态给 UI

    static String stateJson(Context context) throws Exception {
        sync(context);
        boolean mem = Engine.memoryEnabled(context);
        PromptEnv env = collectEnv(context, mem);
        stampEnv(env);
        JSONObject cfg = loadConfig(context);
        String mode = cfg.optString("mode", PromptComposer.MODE_DEFAULT);
        String active = cfg.optString("active", "");
        String custom = activeContent(cfg);
        PromptComposer.Layered l = PromptComposer.compose(env, mem, mode, custom);
        JSONArray presets = new JSONArray();
        JSONArray cfgPresets = cfg.optJSONArray("presets");
        if (cfgPresets != null) {
            for (int i = 0; i < cfgPresets.length(); i++) {
                JSONObject p = cfgPresets.optJSONObject(i);
                if (p == null) continue;
                String content = p.optString("content", "");
                presets.put(new JSONObject().put("id", p.optString("id"))
                        .put("name", p.optString("name"))
                        .put("content", content)
                        .put("tokens", PromptComposer.estimateTokens(content)));
            }
        }
        JSONObject layers = new JSONObject();
        int total = 0;
        int core = PromptComposer.estimateTokens(l.core);
        int tools = PromptComposer.estimateTokens(l.tools);
        int envT = PromptComposer.estimateTokens(l.env);
        int memT = PromptComposer.estimateTokens(l.memory);
        int behT = PromptComposer.estimateTokens(l.behavior);
        layers.put("core", core).put("tools", tools).put("env", envT)
                .put("memory", memT).put("behavior", behT)
                .put("total", PromptComposer.estimateTokens(l.effective));
        File f = promptFile(context);
        String actual = l.effective;
        try {
            if (f.isFile()) {
                FileInputStream in = new FileInputStream(f);
                try {
                    actual = new String(readAllBytes(in), StandardCharsets.UTF_8);
                } finally {
                    in.close();
                }
            }
        } catch (Throwable ignored) {}
        return new JSONObject()
                .put("ok", true)
                .put("mode", PromptComposer.normalizeMode(mode))
                .put("activePresetId", active)
                .put("presets", presets)
                .put("effectivePrompt", actual)
                .put("effectiveChars", actual.length())
                .put("effectiveTokens", PromptComposer.estimateTokens(actual))
                .put("layers", layers)
                .put("memoryEnabled", mem)
                .put("envUpdatedAt", env.updatedAt)
                .put("levelName", env.levelName)
                .put("privilegeChannel", env.levelName)
                .put("defaultBehavior", PromptComposer.DEFAULT_BEHAVIOR)
                .toString();
    }
}
