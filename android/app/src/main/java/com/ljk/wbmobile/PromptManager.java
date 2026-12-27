package com.ljk.wbmobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Process;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * 手机版系统提示词管理器（配置、事务保存、账号隔离与 /v1 中性提示词）。
 *
 * 文件位置：
 *  - 主会话：<Engine HOME>/.codebuddy/wb-system-prompt.md （引擎 --system-prompt-file，每轮重新读取）
 *  - /v1 外部接口：<Engine HOME>/.codebuddy/wb-system-prompt-external.md （独立引擎读取，中性配置）
 *
 * 保存是事务性的：先写临时文件并回读核验，再替换目标并回读；写配置并回读，任何一步失败都会
 * 回滚文件与配置并返回 ok=false，预览只显示磁盘上实际生效的内容及来源。
 * 预设按 WorkBuddy 账号（userId）隔离存储；未识别账号时使用本地默认槽并仅在首次升级时迁移一次。
 */
public final class PromptManager {
    private PromptManager() {}

    static final String PREF = "wb_ui";
    static final String K_CONFIG = "sysprompt.config";
    static final String K_MIGRATED = "sysprompt.migrated";
    // Only bind the authenticated account for the lifetime of this process.
    private static String activeScope = "";
    private static volatile boolean accountReady = false;
    static boolean accountReady() { return accountReady; }
    static final String FILE_NAME = "wb-system-prompt.md";
    static final String EXTERNAL_FILE_NAME = "wb-system-prompt-external.md";
    static final int MAX_PRESETS = 20;
    static final int MAX_NAME = 60;
    static final int MAX_CONTENT = 20000;

    private static final Object LOCK = new Object();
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

    private static SharedPreferences pref(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static String newId() {
        return "p_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private static String scopeHash(String account) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] out = md.digest(account.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 8 && i < out.length; i++) {
                b.append(String.format(Locale.US, "%02x", out[i] & 255));
            }
            return b.toString();
        } catch (Throwable t) {
            return Integer.toHexString(account.hashCode());
        }
    }

    private static String configKey(Context context) {
        return K_CONFIG + "." + (activeScope.isEmpty() ? "guest" : activeScope);
    }

    public static void setAccount(Context context, String account) {
        String a = account == null ? "" : account.trim();
        synchronized (LOCK) {
            String scope = a.isEmpty() ? "" : scopeHash(a);
            if (!scope.equals(activeScope)) {
                accountReady = false;
                PlanGate.resetAll();
                activeScope = scope;
            }
            sync(context);
            if (!accountReady) throw new IllegalStateException("提示词切换失败，请检查存储空间后重试");
        }
    }

    private static void migrateLegacyIfNeeded(Context context, String key) {
        try {
            SharedPreferences sp = pref(context);
            if ("1".equals(sp.getString(K_MIGRATED, ""))) return;
            String legacy = sp.getString(K_CONFIG, "");
            if (legacy == null || legacy.trim().isEmpty()) return;
            try {
                normalize(new JSONObject(legacy), false);
            } catch (Throwable bad) {
                return;
            }
            sp.edit().putString(key, legacy).putString(K_MIGRATED, "1").commit();
        } catch (Throwable ignored) {
        }
    }

    private static JSONObject loadConfig(Context context) {
        String key = configKey(context);
        String raw = pref(context).getString(key, "");
        if ((raw == null || raw.isEmpty()) && !activeScope.isEmpty()) {
            migrateLegacyIfNeeded(context, key);
            raw = pref(context).getString(key, "");
        }
        if (raw == null || raw.isEmpty()) return defaults();
        try {
            return normalize(new JSONObject(raw), false);
        } catch (Throwable e) {
            return defaults();
        }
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

    /** 事务保存：写文件并核验 → 写配置并核验；任何一步失败回滚并返回 ok=false（不抛异常）。 */
    static String saveConfigJson(Context context, String json) {
        synchronized (LOCK) {
            JSONObject cfg;
            try {
                JSONObject in = new JSONObject(json == null ? "{}" : json);
                if (in.has("scope") && !activeScope.equals(in.optString("scope", "")))
                    return errorState(context, "登录账号已变化，请重新打开预设");
                cfg = normalize(in, true);
            } catch (Throwable bad) {
                return errorState(context, "提示词配置无效：" + shortError(bad));
            }
            return commitConfig(context, cfg);
        }
    }

    static String resetDefault(Context context, String scope) {
        synchronized (LOCK) {
            if (scope != null && !activeScope.equals(scope))
                return errorState(context, "登录账号已变化，请重新打开预设");
            try {
                JSONObject cfg = loadConfig(context);
                JSONObject out = new JSONObject().put("mode", PromptComposer.MODE_DEFAULT)
                        .put("active", "")
                        .put("presets", cfg.optJSONArray("presets") == null
                                ? new JSONArray() : cfg.optJSONArray("presets"));
                return commitConfig(context, normalize(out, true));
            } catch (Throwable bad) {
                return errorState(context, "恢复默认失败：" + shortError(bad));
            }
        }
    }

    private static String commitConfig(Context context, JSONObject cfg) {
        boolean mem = Engine.memoryEnabled(context);
        PromptEnv env;
        try {
            env = collectEnv(context, mem);
            stampEnv(env);
        } catch (Throwable bad) {
            return errorState(context, "读取运行环境失败：" + shortError(bad));
        }
        PromptComposer.Layered layered;
        try {
            layered = PromptComposer.compose(env, mem, cfg.optString("mode"), activeContent(cfg));
        } catch (Throwable bad) {
            return errorState(context, "组装提示词失败：" + shortError(bad));
        }
        File target = promptFile(context);
        boolean hadOld = target.isFile();
        byte[] oldBytes = hadOld ? readFileBytes(target) : null;
        if (hadOld && oldBytes == null) return errorState(context, "无法备份当前提示词，未覆盖文件");
        String key = configKey(context);
        String oldRaw = "";
        try {
            oldRaw = pref(context).getString(key, "");
        } catch (Throwable ignored) {
        }

        // 1) 先写目标文件并回读核验（临时路径不可写时直接失败，不会假装成功）
        String err = writeVerified(target, layered.effective);
        if (err != null) {
            if (!java.util.Arrays.equals(oldBytes, readFileBytes(target)) &&
                    !restoreFile(target, hadOld, oldBytes)) accountReady = false;
            return errorState(context, "提示词文件写入失败：" + err);
        }
        // 2) 提交配置并回读
        boolean committed = false;
        try {
            committed = pref(context).edit().putString(key, cfg.toString()).commit();
        } catch (Throwable ignored) {
        }
        String readback = null;
        try {
            readback = pref(context).getString(key, "");
        } catch (Throwable ignored) {
        }
        if (!committed || !cfg.toString().equals(readback)) {
            boolean restored = restoreFile(target, hadOld, oldBytes);
            try {
                pref(context).edit().putString(key, oldRaw == null ? "" : oldRaw).commit();
            } catch (Throwable ignored) {
            }
            if (!restored) accountReady = false;
            return errorState(context, restored
                    ? "配置保存未生效（已恢复原提示词文件）"
                    : "配置保存未生效，且原提示词文件恢复失败，请检查存储空间");
        }
        accountReady = true;
        // 3) 外部接口中性提示词独立文件同步刷新（失败不影响主配置，但由其独立写入）
        try {
            writeIfChanged(externalPromptFile(Engine.homeDir(context)),
                    PromptComposer.composeExternal(env).effective);
        } catch (Throwable ignored) {
        }
        try {
            JSONObject out = new JSONObject(stateJson(context));
            out.put("ok", true);
            return out.toString();
        } catch (Throwable bad) {
            JSONObject out = new JSONObject();
            try {
                out.put("ok", true).put("effectivePrompt", layered.effective)
                        .put("effectiveChars", layered.effective.length())
                        .put("effectiveTokens", PromptComposer.estimateTokens(layered.effective));
            } catch (Throwable ignored) {
            }
            return out.toString();
        }
    }

    private static String errorState(Context context, String message) {
        JSONObject out = new JSONObject();
        try {
            try {
                out = new JSONObject(stateJson(context));
            } catch (Throwable ignored) {
            }
            out.put("ok", false);
            out.put("error", message == null ? "" : message);
        } catch (Throwable ignored) {
        }
        return out.toString();
    }

    private static String shortError(Throwable t) {
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }

    private static void stampEnv(PromptEnv e) {
        String sig = e.signature();
        if (sig.equals(lastEnvSig) && lastEnvAt != null && !lastEnvAt.isEmpty()) {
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

    /**
     * 采集当前运行环境；LocalServer /_env、提示词与保存预览共用这一份结果。
     * 被动读取：不重置通道缓存、不主动探测 root（只有明确选择了 root 启动方式才探测），
     * 避免打开提示词面板或预览时触发 su 授权。
     */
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
        int level = Priv.levelNoProbe(context);
        e.level = level;
        e.levelName = Priv.name(level);
        e.mode = Priv.mode(context);
        e.privUid = Priv.uidFor(level);
        e.cwd = Engine.engineCwd(context);
        e.home = Engine.homeDir(context).getAbsolutePath();
        e.allFiles = Priv.allFiles();
        boolean canWriteSd = false;
        try {
            canWriteSd = new File("/sdcard").canWrite();
        } catch (Throwable ignored) {
        }
        e.sdcardWritable = e.allFiles || canWriteSd;
        // 只在明确选择 root 启动方式时探测；普通/自动模式显示“未检查”，由运行环境面板的主动检查探测。
        e.rootChecked = "root".equals(e.mode);
        e.rootAvailable = e.rootChecked && Priv.probeRoot();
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
        e.vscreenAvailable = level != 0;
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

    static File externalPromptFile(File home) {
        return new File(new File(home, ".codebuddy"), EXTERNAL_FILE_NAME);
    }

    static File externalPromptFile(Context context) {
        return externalPromptFile(Engine.homeDir(context));
    }

    static String launchArgs(File home) {
        String path = promptFile(home).getAbsolutePath();
        return " --system-prompt-file '" + path.replace("'", "'\\''") + "'";
    }

    static String externalLaunchArgs(File home) {
        String path = externalPromptFile(home).getAbsolutePath();
        return " --system-prompt-file '" + path.replace("'", "'\\''") + "'";
    }

    /** 引擎启动脚本使用：按指定 HOME 与记忆开关写入主提示词与外部中性提示词。 */
    static void syncForEngineStart(Context context, File home, boolean useMemory) {
        synchronized (LOCK) {
            PromptEnv env = collectEnv(context, useMemory);
            stampEnv(env);
            JSONObject cfg = loadConfig(context);
            PromptComposer.Layered l = PromptComposer.compose(env, useMemory, cfg.optString("mode"), activeContent(cfg));
            accountReady = writeIfChanged(promptFile(home), l.effective);
            writeIfChanged(externalPromptFile(home), PromptComposer.composeExternal(env).effective);
        }
    }

    /** /v1 独立引擎启动前写入中性提示词文件（不读取账号预设与个人记忆开关）。 */
    static void syncExternalForStart(Context context, File home, boolean memoryEnabled) {
        synchronized (LOCK) {
            PromptEnv env = collectEnv(context, memoryEnabled);
            stampEnv(env);
            if (!writeIfChanged(externalPromptFile(home), PromptComposer.composeExternal(env).effective))
                throw new IllegalStateException("外部接口提示词写入失败");
        }
    }

    /** 普通刷新：环境刷新、预设保存、权限变化时调用；内容不变则不写文件。 */
    static void sync(Context context) {
        synchronized (LOCK) {
            boolean mem = Engine.memoryEnabled(context);
            PromptEnv env = collectEnv(context, mem);
            stampEnv(env);
            writeRuntimeFiles(context, env, true);
        }
    }

    private static void writeRuntimeFiles(Context context, PromptEnv env, boolean includeMain) {
        if (includeMain) {
            JSONObject cfg = loadConfig(context);
            PromptComposer.Layered l = PromptComposer.compose(env, env.memoryEnabled,
                    cfg.optString("mode"), activeContent(cfg));
            accountReady = writeIfChanged(promptFile(context), l.effective);
        }
        writeIfChanged(externalPromptFile(context), PromptComposer.composeExternal(env).effective);
    }

    /** 使用已采集的环境快照刷新提示词（LocalServer.envJson 用，避免重复探测）。 */
    static void applyEnvSync(Context context, PromptEnv env) {
        synchronized (LOCK) {
            stampEnv(env);
            writeRuntimeFiles(context, env, true);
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

    private static boolean writeIfChanged(File target, String text) {
        if (target == null || text == null) return false;
        try {
            if (target.isFile()) {
                String old = readFileText(target);
                if (text.equals(old)) return true;
            }
            String err = writeVerified(target, text);
            if (err != null) GwLog.i("system prompt write failed: " + err);
            return err == null;
        } catch (Throwable e) {
            GwLog.i("system prompt write failed");
            return false;
        }
    }

    /** 写临时文件 → 回读核验 → 替换目标 → 再回读核验。返回 null 成功，否则错误说明。 */
    private static String writeVerified(File target, String text) {
        if (target == null || text == null) return "目标或内容为空";
        File dir = target.getParentFile();
        try {
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return "无法创建目录";
            File tmp = new File(dir, target.getName() + ".tmp");
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(data);
                out.flush();
            } finally {
                out.close();
            }
            String tmpBack = readFileText(tmp);
            if (!text.equals(tmpBack)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return "临时文件回读不一致";
            }
            java.nio.file.Files.move(tmp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            if (!text.equals(readFileText(target))) return "目标文件回读不一致";
            return null;
        } catch (Throwable t) {
            return shortError(t);
        }
    }

    private static boolean restoreFile(File target, boolean hadOld, byte[] oldBytes) {
        try {
            if (!hadOld || oldBytes == null) {
                //noinspection ResultOfMethodCallIgnored
                return !target.exists() || target.delete();
            }
            return writeVerified(target, new String(oldBytes, StandardCharsets.UTF_8)) == null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String readFileText(File f) {
        try {
            if (f == null || !f.isFile()) return null;
            byte[] b = readFileBytes(f);
            return b == null ? null : new String(b, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] readFileBytes(File f) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ 状态给 UI

    /**
     * 读取当前状态（只读被动，不探测 root、不重写文件）。预览以磁盘上的提示词文件为准：
     * 文件缺失时 effectivePrompt 为空，不再用内存拼装的内容冒充已生效。
     */
    static String stateJson(Context context) throws Exception {
        synchronized (LOCK) { return snapshot(context); }
    }

    private static String snapshot(Context context) throws Exception {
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
        int core = PromptComposer.estimateTokens(l.core);
        int tools = PromptComposer.estimateTokens(l.tools);
        int envT = PromptComposer.estimateTokens(l.env);
        int memT = PromptComposer.estimateTokens(l.memory);
        int behT = PromptComposer.estimateTokens(l.behavior);
        layers.put("core", core).put("tools", tools).put("env", envT)
                .put("memory", memT).put("behavior", behT)
                .put("total", PromptComposer.estimateTokens(l.effective));
        File f = promptFile(context);
        String disk = f.isFile() ? readFileText(f) : null;
        boolean exists = disk != null;
        String actual = exists ? disk : "";
        boolean matches = exists && l.effective.equals(disk);
        String account = activeScope;
        return new JSONObject()
                .put("ok", true)
                .put("mode", PromptComposer.normalizeMode(mode))
                .put("activePresetId", active)
                .put("presets", presets)
                .put("effectivePrompt", actual)
                .put("effectiveChars", actual.length())
                .put("effectiveTokens", PromptComposer.estimateTokens(actual))
                .put("previewSource", exists ? "file" : "missing")
                .put("fileExists", exists)
                .put("fileMatchesConfig", matches)
                .put("accountScoped", !account.isEmpty())
                .put("scope", account)
                .put("layers", layers)
                .put("memoryEnabled", mem)
                .put("envUpdatedAt", env.updatedAt)
                .put("levelName", env.levelName)
                .put("privilegeChannel", env.levelName)
                .put("defaultBehavior", PromptComposer.DEFAULT_BEHAVIOR)
                .toString();
    }
}
