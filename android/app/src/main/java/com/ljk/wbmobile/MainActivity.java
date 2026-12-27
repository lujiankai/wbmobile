package com.ljk.wbmobile;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.view.Window;
import android.view.View;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

import io.flutter.embedding.android.FlutterActivity;
import io.flutter.embedding.engine.FlutterEngine;
import io.flutter.plugin.common.EventChannel;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;

/**
 * Flutter 版入口。
 *
 * 职责重新划过：
 *   · ACP 长连接由 {@link WbAcpClient} 持有（进程级单例，进程由 KeepAlive 前台服务保住）；
 *   · Flutter 只做两件事：下指令（MethodChannel）、订阅事件（EventChannel）；
 *   · 这样切后台、界面重建都不影响正在跑的那一轮，回来还能按 seq 补齐漏掉的事件。
 *
 * 底下的 LocalServer / Engine / Priv / VScreen / adb 仍是 1.5.x 那套 Java。
 */
public class MainActivity extends FlutterActivity {

    private static final String M_CHANNEL = "wb/bridge";
    private static final String E_CHANNEL = "wb/events";
    private static final int REQ_PERM = 1001;
    private static final int REQ_PICK = 1003;
    private static final int REQ_LOGIN = 1004;

    private LocalServer server;
    private long lastBack;
    private EventChannel.EventSink events;
    private MethodChannel.Result pendingPick;
    private MethodChannel.Result pendingLogin;

    private static final java.util.concurrent.ExecutorService MEMORY_WORKER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "wb-memory"));
    private final WbAcpClient.Sink sink = (seq, raw, turn) -> {
        final EventChannel.EventSink s = events;
        if (s != null) {
            Map<String, Object> m = new HashMap<>();
            m.put("seq", seq);
            m.put("raw", raw);
            if (turn != null) m.put("turn", turn);
            s.success(m);
        }
    };

    @Override
    protected void onCreate(Bundle bundle) {
        super.onCreate(bundle);

        Window window = getWindow();
        window.setStatusBarColor(Color.parseColor("#0d1117"));
        window.setNavigationBarColor(Color.parseColor("#0d1117"));
        if (Build.VERSION.SDK_INT >= 29) {
            window.setStatusBarContrastEnforced(false);
            window.setNavigationBarContrastEnforced(false);
        }

        if (!startServices(LocalServer.ensure(this, new Config(this)))) {
            Toast.makeText(this, ui(R.string.service_failed), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        KeepAlive.setChatVisible(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从系统设置/Shizuku 返回后，权限可能已经变化：后台刷新提示词环境并核验计划钩子（不阻塞主线程）。
        final Context app = getApplicationContext();
        PromptManager.refreshAsync(app);
        Thread t = new Thread(() -> {
            try {
                boolean ready = PlanHooks.ensure(app, Engine.homeDir(app),
                        new java.io.File(app.getApplicationInfo().nativeLibraryDir, "libnode.so"));
                PlanGate.setProtectionReady(ready, ready ? "" : "计划保护未就绪，请点击重试");
            } catch (Throwable ignored) {
                PlanGate.setProtectionReady(false, "计划保护未就绪，请点击重试");
            }
        }, "wb-plan-hooks-verify");
        t.setDaemon(true);
        t.start();
    }

    @Override
    protected void onStop() {
        KeepAlive.setChatVisible(false);
        super.onStop();
    }

    /** 初次启动和手动重试共用。保留网关与会话数据，只有第一次成功时申请权限。 */
    private boolean startServices(LocalServer gateway) {
        if (!gateway.isRunning()) return false;
        boolean firstStart = this.server == null;
        this.server = gateway;
        WbAcpClient.get().setBaseUrl("http://127.0.0.1:" + gateway.port());
        WbAcpClient.get().setSink(sink);

        if (firstStart) {
            new Thread(() -> SkillSeed.install(getApplicationContext()), "skill-seed").start();
            KeepAlive.start(this);
            requestRuntimePermissions();
        }

        new Thread(() -> {
            try {
                // 已配置的远程上游在重试时沿用，避免将其覆盖成本机地址。
                if (!firstStart && !LocalServer.localEngine()) return;
                Connector.onGatewayReady();
                String password = Engine.password(this);
                gateway.useEngine(password);
                String started = Engine.start(this);
                if (started != null && !started.equals(password)) gateway.useEngine(started);
                if (started != null) Engine.startGuard(getApplicationContext());
            } catch (RuntimeException failure) {
                GwLog.i("本地引擎启动失败：" + failure.getClass().getSimpleName());
            }
        }, "wb-engine-boot").start();
        return true;
    }

    @Override
    public void configureFlutterEngine(FlutterEngine engine) {
        super.configureFlutterEngine(engine);

        new MethodChannel(engine.getDartExecutor().getBinaryMessenger(), M_CHANNEL)
                .setMethodCallHandler(this::onChannelCall);

        new EventChannel(engine.getDartExecutor().getBinaryMessenger(), E_CHANNEL)
                .setStreamHandler(new EventChannel.StreamHandler() {
                    @Override
                    public void onListen(Object args, EventChannel.EventSink s) {
                        events = s;
                        WbAcpClient.get().setSink(MainActivity.this.sink);
                    }

                    @Override
                    public void onCancel(Object args) {
                        events = null;
                    }
                });
    }

    /**
     * 按当前主题设置系统栏。
     *
     * @param dark 是否深色主题
     * @param bg   主题底色（ARGB），状态栏区域露出的就是这个颜色
     */
    private void applySystemBars(boolean dark, int bg) {
        final Window w = getWindow();
        // ★ 状态栏区域画的是「窗口背景」（styles.xml 里的 windowBackground），
        //   不是 setStatusBarColor 那个色 —— Android 15+ 直接忽略后者。
        //   所以要改的是窗口背景本身，否则状态栏永远是写死的那条黑边。
        try {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(bg));
        } catch (Throwable ignored) {
        }
        try {
            w.getDecorView().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(bg));
        } catch (Throwable ignored) {
        }
        try {
            w.setStatusBarColor(bg);
            w.setNavigationBarColor(bg);
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                w.setStatusBarContrastEnforced(false);
                w.setNavigationBarContrastEnforced(false);
            } catch (Throwable ignored) {
            }
        }
        // 图标外观：深色主题 → 亮图标；浅色主题 → 深图标。
        // 这一步才是「时间看不清」的直接原因，必须跟底色一起改。
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController c = w.getInsetsController();
                if (c != null) {
                    int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    c.setSystemBarsAppearance(dark ? 0 : mask, mask);
                }
            } else {
                int flags = w.getDecorView().getSystemUiVisibility();
                if (dark) {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                } else {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
                w.getDecorView().setSystemUiVisibility(flags);
            }
        } catch (Throwable ignored) {
        }
        GwLog.i("systemBars applied dark=" + dark + " bg=" + Integer.toHexString(bg));
    }

    private void onChannelCall(MethodCall call, MethodChannel.Result result) {
        final WbAcpClient acp = WbAcpClient.get();
        switch (call.method) {
            case "ping":
                result.success("pong");
                return;
            case "systemBars": {
                // ★ 状态栏/导航栏跟着 Flutter 主题走。
                //   Android 15(API 35) 起 setStatusBarColor 被系统忽略，状态栏区域
                //   直接露出身后窗口的底色 —— styles.xml 里写死的 #0d1117。
                //   于是浅色主题下：底色是深色、图标却是按浅色主题算出来的深色图标，
                //   黑压黑，时钟和信号图标全看不见。
                //
                //   这里改成：把窗口整体背景设成主题色（状态栏区域露出的就是这个），
                //   再按主题设置 LIGHT_STATUS_BARS 外观位 —— 深色主题用亮图标，
                //   浅色主题用深图标，两边都保证对比度。
                //
                //   ★ bg 必须用 Number 接：Dart 的 int 在 64 位上是 int64，
                //     StandardMethodCodec 解出来是 java.lang.Long，
                //     直接 cast 成 Integer 会抛 ClassCastException，方法根本进不来。
                Boolean dark = call.argument("dark");
                Number bgNum = call.argument("bg");
                int bg = bgNum == null ? 0xFF0D1117 : bgNum.intValue();
                applySystemBars(dark != null && dark, bg);
                result.success(true);
                return;
            }
            case "env":
                result.success(env());
                return;
            case "promptState": {
                final Context app = getApplicationContext();
                new Thread(() -> {
                    try {
                        String out = PromptManager.stateJson(app);
                        runOnUiThread(() -> result.success(out));
                    } catch (Throwable th) {
                        runOnUiThread(() -> result.error("PROMPT_STATE", String.valueOf(th.getMessage()), null));
                    }
                }, "wb-prompt-state").start();
                return;
            }
            case "promptSave": {
                final Context app = getApplicationContext();
                final String cfg = call.argument("config");
                new Thread(() -> {
                    try {
                        String out = PromptManager.saveConfigJson(app, cfg);
                        runOnUiThread(() -> result.success(out));
                    } catch (Throwable th) {
                        runOnUiThread(() -> result.error("PROMPT_SAVE", String.valueOf(th.getMessage()), null));
                    }
                }, "wb-prompt-save").start();
                return;
            }
            case "promptReset": {
                final String scope = call.argument("scope");
                final Context app = getApplicationContext();
                new Thread(() -> {
                    try {
                        String out = PromptManager.resetDefault(app, scope);
                        runOnUiThread(() -> result.success(out));
                    } catch (Throwable th) {
                        runOnUiThread(() -> result.error("PROMPT_RESET", String.valueOf(th.getMessage()), null));
                    }
                }, "wb-prompt-reset").start();
                return;
            }
            case "promptSetAccount": {
                final Context app = getApplicationContext();
                final String account = call.argument("account");
                new Thread(() -> {
                    try {
                        PromptManager.setAccount(app, account);
                        runOnUiThread(() -> result.success(true));
                    } catch (Throwable th) {
                        runOnUiThread(() -> result.error("PROMPT_ACCOUNT", String.valueOf(th.getMessage()), null));
                    }
                }, "wb-prompt-account").start();
                return;
            }
            case "repairPlan": {
                final Context app = getApplicationContext();
                new Thread(() -> {
                    boolean ok = Engine.repairPlan(app);
                    runOnUiThread(() -> result.success(ok));
                }, "wb-plan-repair").start();
                return;
            }
            case "permStatus": {
                Map<String, Object> m = new HashMap<>();
                m.put("storage", granted(Manifest.permission.READ_EXTERNAL_STORAGE)
                        || granted(Manifest.permission.WRITE_EXTERNAL_STORAGE));
                m.put("allFiles", allFilesGranted());
                m.put("notification", Build.VERSION.SDK_INT < 33
                        || granted(Manifest.permission.POST_NOTIFICATIONS));
                m.put("network", true); // INTERNET 是安装时授予的普通权限
                result.success(m);
                return;
            }
            case "requestPerm": {
                final String name = call.argument("name");
                if (name == null) {
                    result.error("NO_NAME", ui(R.string.missing_name), null);
                    return;
                }
                if ("allFiles".equals(name)) {
                    // 「所有文件访问」不能靠 requestPermissions 授予，只能跳系统设置
                    try {
                        Intent it = new Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:" + getPackageName()));
                        startActivity(it);
                        result.success(true);
                    } catch (Throwable th) {
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                            result.success(true);
                        } catch (Throwable th2) {
                            result.error("NO_SETTINGS", String.valueOf(th2), null);
                        }
                    }
                    return;
                }
                try {
                    if ("notification".equals(name)) {
                        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_PERM);
                    } else {
                        requestPermissions(new String[]{
                                Manifest.permission.READ_EXTERNAL_STORAGE,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM);
                    }
                    result.success(true);
                } catch (Throwable th) {
                    result.error("REQ_FAIL", String.valueOf(th), null);
                }
                return;
            }
            case "kvGet": {
                SharedPreferences sp = getSharedPreferences("wb_ui", MODE_PRIVATE);
                result.success(sp.getString(call.argument("key"), null));
                return;
            }
            case "kvSet": {
                SharedPreferences sp = getSharedPreferences("wb_ui", MODE_PRIVATE);
                final String k = call.argument("key");
                final String v = call.argument("value");
                if (v == null) {
                    sp.edit().remove(k).apply();
                } else {
                    sp.edit().putString(k, v).apply();
                }
                if (UiLanguage.KEY.equals(k)) KeepAlive.languageChanged();
                result.success(true);
                return;
            }
            case "retryStartup":
                new Thread(() -> {
                    try {
                        LocalServer gateway = LocalServer.ensure(this, new Config(this));
                        runOnUiThread(() -> result.success(!isDestroyed() && startServices(gateway)));
                    } catch (RuntimeException failure) {
                        runOnUiThread(() -> result.success(false));
                    }
                }, "wb-start-retry").start();
                return;
            case "startEngine":
                new Thread(() -> {
                    String status = startEngine();
                    runOnUiThread(() -> result.success(status));
                }, "wb-engine-start").start();
                return;
            case "stopEngine":
                Engine.stop(this);
                result.success(true);
                return;
            case "gatewayKeys":
                if (LocalServer.currentPort() < 0) {
                    result.error("GATEWAY", ui(R.string.service_off), null);
                    return;
                }
                Map<String, String> keys = new java.util.HashMap<>();
                keys.put("app", LocalServer.keys().app);
                keys.put("exec", LocalServer.keys().exec);
                result.success(keys);
                return;
            case "webKey":
                if (LocalServer.currentPort() < 0) result.error("GATEWAY", ui(R.string.service_off), null);
                else result.success(LocalServer.keys().issueWebKey());
                return;
            case "localPort":
                result.success(LocalServer.currentPort());
                return;
            case "openaiInfo": {
                // OpenAI 兼容网关的接入信息：给 twoyi（Mobilerun）等
                // 把「大脑」当成 OpenAI Chat Completions 的客户端填。
                int p = LocalServer.currentPort();
                java.util.Map<String, Object> m = new java.util.HashMap<>();
                m.put("baseUrl", p > 0 ? ("http://127.0.0.1:" + p + "/v1") : "");
                m.put("apiKey", this.server == null ? "" : this.server.openaiToken());
                m.put("port", p);
                m.put("modelsUrl", p > 0 ? ("http://127.0.0.1:" + p + "/v1/models") : "");
                result.success(m);
                return;
            }

            // ---------------- ACP：连接在 Java，UI 只下指令 ----------------
            case "acpForgetSession":
                new Thread(() -> {
                    acp.reset();
                    runOnUiThread(() -> result.success(true));
                }, "wb-acp-forget").start();
                return;
            case "acpConnect": {
                final String base = "http://127.0.0.1:" + (this.server == null ? 0 : this.server.port());
                new Thread(() -> {
                    try {
                        acp.connect(base);
                        runOnUiThread(() -> result.success(true));
                    } catch (Throwable th) {
                        runOnUiThread(() -> result.error("ACP_CONNECT", String.valueOf(th.getMessage()), null));
                    }
                }, "wb-acp-connect").start();
                return;
            }
            case "acpNewSession":
                new Thread(() -> {
                    try {
                        String sid = acp.newSession("/sdcard");
                        runOnUiThread(() -> result.success(sid));
                    } catch (Throwable th) {
                        runOnUiThread(() -> result.error("ACP_SESSION", String.valueOf(th.getMessage()), null));
                    }
                }, "wb-acp-session").start();
                return;
            case "acpPrompt":
                try {
                    if (!PromptManager.accountReady())
                        throw new IllegalStateException("当前账号提示词尚未就绪，请检查存储空间后重试");
                    if (!PlanGate.isProtectionReady())
                        throw new IllegalStateException("计划保护未就绪，请点击重试");
                    acp.prompt(call.argument("text"), call.argument("parts"),
                            call.argument("memory"), call.argument("turn"), call.argument("sessionId"),
                            call.argument("memoryOwner"), call.argument("experienceRevisions"), call.argument("memoryScope"));
                    result.success(true);
                } catch (IllegalStateException failure) {
                    result.error("ACP_PROMPT", failure.getMessage(), null);
                }
                return;
            case "memCall": {
                // 智能记忆唯一入口：op + JSON 参数，全部在后台线程跑（SQLite 读写不堵主线程）
                final String op = call.argument("op");
                final String args = call.argument("args");
                MEMORY_WORKER.execute(() -> {
                    try {
                        final String out = MemoryStore.handle(MainActivity.this, op, args);
                        runOnUiThread(() -> result.success(out));
                    } catch (Throwable th) {
                        runOnUiThread(() -> result.error("MEM", String.valueOf(th.getMessage()), null));
                    }
                });
                return;
            }
            case "acpCall": {
                final String method = call.argument("method");
                final String params = call.argument("params");
                new Thread(() -> {
                    try {
                        JSONObject r = acp.call(method, new JSONObject(params == null ? "{}" : params));
                        runOnUiThread(() -> result.success(r.toString()));
                    } catch (Throwable th) {
                        runOnUiThread(() -> result.error("ACP_CALL", String.valueOf(th.getMessage()), null));
                    }
                }, "wb-acp-call").start();
                return;
            }
            case "openDevOptions": {
                try {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                    result.success(true);
                } catch (Throwable th) {
                    try {
                        startActivity(new Intent(Settings.ACTION_SETTINGS));
                        result.success(true);
                    } catch (Throwable th2) {
                        result.error("NO_SETTINGS", String.valueOf(th2), null);
                    }
                }
                return;
            }
            case "openLogin": {
                if (!Endpoints.loginAllowed(call.argument("url"))) {
                    result.error("LOGIN_URL", ui(R.string.untrusted_login), null);
                    return;
                }
                if (pendingLogin != null) {
                    result.error("BUSY", ui(R.string.login_busy), null);
                    return;
                }
                pendingLogin = result;
                try {
                    Intent it = new Intent(this, LoginActivity.class);
                    final String loginUrl = call.argument("url");
                    it.putExtra(LoginActivity.EXTRA_URL, loginUrl);
                    startActivityForResult(it, REQ_LOGIN);
                } catch (Throwable th) {
                    pendingLogin = null;
                    result.error("LOGIN_FAIL", String.valueOf(th), null);
                }
                return;
            }
            case "shareMessage":
            case "openChatLink": {
                try {
                    String value = call.argument("text");
                    if (value == null || value.isEmpty()) throw new IllegalArgumentException();
                    if ("shareMessage".equals(call.method)) {
                        Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT, value);
                        startActivity(Intent.createChooser(share, null));
                    } else {
                        java.net.URI link = java.net.URI.create(value);
                        if (!("https".equals(link.getScheme()) || "http".equals(link.getScheme()))
                                || link.getHost() == null || link.getRawUserInfo() != null) {
                            throw new IllegalArgumentException();
                        }
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(value))
                                .addCategory(Intent.CATEGORY_BROWSABLE));
                    }
                    result.success(true);
                } catch (RuntimeException ex) {
                    result.error("CHAT_ACTION", null, null);
                }
                return;
            }
            case "checkUpdate": {
                final String lang = call.argument("lang");
                new Thread(() -> {
                    String out;
                    try {
                        android.content.pm.PackageInfo pi = getPackageManager()
                                .getPackageInfo(getPackageName(), 0);
                        long code = Build.VERSION.SDK_INT >= 28
                                ? pi.getLongVersionCode() : pi.versionCode;
                        int current = (int) Math.max(0, Math.min(Integer.MAX_VALUE, code));
                        out = UpdateChecker.fetch(current, lang == null ? "" : lang).toString();
                    } catch (Throwable th) {
                        out = UpdateChecker.noUpdate().toString();
                    }
                    final String res = out;
                    runOnUiThread(() -> result.success(res));
                }, "wb-update-check").start();
                return;
            }
            case "openUpdateUrl": {
                final String url = call.argument("url");
                if (!UpdateChecker.trustedUpdateUrl(url)) {
                    result.error("UPDATE_URL", "untrusted update url", null);
                    return;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            .addCategory(Intent.CATEGORY_BROWSABLE));
                    result.success(true);
                } catch (Throwable th) {
                    result.error("OPEN_FAIL", String.valueOf(th), null);
                }
                return;
            }
            case "openUrl": {
                final String url = call.argument("url");
                if (!Endpoints.loginAllowed(url)) {
                    result.error("LOGIN_URL", ui(R.string.untrusted_login), null);
                    return;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    result.success(true);
                } catch (Throwable th) {
                    result.error("OPEN_FAIL", String.valueOf(th), null);
                }
                return;
            }
            case "compressPhoto":
                ChatPhoto.compress(call, result);
                return;
            case "pickFile": {
                if (pendingPick != null) {
                    result.error("BUSY", ui(R.string.picker_busy), null);
                    return;
                }
                pendingPick = result;
                try {
                    Intent it = new Intent(Intent.ACTION_GET_CONTENT);
                    it.addCategory(Intent.CATEGORY_OPENABLE);
                    it.setType("*/*");
                    startActivityForResult(Intent.createChooser(it, ui(R.string.choose_file)), REQ_PICK);
                } catch (Throwable th) {
                    pendingPick = null;
                    result.error("PICK_FAIL", String.valueOf(th), null);
                }
                return;
            }
            case "acpConfigOptions":
                result.success(WbAcpClient.get().configOptionsJson());
                return;
            case "acpSetConfigOption": {
                final String cid = call.argument("configId");
                final Object val = call.argument("value");
                if (cid == null) {
                    result.error("NO_ID", ui(R.string.missing_config), null);
                    return;
                }
                new Thread(() -> {
                    try {
                        acp.setConfigOption(cid, val);
                        runOnUiThread(() -> result.success(true));
                    } catch (Throwable th) {
                        runOnUiThread(() -> result.error("SET_CFG", String.valueOf(th.getMessage()), null));
                    }
                }, "wb-set-config").start();
                return;
            }
            case "acpModels":
                result.success(WbAcpClient.get().modelsJson());
                return;
            case "acpSetModel": {
                final String mid = call.argument("modelId");
                new Thread(() -> {
                    try {
                        acp.setModel(mid);
                        runOnUiThread(() -> result.success(true));
                    } catch (Throwable th) {
                        runOnUiThread(() -> result.error("SET_MODEL", String.valueOf(th.getMessage()), null));
                    }
                }, "wb-set-model").start();
                return;
            }
            case "acpCancel":
                new Thread(() -> {
                    try {
                        acp.cancel(call.argument("turn"));
                        runOnUiThread(() -> result.success(true));
                    } catch (Exception failure) {
                        runOnUiThread(() -> result.error("ACP_CANCEL", failure.getMessage(), null));
                    }
                }, "wb-acp-cancel").start();
                return;
            case "acpReply": {
                Object id = call.argument("id");
                String resultJson = call.argument("result");
                new Thread(() -> {
                    try {
                        acp.replyToTurn(call.argument("turn"), id,
                                new JSONObject(resultJson == null ? "{}" : resultJson));
                        runOnUiThread(() -> result.success(true));
                    } catch (Exception failure) {
                        runOnUiThread(() -> result.error("ACP_REPLY", failure.getMessage(), null));
                    }
                }, "wb-acp-reply").start();
                return;
            }
            case "acpStoppedReplies":
                result.success(acp.stoppedReplyKeys(call.argument("sessionId")));
                return;
            case "acpSeq":
                result.success(acp.lastSeq());
                return;
            case "acpReplay": {
                Integer from = call.argument("from");
                int n = acp.replayFrom(from == null ? 0 : from, this.sink);
                result.success(n);
                return;
            }
            default:
                result.notImplemented();
        }
    }

    /**
     * 这里只返回"瞬时值"（端口、版本、会话号）。
     *
     * ★ 引擎状态不要在这里探测：
     *   Android 9 起主线程网络访问默认抛 NetworkOnMainThreadException，
     *   Engine.healthy()/ours() 里 catch 掉就变成 false，界面会永远显示
     *   「引擎未运行」——哪怕引擎活得好好的；而且每次调用还会把主线程堵住最多 2.4 秒。
     *   引擎状态由 UI 直接读本地服务的 /_env（那边在自己的线程里探测，结果是对的）。
     */
    private Map<String, Object> env() {
        Map<String, Object> m = new HashMap<>();
        m.put("port", LocalServer.currentPort());
        m.put("version", versionName());
        WbAcpClient.get().writeEnvironment(m);
        m.put("planReady", PlanGate.isProtectionReady());
        m.put("planError", PlanGate.protectionError());
        return m;
    }

    private boolean granted(String perm) {
        try {
            return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable th) {
            return false;
        }
    }

    /** 「所有文件访问」：Android 11+ 只能在系统设置里开，没有 API 直接查 */
    private boolean allFilesGranted() {
        try {
            if (Build.VERSION.SDK_INT < 30) return true;
            java.io.File sd = new java.io.File("/sdcard");
            return sd.canWrite() || Environment.isExternalStorageManager();
        } catch (Throwable th) {
            return false;
        }
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable th) {
            return "?";
        }
    }

    private String startEngine() {
        try {
            String started = Engine.start(this);
            if (started != null) {
                Engine.startGuard(getApplicationContext());
                return started;
            }
            return ui(R.string.start_failed, Engine.lastError());
        } catch (Throwable th) {
            return ui(R.string.start_failed, th);
        }
    }

    private void requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT < 30
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_PERM);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_PERM);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_LOGIN) {
            final MethodChannel.Result r = pendingLogin;
            pendingLogin = null;
            if (r != null) {
                String outcome = resultCode == RESULT_OK ? "authenticated"
                        : resultCode == LoginActivity.TIMEOUT ? "timeout"
                        : resultCode == LoginActivity.OFFLINE ? "offline"
                        : resultCode == LoginActivity.FAILED ? "failed" : "cancelled";
                r.success(outcome);
            }
            return;
        }
        if (requestCode == REQ_PICK) {
            final MethodChannel.Result r = pendingPick;
            pendingPick = null;
            if (r == null) return;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                r.success(null);
                return;
            }
            final Uri uri = data.getData();
            new Thread(() -> {
                try {
                    String name = "file";
                    Cursor c = getContentResolver().query(uri, null, null, null, null);
                    if (c != null) {
                        int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        if (c.moveToFirst() && idx >= 0) name = c.getString(idx);
                        c.close();
                    }
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        if (in == null) throw new java.io.IOException(ui(R.string.file_open_failed));
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            if (n > Attachments.FILE_LIMIT - bos.size()) {
                                runOnUiThread(() -> r.error("PICK_TOO_LARGE", ui(R.string.file_too_large), null));
                                return;
                            }
                            bos.write(buf, 0, n);
                        }
                    }
                    Map<String, Object> m = new HashMap<>();
                    m.put("name", name);
                    m.put("bytes", bos.toByteArray());
                    m.put("mime", getContentResolver().getType(uri));
                    runOnUiThread(() -> r.success(m));
                } catch (Throwable th) {
                    runOnUiThread(() -> r.error("PICK_READ", String.valueOf(th), null));
                }
            }, "wb-pick").start();
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onBackPressed() {
        long now = System.currentTimeMillis();
        if (now - this.lastBack < 2000) {
            super.onBackPressed();
        } else {
            this.lastBack = now;
            Toast.makeText(this, ui(R.string.press_again), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onDestroy() {
        events = null;
        WbAcpClient.get().clearSink(sink);
        // ★ 故意不关本地服务：twoyi 等客户端在别的 App 里跑，
        //   本 App 退到后台、Activity 被系统回收时，客户端还得能连上 127.0.0.1。
        //   服务随进程存活（KeepAlive 前台服务保活进程），进程真没了自然会回收。
        super.onDestroy();
    }

    private String ui(int id, Object... args) {
        return UiLanguage.resources(this).getString(id, args);
    }
}
