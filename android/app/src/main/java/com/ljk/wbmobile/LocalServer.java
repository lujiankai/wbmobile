package com.ljk.wbmobile;

import android.content.Context;
import android.content.Intent;
import android.content.res.AssetManager;
import com.ljk.wbmobile.adb.AdbDaemon;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;
import rikka.shizuku.ShizukuProvider;

/* loaded from: classes.dex */
final class LocalServer implements Runnable {
    static final int BASE_PORT = 3847;
    private static final int MEM_MAX_BYTES = 65536;
    private static final int PORT_TRIES = 5;
    private final Context app;
    private final AssetManager assets;
    private final Upstream upstream;
    private GatewayPolicy policy;
    private final java.util.concurrent.ThreadPoolExecutor workers = GatewayRequest.workers(16, "wb-req");
    private volatile ServerSocket server;
    private volatile boolean running = true;
    private volatile boolean started;
    private volatile int port = BASE_PORT;
    private final String build = String.valueOf(System.currentTimeMillis());

    /** 进程级单例：本地服务不能跟着 Activity 一起死 */
    private static volatile LocalServer INSTANCE;

    /**
     * 拿到（必要时启动）本地服务。
     *
     * ★ 为什么必须是进程级而不是 Activity 级：
     *   twoyi 这类客户端是通过 http://127.0.0.1:&lt;port&gt; 访问本机的，
     *   而客户端在前台时本 App 必然在后台 —— Android 一旦回收后台 Activity，
     *   onDestroy 里 server.stop() 就会把网关关掉，客户端立刻连不上。
     *   所以这里做成进程级单例，只在进程真的结束时才随 JVM 一起回收。
     */
    static synchronized LocalServer ensure(Context context, Config config) {
        LocalServer s = INSTANCE;
        if (s != null && s.started && s.running) {
            return s;
        }
        Context app = context.getApplicationContext();
        s = new LocalServer(app, app.getAssets(), config);
        if (!s.start()) {
            return s; // 启动失败（端口被占用），调用方据此提示
        }
        INSTANCE = s;
        return s;
    }

    /** 当前监听端口（未启动返回 -1）。连接器要用它拼 MCP 的 url。 */
    static int currentPort() {
        LocalServer s = INSTANCE;
        return (s != null && s.started) ? s.port : -1;
    }

    /** 网关是否真的在监听 */
    boolean isRunning() {
        return this.started && this.running;
    }

    /* 原 D8 合成比较器（LocalServer$1），等价于按文件名排序 */
    private static final Comparator<File> FILE_NAME_ORDER = (a, b) -> a.getName().compareTo(b.getName());

    LocalServer(Context context, AssetManager assetManager, Config config) {
        this.app = context.getApplicationContext();
        this.assets = assetManager;
        this.upstream = new Upstream(config);
    }

    int port() {
        return this.port;
    }

    boolean start() {
        GwLog.init(this.app.getFilesDir());
        try {
            Secrets.migrateLegacy(app);
            Connector.init(app);
            policy = new GatewayPolicy(key("gateway", "exec"), key("gateway", "mcp"),
                    key("priv", "openai_token"));
        } catch (RuntimeException unavailable) {
            GwLog.i("Gateway credentials unavailable");
            return false;
        }
        // 飞书 OAuth 回调单独占固定端口 3846，与网关端口解耦 ——
        // 开放平台的重定向 URL 白名单是精确匹配，端口浮动就白填了。
        // 起不来也不影响主流程，Connector.redirectUri() 会回落到网关端口。
        OAuthCallbackServer.start(app);
        for (int i = BASE_PORT; i < BASE_PORT + PORT_TRIES; i++) {
            try {
                ServerSocket serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new InetSocketAddress("127.0.0.1", i), 64);
                this.server = serverSocket;
                this.port = i;
                this.started = true;
                app.getSharedPreferences("priv", 0).edit().putInt("exec_port", port).commit();
                Thread thread = new Thread(this, "wb-http");
                thread.setDaemon(true);
                thread.start();
                return true;
            } catch (IOException e) {
            }
        }
        return false;
    }

    void stop() {
        this.running = false;
        workers.shutdown();
        ServerSocket serverSocket = this.server;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException e) {
            }
        }
    }

    @Override // java.lang.Runnable
    public void run() {
        while (this.running) {
            try {
                final Socket accept = this.server.accept();
                try {
                    workers.execute(() -> handle(accept));
                } catch (java.util.concurrent.RejectedExecutionException busy) {
                    accept.close();
                }
            } catch (IOException e) {
                if (!running) return;
            }
        }
    }

    private String key(String scope, String name) {
        Secrets vault = new Secrets(app, scope);
        String value = vault.read(name);
        if (!value.isEmpty()) return value;
        value = ("openai_token".equals(name) ? "wb-" : "") + GatewayPolicy.randomToken();
        vault.save(name, value);
        return value;
    }

    static GatewayPolicy keys() {
        LocalServer s = INSTANCE;
        if (s == null || !s.isRunning()) throw new IllegalStateException("本地网关未启动");
        return s.policy;
    }

    static boolean localEngine() {
        LocalServer s = INSTANCE;
        return s != null && s.upstream.isLocalEngine();
    }

    static boolean memoryActive() {
        LocalServer s = INSTANCE;
        return s != null && s.isRunning() && s.upstream.isLocalEngine() && Engine.memoryEnabled(s.app)
                && "1".equals(s.app.getSharedPreferences("wb_ui", 0).getString("memory.active", "0"));
    }

    static boolean hasMemoryPrompt() {
        LocalServer s = INSTANCE;
        return s != null && "79".equals(s.app.getSharedPreferences("wb_ui", 0).getString("memory.prompt", ""));
    }

    void useEngine(String password) { upstream.useEngine(password); }
    String openaiToken() { return isRunning() ? policy.openai : ""; }

    private void handle(Socket socket) {
        try (Socket client = socket) {
            if (!client.getInetAddress().isLoopbackAddress()) return;
            client.setTcpNoDelay(true);
            client.setSoTimeout(10000);
            InputStream in = new BufferedInputStream(client.getInputStream(), 8192);
            OutputStream out = client.getOutputStream();
            try {
                GatewayRequest r = GatewayRequest.readHead(in);
                if (OAuthCallbackServer.matches(r, port)) {
                    OAuthCallbackServer.callback(app, r, out);
                    return;
                }
                GatewayPolicy.Route route = GatewayPolicy.route(r.path);
                int denied = policy.authorize(r, route, port);
                if (denied != 0) {
                    writeAll(out, denied, "application/json; charset=utf-8",
                            object("error", object("code", "DENIED", "message", reason(denied)))
                                    .toString().getBytes(StandardCharsets.UTF_8), "X-WB-Denied: 1\r\n");
                    return;
                }
                if (route == GatewayPolicy.Route.ATTACH) {
                    handleAttach(r, in, out);
                    return;
                }
                dispatch(route, r, r.readBody(in), out);
            } catch (GatewayRequest.Invalid invalid) {
                err(out, invalid.status, "BAD_REQUEST", reason(invalid.status));
            }
        } catch (IOException disconnected) {
            // 客户端取消请求或超时。
        } catch (RuntimeException failure) {
            GwLog.i("Gateway failure " + failure.getClass().getSimpleName());
        }
    }

    private void dispatch(GatewayPolicy.Route route, GatewayRequest r, byte[] body, OutputStream out)
            throws IOException {
        switch (route) {
            case STATIC: serveStatic(r.path, out); break;
            case CONFIG: upstream.configure(r.method, body, out, port, Priv.levelNoProbe(app)); break;
            case PROXY: upstream.proxy(r, body, out); break;
            case OPENAI: new OpenAiHandler(app).handle(r.method, r.path, body, out); break;
            case EXEC: handleExec(r.method, body, out); break;
            case MEMORY_MCP:
                if (!memoryActive()) throw new GatewayRequest.Invalid(403);
                if (!"POST".equals(r.method)) throw new GatewayRequest.Invalid(405);
                if (body.length > 32768) throw new GatewayRequest.Invalid(413);
                try {
                    org.json.JSONObject response = MemoryMcp.respond(
                            new org.json.JSONObject(new String(body, StandardCharsets.UTF_8)),
                            (meta, name, value) -> {
                                WbAcpClient chat = WbAcpClient.get();
                                MemoryToolTurn turn = chat.memoryTurn(meta);
                                if (turn == null || !memoryActive()) return null;
                                String result = MemoryStore.tool(app, turn, name, value,
                                        () -> memoryActive() && chat.memoryTurn(meta) == turn);
                                return chat.memoryTurn(meta) == turn && memoryActive() ? result : null;
                            });
                    if (response == null) writeAll(out, 202, "application/json", new byte[0]);
                    else json(out, response.toString());
                } catch (IOException disconnected) {
                    throw disconnected;
                } catch (Exception failure) {
                    err(out, 400, "MEMORY_MCP_ERROR", "本机记忆查询未完成");
                }
                break;
            case MCP:
                if (!Connector.enabled() || !Connector.ready()) throw new GatewayRequest.Invalid(403);
                try {
                    McpHttp.handle(r.method, body, out);
                } catch (IOException disconnected) {
                    throw disconnected;
                } catch (Exception failure) {
                    err(out, 500, "MCP_ERROR", "连接器请求处理失败");
                }
                break;
            case CONNECTORS: handleConnectors(r.method, r.path, r.query, body, out); break;
            case ENV: handleEnv(r.method, r.path, body, out); break;
            case SKILLS: handleSkills(r.method, r.path, body, out); break;
            case PLUGINS: handlePlugins(r.method, r.path, body, out); break;
            case VSCREEN: handleVScreen(r.method, r.path, r.query, body, out); break;
            case ADB: handleAdb(r.method, r.path, body, out); break;
            case DIAG: handleDiag(r.method, r.path, body, out); break;
            case MEMORY: handleMemory(r.method, r.query, body, out); break;
            case EXPMEM: handleExpReport(r.method, r.query, body, out); break;
            case PLAN_GATE: handlePlanGate(r.method, body, out); break;
            default: throw new GatewayRequest.Invalid(404);
        }
    }

    /** PreToolUse 计划确认钩子的查询入口：只返回是否放行与给模型看的说明，不涉及任何用户正文。 */
    private void handlePlanGate(String method, byte[] body, OutputStream out) throws IOException {
        if (!"POST".equals(method)) {
            writeAll(out, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (body == null || body.length > 65536) throw new GatewayRequest.Invalid(413);
        try {
            org.json.JSONObject j = new org.json.JSONObject(new String(body, StandardCharsets.UTF_8));
            if ("tool_result".equals(j.optString("event", ""))) {
                String note = PlanGate.onToolResult(j.optString("session_id", ""),
                        j.optString("tool_name", ""), j.optString("call_id", ""), j.optBoolean("failed", false),
                        j.optString("category", ""), j.optString("diagnostic", ""));
                if (!note.isEmpty()) WbAcpClient.get().checkBudget(j.optString("session_id", ""));
                json(out, new org.json.JSONObject().put("allow", true).put("note", note == null ? "" : note).toString());
                return;
            }
            String reason = PlanGate.denyReason(j.optString("session_id", ""), j.optString("tool_name", ""),
                    j.optString("call_id", ""), j.optBoolean("plan", false), j.optString("path", ""));
            if (reason != null) WbAcpClient.get().checkBudget(j.optString("session_id", ""));
            if (reason == null) json(out, "{\"allow\":true}");
            else json(out, new org.json.JSONObject().put("allow", false).put("reason", reason).toString());
        } catch (Exception e) {
            err(out, 400, "PLAN_GATE", "计划确认请求无效");
        }
    }

    private void handleEnv(String str, String str2, byte[] bArr, OutputStream outputStream) throws IOException {
        try {
            if ("/_env".equals(str2)) {
                if (!"GET".equals(str)) {
                    writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                    return;
                } else {
                    json(outputStream, envJson());
                    return;
                }
            }
            if (!"POST".equals(str)) {
                writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if ("/_env/mode".equals(str2)) {
                String jstr = jstr(bArr == null ? "" : new String(bArr, StandardCharsets.UTF_8), "mode");
                if (jstr == null || !jstr.matches("auto|root|shizuku|app|adb")) {
                    err(outputStream, 400, "BAD_MODE", "mode 只能是 auto / root / shizuku / adb / app");
                    return;
                } else {
                    Priv.setMode(this.app, jstr);
                    json(outputStream, envJson());
                    return;
                }
            }
            if ("/_env/root".equals(str2)) {
                boolean enableRoot = Priv.enableRoot(this.app);
                Priv.reset();
                String envJson = envJson();
                if (!enableRoot) {
                    envJson = new org.json.JSONObject(envJson).put("ok", false)
                            .put("error", "拿不到 root：可能没装 su，或者授权框被拒绝了").toString();
                }
                json(outputStream, envJson);
                return;
            }
            boolean z = false;
            if ("/_env/shizuku".equals(str2)) {
                json(outputStream, "{\"requested\":" + Priv.requestShizuku(0) + "}");
                return;
            }
            if ("/_env/shizuku-open".equals(str2)) {
                try {
                    Intent launchIntentForPackage = this.app.getPackageManager().getLaunchIntentForPackage(ShizukuProvider.MANAGER_APPLICATION_ID);
                    if (launchIntentForPackage != null) {
                        launchIntentForPackage.addFlags(268435456);
                        this.app.startActivity(launchIntentForPackage);
                        z = true;
                    }
                } catch (Throwable th) {
                }
                json(outputStream, "{\"ok\":" + z + "}");
                return;
            }
            if ("/_env/allfiles".equals(str2)) {
                Priv.openAllFilesSettings(this.app);
                json(outputStream, "{\"ok\":true}");
            } else if ("/_env/restart".equals(str2)) {
                new Thread(new Runnable() { // from class: com.ljk.wbmobile.LocalServer.2
                    @Override // java.lang.Runnable
                    public final void run() {
                        LocalServer.this.m0lambda$handleEnv$1$comljkwbmobileLocalServer();
                    }
                }, "wb-engine-restart").start();
                json(outputStream, "{\"ok\":true,\"starting\":true}");
            } else {
                writeAll(outputStream, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            err(outputStream, 500, "ENV_FAIL", safeMsg(e));
        }
    }

    /* renamed from: lambda$handleEnv$1$com-ljk-wbmobile-LocalServer, reason: not valid java name */
    /* synthetic */ void m0lambda$handleEnv$1$comljkwbmobileLocalServer() {
        Engine.stop(this.app);
        String start = Engine.start(this.app);
        if (start != null) {
            useEngine(start);
        }
    }

    static void json(OutputStream outputStream, String str) throws IOException {
        writeAll(outputStream, 200, "application/json; charset=utf-8", str.getBytes(StandardCharsets.UTF_8));
    }

    private void handleDiag(String str, String str2, byte[] bArr, OutputStream outputStream) throws IOException {
        try {
            if (!"/_diag".equals(str2)) {
                writeAll(outputStream, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
                return;
            }
            File file = new File(this.app.getFilesDir(), "diag-events.log");
            if ("GET".equals(str)) {
                json(outputStream, object("path", file.getAbsolutePath(),
                        "log", file.canRead() ? tailOf(file, 6000) : "").toString());
                return;
            }
            if (!"POST".equals(str)) {
                writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                return;
            }
            Integer length = jint(new String(bArr, StandardCharsets.UTF_8), "length");
            if (length != null && length >= 0) appendDiag(file, "Web event length=" + length);
            json(outputStream, "{\"ok\":true}");
        } catch (Exception e) {
            err(outputStream, 500, "DIAG_FAIL", safeMsg(e));
        }
    }

    private synchronized void appendDiag(File file, String str) {
        try {
            if (file.length() > 65536) {
                File file2 = new File(file.getParentFile(), "diag-events.old.log");
                file2.delete();
                file.renameTo(file2);
            }
            String format = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT).format(new Date());
            FileOutputStream fileOutputStream = new FileOutputStream(file, true);
            try {
                fileOutputStream.write((format + " " + str + "\n").getBytes(StandardCharsets.UTF_8));
                fileOutputStream.flush();
                fileOutputStream.close();
            } catch (Throwable th) {
                fileOutputStream.close();
                throw th;
            }
        } catch (Exception e) {
        }
    }

    private static String tailOf(File file, int i) {
        try {
            FileInputStream fileInputStream = new FileInputStream(file);
            try {
                String str = new String(readAll(fileInputStream), StandardCharsets.UTF_8);
                fileInputStream.close();
                return str.length() > i ? str.substring(str.length() - i) : str;
            } catch (Throwable th) {
                fileInputStream.close();
                throw th;
            }
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 把 vscreen 请求 body 归一化成 querystring 片段（k=v&k2=v2）。
     *
     * 支持三种输入：
     * 1) 空 body → 返回空串
     * 2) form-urlencoded（a=1&b=2）→ 原样返回
     * 3) JSON 对象（{"pkg":"com.x"}）→ 逐字段转成 k=v（值做 URL 编码）
     *
     * ★ Flutter 的 postJson 会顺手带一个 `{}` 空 JSON body，第 3 条会得到空串，
     *   正好忽略掉，不会污染参数。
     */
    private static String vscreenBodyToQuery(byte[] bArr) {
        if (bArr == null || bArr.length == 0) {
            return "";
        }
        String text = new String(bArr, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return "";
        }
        if (text.charAt(0) == '{') {
            try {
                org.json.JSONObject obj = new org.json.JSONObject(text);
                StringBuilder sb = new StringBuilder();
                java.util.Iterator<String> it = obj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = obj.opt(k);
                    if (v == null) continue;
                    if (sb.length() > 0) sb.append('&');
                    sb.append(java.net.URLEncoder.encode(k, "UTF-8"))
                      .append('=')
                      .append(java.net.URLEncoder.encode(String.valueOf(v), "UTF-8"));
                }
                return sb.toString();
            } catch (Throwable ignored) {
                // 不是合法 JSON 就当作没有参数，别把原始文本塞给服务端
                return "";
            }
        }
        // 已经是 form-urlencoded，原样用
        return text.contains("=") ? text : "";
    }

    /**
     * 连接器管理接口。
     *
     *   GET  /_connectors              当前状态（不含 secret 明文）
     *   POST /_connectors/save         保存凭证并开关（JSON 请求体）
     *   POST /_connectors/test         直接调飞书接口验证凭证
     *   POST /_connectors/off          关闭连接器
     *
     * ★ 参数一律用 querystring：与 vscreen 同样的坑 —— 别指望它解析 JSON body。
     */
    private void handleConnectors(String str, String str2, String str3, byte[] bArr, OutputStream outputStream) throws IOException {
        try {
            if ("/_connectors".equals(str2) || "/_connectors/status".equals(str2)) {
                json(outputStream, Connector.statusJson());
                return;
            }
            if (!"POST".equals(str)) {
                err(outputStream, 405, "METHOD", "请使用 POST");
                return;
            }
            if ("/_connectors/test".equals(str2)) {
                json(outputStream, Connector.test());
                return;
            }
            if ("/_connectors/openPortal".equals(str2)) {
                // 直接把主人送到飞书开放平台对应页面，省得自己找入口。
                // page=list 应用列表（建应用）· baseinfo 凭证与基础信息 · safe 安全设置
                java.util.Map<String, String> q = parseQuery(str3);
                String page = q.containsKey("page") ? q.get("page") : "list";
                String id = Connector.appId();
                String url;
                if (id.isEmpty() || "list".equals(page)) {
                    url = "https://open.feishu.cn/app";
                } else if ("safe".equals(page)) {
                    url = "https://open.feishu.cn/app/" + id + "/safe";
                } else {
                    url = "https://open.feishu.cn/app/" + id + "/baseinfo";
                }
                Connector.openBrowser(url);
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("ok", true);
                o.put("url", url);
                json(outputStream, o.toString());
                return;
            }
            if ("/_connectors/oauth/start".equals(str2)) {
                // ★ 先验 App ID 再拼 URL。旧版本直接把 sp 里的值塞进 client_id，
                //   一旦被写坏（打码回填、误填 Secret），飞书只会回一句
                //   「client_id 请求不合法」，根本指不到真正出错的地方。
                String prob = Connector.appIdProblem();
                if (!prob.isEmpty()) {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("ok", false);
                    o.put("error", prob);
                    json(outputStream, o.toString());
                    return;
                }
                String url = Connector.oauthStartUrl();
                if (url.isEmpty()) {
                    err(outputStream, 400, "GATEWAY_DOWN", "网关没在监听，先切回 App 再试");
                    return;
                }
                Connector.openBrowser(url);
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("ok", true);
                o.put("url", url);
                o.put("clientIdMask", Connector.appIdMasked());
                o.put("redirectUri", Connector.redirectUri());
                o.put("scope", Connector.scope());
                o.put("hint", "已在浏览器打开授权页；授权完成后会自动跳回本机，回来点「刷新状态」即可");
                json(outputStream, o.toString());
                return;
            }
            if ("/_connectors/oauth/manual".equals(str2)) {
                if (!"POST".equals(str)) {
                    err(outputStream, 405, "METHOD", "请使用 POST");
                    return;
                }
                org.json.JSONObject input = new org.json.JSONObject(new String(bArr, StandardCharsets.UTF_8));
                json(outputStream, Connector.oauthExchange(input.optString("code", ""), input.optString("state", "")));
                return;
            }
            if ("/_connectors/oauth/logout".equals(str2)) {
                Connector.oauthLogout();
                json(outputStream, Connector.statusJson());
                return;
            }
            if ("/_connectors/syncMcp".equals(str2)) {
                // 两件事一起做：写 MCP 配置 + 关掉延迟加载
                // （只写配置不够 —— 工具会进延迟池，模型不知道它们存在）
                org.json.JSONObject r = new org.json.JSONObject();
                r.put("mcp", new org.json.JSONObject(Connector.writeEngineMcpConfig()));
                r.put("defer", new org.json.JSONObject(Connector.disableDeferToolLoading()));
                r.put("needRestart", !Connector.engineHasMcpServer());
                r.put("hint", Connector.engineHasMcpServer()
                        ? "已写入配置。改凭证不用重启引擎，下一条消息就生效"
                        : "首次接入：引擎还没认这个 MCP server，需要重启一次引擎");
                json(outputStream, r.toString());
                return;
            }
            if ("/_connectors/explain".equals(str2)) {
                // 主人把飞书页面上的错误码贴进来，翻译成人话 + 下一步动作
                java.util.Map<String, String> q = parseQuery(str3);
                int c = 0;
                try {
                    c = Integer.parseInt(String.valueOf(q.get("code")).trim());
                } catch (Throwable ignored) {
                }
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("ok", true);
                o.put("code", c);
                o.put("hint", Connector.explainCode(c));
                json(outputStream, o.toString());
                return;
            }
            if ("/_connectors/clear".equals(str2)) {
                Connector.clear();
                json(outputStream, Connector.statusJson());
                return;
            }
            if ("/_connectors/off".equals(str2)) {
                Connector.save(Connector.appId(), Connector.appSecret(), Connector.userToken(), false);
                json(outputStream, Connector.statusJson());
                return;
            }
            if ("/_connectors/save".equals(str2)) {
                if (!"POST".equals(str)) {
                    writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                org.json.JSONObject config = new org.json.JSONObject(new String(bArr, StandardCharsets.UTF_8));
                String appId = config.optString("appId", Connector.appId());
                String secret = config.optString("appSecret", Connector.appSecret());
                String ut = config.optString("userToken", Connector.userToken());
                boolean enable = config.optBoolean("enable", true);
                String redirect = config.optString("redirect", "").trim();
                if (!redirect.isEmpty() && !OAuthState.validRedirect(redirect, OAuthCallbackServer.activePort(), port)) {
                    err(outputStream, 400, "BAD_REDIRECT", "请使用当前回调端口的本机地址");
                    return;
                }
                // 明显填错的别落库：存进去之后每次授权都失败，而且看不出是谁的错。
                // 打码残留不在此拦（save() 内部会当"没改"处理）；空值也不拦（代表不修改）。
                String raw = appId == null ? "" : appId.trim();
                if (!raw.isEmpty() && !Connector.isMaskArtifact(raw)
                        && !Connector.appIdValid(raw)) {
                    org.json.JSONObject o = new org.json.JSONObject(Connector.statusJson());
                    o.put("ok", false);
                    o.put("error", "App ID 格式不对：应以 cli_ 开头、约 16 位小写字母数字，"
                            + "别把 App Secret 填进来。本次没有保存。");
                    json(outputStream, o.toString());
                    return;
                }
                Connector.save(appId, secret, ut, enable);
                if (config.has("scope")) Connector.setScope(config.optString("scope"));
                if (config.has("redirect")) Connector.setRedirect(redirect);
                org.json.JSONObject o = new org.json.JSONObject(Connector.statusJson());
                // ★ 要不要重启引擎？
                //   引擎的 MCP 配置是启动时读一次就永久缓存的 ——
                //   **第一次**把连接器加进引擎时必须重启一次；
                //   但**改凭证不用重启**：工具列表固定、凭证每次调用现读。
                //   这里把判据交给前端，让它只在真需要时才重启引擎。
                boolean registered = Connector.engineHasMcpServer();
                o.put("needRestart", !registered);
                o.put("engineRegistered", registered);
                o.put("hint", registered
                        ? "已保存，下一条消息就生效"
                        : "已保存。首次接入需要重启一次引擎（下面会自动做）");
                json(outputStream, o.toString());
                return;
            }
            err(outputStream, 404, "NO_SUCH_CONNECTOR", "未知连接器接口：" + str2);
        } catch (org.json.JSONException invalid) {
            err(outputStream, 400, "INVALID_JSON", "连接器参数格式无效");
        } catch (Exception failure) {
            err(outputStream, 500, "CONNECTOR_ERROR", "连接器操作失败");
        }
    }

    private static java.util.Map<String, String> parseQuery(String qs) {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        if (qs == null || qs.isEmpty()) return out;
        String s = qs.startsWith("?") ? qs.substring(1) : qs;
        for (String pair : s.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            try {
                if (eq < 0) {
                    out.put(java.net.URLDecoder.decode(pair, "UTF-8"), "");
                } else {
                    out.put(java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                            java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private void handleVScreen(String str, String str2, String str3, byte[] bArr, OutputStream outputStream) throws IOException {
        try {
            if ("/_vscreen".equals(str2)) {
                json(outputStream, VScreen.status(this.app));
                return;
            }
            if ("/_vscreen/start".equals(str2)) {
                if (!"POST".equals(str)) {
                    writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                    return;
                } else {
                    json(outputStream, VScreen.start(this.app));
                    return;
                }
            }
            if (!"/_vscreen/stop".equals(str2)) {
                StringBuilder append = new StringBuilder().append("/vscreen").append(str2.substring("/_vscreen".length()));
                if (str3 == null) {
                    str3 = "";
                }
                // ★ vscreen 服务端只解析 querystring / form-urlencoded，
                //   **完全不解析 JSON body**。本代理原来只拼 querystring、body 一个字节都不转发，
                //   用 body 传参的调用等于参数全丢 → /vscreen/launch 拿不到 pkg/cmp → rc=255 → 白屏。
                //
                //   这里做「参数归一化」：不管调用方用 querystring、form body 还是 JSON body，
                //   一律解析成 k=v 追加到 querystring 上再转发。服务端必然收得到，
                //   也不依赖它是否合并 body 与 query。
                String query = str3 == null ? "" : str3;
                String extra = vscreenBodyToQuery(bArr);
                if (!extra.isEmpty()) {
                    if (query.isEmpty()) {
                        query = "?" + extra;
                    } else {
                        query = query + "&" + extra;
                    }
                }
                String sb = append.append(query).toString();
                String[] strArr = new String[1];
                byte[] call = VScreen.call(this.app, str, sb, strArr, 40000);
                if (call == null) {
                    err(outputStream, 502, "VSCREEN_DOWN", "虚拟屏服务没在跑，先 POST /_vscreen/start");
                    return;
                } else {
                    writeAll(outputStream, 200, strArr[0] == null ? "application/json" : strArr[0], call);
                    return;
                }
            }
            if (!"POST".equals(str)) {
                writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
            } else {
                json(outputStream, VScreen.stop(this.app));
            }
        } catch (Exception e) {
            err(outputStream, 500, "VSCREEN_FAIL", safeMsg(e));
        }
    }

    private void handleAdb(String str, String str2, byte[] bArr, OutputStream outputStream) throws IOException {
        try {
            AdbDaemon adbDaemon = AdbDaemon.get(this.app);
            if ("/_adb".equals(str2) || "/_adb/status".equals(str2)) {
                if (!"GET".equals(str)) {
                    writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                    return;
                } else {
                    json(outputStream, adbDaemon.statusJson());
                    return;
                }
            }
            if (!"POST".equals(str)) {
                writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String str3 = "";
            String str4 = bArr == null ? "" : new String(bArr, StandardCharsets.UTF_8);
            if ("/_adb/pairNotify".equals(str2)) {
                // 把「输入配对码」的输入框挂到通知栏，用户下拉就能直接敲 6 位码
                PairInputService.start(this.app);
                json(outputStream, "{\"ok\":true,\"hint\":\"已挂到通知栏：下拉找到「无线调试 · 输入配对码」，直接在输入框里敲 6 位码\"}");
                return;
            }
            if ("/_adb/pairNotifyCancel".equals(str2)) {
                PairInputService.stop(this.app);
                json(outputStream, "{\"ok\":true}");
                return;
            }
            if ("/_adb/discover".equals(str2)) {
                // 允许调用方指定等待时长：mDNS 回调要几秒，立刻返回一定是空端口
                Integer wait = jint(str4, "waitMs");
                json(outputStream, adbDaemon.discover(wait == null ? 4000 : wait.intValue()));
            } else {
                if ("/_adb/pair".equals(str2)) {
                    String jstr = jstr(str4, "code");
                    Integer jint = jint(str4, "pairingPort");
                    Integer jint2 = jint(str4, "connectPort");
                    if (jstr != null) {
                        str3 = jstr;
                    }
                    json(outputStream, adbDaemon.pair(str3, jint == null ? 0 : jint.intValue(), jint2 != null ? jint2.intValue() : 0));
                } else if ("/_adb/connect".equals(str2)) {
                    Integer jint3 = jint(str4, "connectPort");
                    json(outputStream, adbDaemon.connect(jint3 != null ? jint3.intValue() : 0));
                } else if ("/_adb/identity".equals(str2)) {
                    json(outputStream, adbDaemon.shell("id"));
                } else if ("/_adb/shell".equals(str2)) {
                    String jstr2 = jstr(str4, "command");
                    json(outputStream, jstr2 == null ? "{\"ok\":false,\"error\":\"缺 command\"}" : adbDaemon.shell(jstr2));
                } else if ("/_adb/stop".equals(str2)) {
                    json(outputStream, adbDaemon.stop());
                } else {
                    err(outputStream, 404, "NO_ROUTE", "未知的 /_adb 路由");
                }
                // 连上/断开无线 ADB 会改变特权档位，让下一次 /_env 重新探测；
                // 同时刷新系统提示词文件里的环境段。
                Priv.reset();
                PromptManager.refreshAsync(this.app);
            }
        } catch (Exception e) {
            err(outputStream, 500, "ADB_FAIL", safeMsg(e));
        }
    }

    private void handlePlugins(String str, String str2, byte[] bArr, OutputStream outputStream) throws IOException {
        try {
            if ("/_plugins".equals(str2) || "/_plugins/state".equals(str2)) {
                if (!"GET".equals(str)) {
                    writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                    return;
                } else {
                    json(outputStream, Plugins.stateJson(this.app));
                    return;
                }
            }
            if ("/_plugins/enable".equals(str2)) {
                if (!"POST".equals(str)) {
                    writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                String str3 = bArr == null ? "" : new String(bArr, StandardCharsets.UTF_8);
                String jstr = jstr(str3, "id");
                Boolean jbool = jbool(str3, "on");
                if (jstr == null || jstr.isEmpty() || jbool == null) {
                    err(outputStream, 400, "BAD_INPUT", "需要 id 和 on（true/false）");
                    return;
                } else if (!Plugins.setEnabled(this.app, jstr, jbool.booleanValue())) {
                    err(outputStream, 400, "WRITE_FAIL", "写 settings.json 失败");
                    return;
                } else {
                    json(outputStream, "{\"ok\":true,\"needRestart\":true}");
                    return;
                }
            }
            if ("/_plugins/restart".equals(str2)) {
                if (!"POST".equals(str)) {
                    writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                    return;
                } else {
                    json(outputStream, "{\"ok\":true,\"restarting\":true}");
                    new Thread(new Runnable() { // from class: com.ljk.wbmobile.LocalServer.4
                        @Override // java.lang.Runnable
                        public final void run() {
                            LocalServer.this.m1lambda$handlePlugins$2$comljkwbmobileLocalServer();
                        }
                    }, "plugin-restart").start();
                    return;
                }
            }
            writeAll(outputStream, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            err(outputStream, 500, "PLUGINS_FAIL", safeMsg(e));
        }
    }

    /* renamed from: lambda$handlePlugins$2$com-ljk-wbmobile-LocalServer, reason: not valid java name */
    /* synthetic */ void m1lambda$handlePlugins$2$comljkwbmobileLocalServer() {
        try {
            Engine.stop(this.app);
            Thread.sleep(700L);
            Engine.start(this.app);
        } catch (Throwable th) {
        }
    }

    private void handleSkills(String str, String str2, byte[] bArr, OutputStream outputStream) throws IOException {
        try {
            if ("/_skills".equals(str2)) {
                if (!"GET".equals(str)) {
                    writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                    return;
                } else {
                    json(outputStream, Skills.toJson(this.app, Skills.all(this.app)));
                    return;
                }
            }
            if ("/_skills/toggle".equals(str2)) {
                if (!"POST".equals(str)) {
                    writeAll(outputStream, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                String str3 = bArr == null ? "" : new String(bArr, StandardCharsets.UTF_8);
                String jstr = jstr(str3, "path");
                Boolean jbool = jbool(str3, "on");
                if (jstr == null || jstr.isEmpty() || jbool == null) {
                    err(outputStream, 400, "BAD_INPUT", "需要 path 和 on（true/false）");
                    return;
                }
                String str4 = Skills.toggle(this.app, jstr, jbool.booleanValue());
                if (str4 != null) {
                    err(outputStream, 400, "TOGGLE_FAIL", str4);
                    return;
                } else {
                    json(outputStream, Skills.toJson(this.app, Skills.all(this.app)));
                    return;
                }
            }
            writeAll(outputStream, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            err(outputStream, 500, "SKILLS_FAIL", safeMsg(e));
        }
    }

    private String envJson() {
        // 面板、/ _env 与提示词环境段共用同一份采集结果，保证「显示通道 = 实际执行通道」。
        PromptEnv e = PromptManager.collectEnv(this.app, Engine.memoryEnabled(this.app));
        PromptManager.applyEnvSync(this.app, e);
        boolean z = Engine.healthy() && Engine.ours(Engine.password(this.app));
        return object("port", port, "level", e.level, "levelName", e.levelName, "privName", e.levelName,
                "uid", e.uid, "privUid", e.privUid,
                "mode", e.mode, "canRunEngine", Priv.canRunEngine(e.level), "engineUp", z,
                "engineError", Engine.lastError() == null ? "" : Engine.lastError(),
                "home", e.home, "allFiles", e.allFiles,
                "sdcard", Priv.sdcardOk(app), "shizuku", object("installed", e.shizukuInstalled,
                        "alive", e.shizukuAlive, "granted", e.shizukuGranted,
                        "version", e.shizukuVersion, "uid", e.shizukuUid),
                "adb", object("connected", e.adbConnected, "state", e.adbState),
                "adbConnected", e.adbConnected,
                "vscreen", object("available", e.vscreenAvailable, "running", e.vscreenRunning),
                "cwd", e.cwd,
                "planReady", PlanGate.isProtectionReady(),
                "planError", PlanGate.protectionError(),
                "termux", object("installed", hasPkg("com.termux"), "usable", e.privUid == 0)).toString();
    }

    private boolean hasPkg(String str) {
        try {
            this.app.getPackageManager().getPackageInfo(str, 0);
            return true;
        } catch (Throwable th) {
            return false;
        }
    }

    private void serveStatic(String str, OutputStream outputStream) throws IOException {
        if (str.isEmpty() || "/".equals(str)) {
            str = "/index.html";
        }
        try {
            str = URLDecoder.decode(str, "UTF-8");
        } catch (Exception e) {
        }
        if (str.startsWith("/")) {
            str = str.substring(1);
        }
        if (str.contains("..")) {
            writeAll(outputStream, 403, "text/plain; charset=utf-8", "forbidden".getBytes(StandardCharsets.UTF_8));
            return;
        }
        try {
            byte[] readAll = readAll(this.assets.open("web/" + str));
            if (str.endsWith(".html") || str.endsWith(".htm")) {
                readAll = new String(readAll, StandardCharsets.UTF_8).replace("__BUILD__", this.build).getBytes(StandardCharsets.UTF_8);
            }
            outputStream.write(("HTTP/1.1 200 OK\r\nContent-Type: " + mime(str) + "\r\nContent-Length: " + readAll.length + "\r\nCache-Control: no-store, no-cache, must-revalidate\r\nPragma: no-cache\r\nX-Frame-Options: DENY\r\nContent-Security-Policy: default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob: https:\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            outputStream.write(readAll);
            outputStream.flush();
        } catch (IOException e2) {
            writeAll(outputStream, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String mime(String str) {
        String lowerCase = str.toLowerCase(Locale.ROOT);
        return lowerCase.endsWith(".html") ? "text/html; charset=utf-8" : lowerCase.endsWith(".js") ? "text/javascript; charset=utf-8" : lowerCase.endsWith(".css") ? "text/css; charset=utf-8" : lowerCase.endsWith(".json") ? "application/json; charset=utf-8" : lowerCase.endsWith(".webmanifest") ? "application/manifest+json; charset=utf-8" : lowerCase.endsWith(".svg") ? "image/svg+xml" : lowerCase.endsWith(".png") ? "image/png" : lowerCase.endsWith(".ico") ? "image/x-icon" : "application/octet-stream";
    }

    private File[] memoryRoots() {
        File file = new File(Engine.homeDir(this.app), ".codebuddy");
        return new File[]{new File(file, "projects"), new File(file, "memories")};
    }

    private void handleAttach(GatewayRequest r, InputStream in, OutputStream out) throws IOException {
        if (!"POST".equals(r.method)) throw new GatewayRequest.Invalid(405);
        String input = param(r.query, "name");
        String label = new File(input == null ? "file" : input).getName();
        String name = label.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.isEmpty() || name.equals(".") || name.equals("..")) name = "file";
        if (name.length() > 160) name = name.substring(name.length() - 160);
        try {
            File f = Attachments.store(new File(app.getFilesDir(), "attach"), name, r, in);
            json(out, object("path", f.getAbsolutePath(), "name", name, "label", label, "bytes", f.length()).toString());
        } catch (GatewayRequest.Invalid invalid) {
            throw invalid;
        } catch (IOException failure) {
            err(out, 500, "ATTACH_FAIL", "附件保存失败");
        }
    }

    private synchronized void handleMemory(String str, String str2, byte[] bArr, OutputStream outputStream) throws IOException {
        String param = param(str2, "f");
        int i = 0;
        // 删除：1.5.x 没做，Flutter 线的记忆面板要用；校验与读写同一套规则
        if ("DELETE".equals(str)) {
            if (param == null || !param.endsWith(".md") || param.contains("..")) {
                writeAll(outputStream, 400, "text/plain; charset=utf-8", "wb: 文件名不合法".getBytes(StandardCharsets.UTF_8));
                return;
            }
            File target = resolveMemory(param);
            if (target == null) {
                writeAll(outputStream, 400, "text/plain; charset=utf-8", "wb: 路径越界".getBytes(StandardCharsets.UTF_8));
                return;
            }
            boolean ok = !target.exists() || target.delete();
            if (!ok || target.exists()) {
                // 删除失败必须返回错误，不能 HTTP 200 里带 ok=false 骗前端
                writeAll(outputStream, 500, "application/json; charset=utf-8",
                        "{\"ok\":false,\"error\":\"删除失败\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            writeAll(outputStream, 200, "application/json; charset=utf-8",
                    "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("POST".equals(str)) {
            if (param == null || !param.endsWith(".md") || param.contains("..")) {
                writeAll(outputStream, 400, "text/plain; charset=utf-8", "wb: 文件名不合法".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (bArr != null && bArr.length > MEM_MAX_BYTES) {
                writeAll(outputStream, 413, "text/plain; charset=utf-8", "wb: 内容超过 64KB".getBytes(StandardCharsets.UTF_8));
                return;
            }
            File resolveMemory = resolveMemory(param);
            if (resolveMemory == null) {
                writeAll(outputStream, 400, "text/plain; charset=utf-8", "wb: 路径越界".getBytes(StandardCharsets.UTF_8));
                return;
            }
            // 同名覆盖必须由调用方显式确认（overwrite=1），避免误写/读失败后空写把原文件冲掉
            if (resolveMemory.isFile() && !"1".equals(param(str2, "overwrite"))) {
                writeAll(outputStream, 409, "application/json; charset=utf-8",
                        "{\"ok\":false,\"error\":\"同名文件已存在，需显式确认覆盖\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            try {
                File parentFile = resolveMemory.getParentFile();
                if (parentFile != null && !parentFile.exists() && !parentFile.mkdirs()) {
                    throw new IOException("建目录失败");
                }
                if (bArr == null) {
                    bArr = new byte[0];
                }
                MemoryFiles.write(resolveMemory, bArr, "1".equals(param(str2, "overwrite")));
                writeAll(outputStream, 200, "application/json; charset=utf-8", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                return;
            } catch (Throwable th) {
                writeAll(outputStream, 500, "text/plain; charset=utf-8", ("wb: 写入失败 " + th).getBytes(StandardCharsets.UTF_8));
                return;
            }
        }
        if (param != null) {
            File resolveMemory2 = resolveMemory(param);
            if (resolveMemory2 == null || !resolveMemory2.isFile()) {
                writeAll(outputStream, 404, "text/plain; charset=utf-8", "wb: 没有这个记忆文件".getBytes(StandardCharsets.UTF_8));
                return;
            }
            // 超过 64KB 明确报错，不能静默截断前半段（截断后一保存就把原文件写没了）
            if (resolveMemory2.length() > MEM_MAX_BYTES) {
                writeAll(outputStream, 413, "text/plain; charset=utf-8", "wb: 文件超过 64KB，请用文件工具查看".getBytes(StandardCharsets.UTF_8));
                return;
            }
            int min = (int) resolveMemory2.length();
            byte[] bArr2 = new byte[min];
            try (FileInputStream input = new FileInputStream(resolveMemory2)) {
                while (i < min) {
                    int n = input.read(bArr2, i, min - i);
                    if (n <= 0) break;
                    i += n;
                }
                if (i != min || input.read() != -1) {
                    writeAll(outputStream, 409, "text/plain; charset=utf-8",
                            "文件在读取时已修改，请重新打开".getBytes(StandardCharsets.UTF_8));
                    return;
                }
            }
            writeAll(outputStream, 200, "text/markdown; charset=utf-8", bArr2);
            return;
        }
        org.json.JSONArray entries = new org.json.JSONArray();
        File[] roots = memoryRoots();
        File[] projects = roots[0].listFiles();
        if (projects != null) {
            Arrays.sort(projects, FILE_NAME_ORDER);
            for (File project : projects) {
                appendMemFiles(entries, new File(project, "memory"), "project/" + project.getName());
            }
        }
        appendMemFiles(entries, new File(roots[1], "global"), "global");
        json(outputStream, entries.toString());
    }

    private static void appendMemFiles(org.json.JSONArray entries, File dir, String scope) {
        File[] files = dir.listFiles();
        if (files == null) return;
        Arrays.sort(files, FILE_NAME_ORDER);
        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(".md")) {
                entries.put(object("f", scope + "/" + f.getName(), "scope", scope,
                        "name", f.getName(), "bytes", f.length(), "mtime", f.lastModified()));
            }
        }
    }

    private File resolveMemory(String name) {
        if (!name.endsWith(".md") || name.contains("..") || name.contains("\\")) return null;
        String[] parts = name.split("/", -1);
        File[] roots = memoryRoots();
        File dir;
        if (parts.length == 2 && "global".equals(parts[0])) {
            dir = new File(roots[1], "global");
        } else if (parts.length == 3 && "project".equals(parts[0]) && !parts[1].isEmpty()
                && !".".equals(parts[1])) {
            dir = new File(new File(roots[0], parts[1]), "memory");
        } else {
            return null;
        }
        try {
            File result = new File(dir, parts[parts.length - 1]);
            return result.getCanonicalFile().equals(result.getAbsoluteFile()) ? result : null;
        } catch (IOException invalid) {
            return null;
        }
    }

    /**
     * 经验记忆执行结果回报（Agent 按经验步骤执行完后调用；仅本地特权令牌 WB_PRIV_TOKEN 可访问）。
     * 例：curl -s -X POST -H "x-wb-token: $WB_PRIV_TOKEN" "http://127.0.0.1:$WB_PRIV_PORT/_exp_report?id=m_xxx&ok=1"
     * ok=1 记验证成功（连续失败清零）；ok=0 记连续失败 +1，连续 3 次自动停用并留复核提示。
     */
    private void handleExpReport(String method, String query, byte[] body, OutputStream out) throws IOException {
        try {
            if (!"POST".equals(method)) {
                writeAll(out, 405, "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String all = query == null ? "" : query;
            String id = param(all, "id");
            String result = param(all, "ok");
            if (body != null && body.length > 0) {
                String b = new String(body, StandardCharsets.UTF_8).trim();
                if (b.startsWith("{")) {
                    org.json.JSONObject input = new org.json.JSONObject(b);
                    id = input.optString("id", id);
                    result = input.optString("ok", result);
                } else if (b.contains("=")) {
                    all = all + "&" + b;
                    id = param(all, "id");
                    result = param(all, "ok");
                }
            }
            boolean success = "1".equals(result) || "true".equalsIgnoreCase(result);
            if (id == null || id.isEmpty() || (!success && !"0".equals(result) && !"false".equalsIgnoreCase(result))) {
                err(out, 400, "EXP_REPORT", "必须提供经验编号和明确的执行结果");
                return;
            }
            org.json.JSONObject args = WbAcpClient.get().claimExperience(id, success);
            if (args == null) {
                err(out, 409, "EXP_REPORT", "本轮未引用该经验、已结束或已回报");
                return;
            }
            json(out, MemoryStore.handle(this.app, "verifyExp", args.toString()));
        } catch (Throwable th) {
            err(out, 500, "EXP_REPORT", "回报失败");
        }
    }

    private static String param(String str, String str2) {
        if (str == null || str.isEmpty()) {
            return null;
        }
        if (str.startsWith("?")) {
            str = str.substring(1);
        }
        for (String str3 : str.split("&")) {
            int indexOf = str3.indexOf(61);
            if (indexOf > 0 && str2.equals(str3.substring(0, indexOf))) {
                try { return URLDecoder.decode(str3.substring(indexOf + 1), "UTF-8"); }
                catch (Exception invalid) { return null; }
            }
        }
        return null;
    }

    private static void writeAll(File file, byte[] bArr) throws IOException {
        FileOutputStream fileOutputStream = new FileOutputStream(file);
        try {
            fileOutputStream.write(bArr);
            fileOutputStream.close();
        } catch (Throwable th) {
            try {
                fileOutputStream.close();
            } catch (Throwable th2) {
                th.addSuppressed(th2);
            }
            throw th;
        }
    }

    private void handleExec(String str, byte[] bArr, OutputStream outputStream) throws IOException {
        int i;
        boolean z = false;
        if (!"POST".equals(str)) {
            writeAll(outputStream, 405, "text/plain; charset=utf-8", "wb: 只接受 POST".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String trim = bArr != null ? new String(bArr, StandardCharsets.UTF_8).trim() : "";
        if (trim.isEmpty()) {
            writeAll(outputStream, 400, "text/plain; charset=utf-8", "wb: 脚本为空".getBytes(StandardCharsets.UTF_8));
            return;
        }
        final ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
        try {
            final Process execShell = Priv.execShell(this.app, "{ " + trim + "\n} 2>&1");
            Thread thread = new Thread(new Runnable() { // from class: com.ljk.wbmobile.LocalServer.0
                @Override // java.lang.Runnable
                public final void run() {
                    LocalServer.lambda$handleExec$5(execShell, byteArrayOutputStream);
                }
            }, "wb-exec-read");
            thread.setDaemon(true);
            thread.start();
            try {
                thread.join(120000L);
                z = true;
            } catch (InterruptedException e) {
            }
            if (!z) {
                try {
                    execShell.destroy();
                } catch (Throwable th) {
                }
            }
            try {
                i = execShell.exitValue();
            } catch (Throwable th2) {
                i = 124;
            }
        } catch (Throwable th3) {
            byteArrayOutputStream.write(("wb: 执行失败：" + th3).getBytes(StandardCharsets.UTF_8));
            i = 126;
        }
        writeAll(outputStream, 200, "text/plain; charset=utf-8", byteArrayOutputStream.toByteArray(), "x-wb-code: " + i + "\r\n");
    }

    static /* synthetic */ void lambda$handleExec$5(Process process, ByteArrayOutputStream byteArrayOutputStream) {
        try {
            InputStream inputStream = process.getInputStream();
            byte[] bArr = new byte[8192];
            while (true) {
                int read = inputStream.read(bArr);
                if (read > 0) {
                    byteArrayOutputStream.write(bArr, 0, read);
                } else {
                    return;
                }
            }
        } catch (Throwable th) {
        }
    }

    static void writeAll(OutputStream outputStream, int i, String str, byte[] bArr) throws IOException {
        writeAll(outputStream, i, str, bArr, "");
    }

    static void writeAll(OutputStream outputStream, int i, String str, byte[] bArr, String str2) throws IOException {
        outputStream.write(("HTTP/1.1 " + i + " " + reason(i) + "\r\n" + str2 + "Content-Type: " + str + "\r\nContent-Length: " + bArr.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        outputStream.write(bArr);
        outputStream.flush();
    }

    static void err(OutputStream outputStream, int i, String str, String str2) throws IOException {
        writeAll(outputStream, i, "application/json; charset=utf-8",
                object("error", object("code", str, "message", str2)).toString().getBytes(StandardCharsets.UTF_8));
    }

    static String reason(int i) {
        switch (i) {
            case 200:
                return "OK";
            case 201:
                return "Created";
            case 202:
                return "Accepted";
            case 204:
                return "No Content";
            case 301:
                return "Moved Permanently";
            case 302:
                return "Found";
            case 304:
                return "Not Modified";
            case 400:
                return "Bad Request";
            case 401:
                return "Unauthorized";
            case 403:
                return "Forbidden";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            case 409:
                return "Conflict";
            case 413: return "Payload Too Large";
            case 431: return "Request Header Fields Too Large";
            case 429:
                return "Too Many Requests";
            case 500:
                return "Internal Server Error";
            case 502:
                return "Bad Gateway";
            case 503:
                return "Service Unavailable";
            default:
                return "Status";
        }
    }

    static byte[] readAll(InputStream inputStream) throws IOException {
        ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream(8192);
        byte[] bArr = new byte[8192];
        while (true) {
            int read = inputStream.read(bArr);
            if (read > 0) {
                byteArrayOutputStream.write(bArr, 0, read);
            } else {
                inputStream.close();
                return byteArrayOutputStream.toByteArray();
            }
        }
    }

    static org.json.JSONObject object(Object... entries) {
        org.json.JSONObject result = new org.json.JSONObject();
        try {
            for (int i = 0; i < entries.length; i += 2) result.put((String) entries[i], entries[i + 1]);
            return result;
        } catch (org.json.JSONException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    private static Object field(String text, String name) {
        try { return new org.json.JSONObject(text).opt(name); }
        catch (Exception invalid) { return null; }
    }

    private static String jstr(String text, String name) {
        Object value = field(text, name);
        return value instanceof String ? (String) value : null;
    }

    private static Integer jint(String text, String name) {
        Object value = field(text, name);
        return value instanceof Integer ? (Integer) value : null;
    }

    private static Boolean jbool(String text, String name) {
        Object value = field(text, name);
        return value instanceof Boolean ? (Boolean) value : null;
    }

    static String esc(String value) {
        String quoted = org.json.JSONObject.quote(value == null ? "" : value);
        return quoted.substring(1, quoted.length() - 1);
    }

    private static String safeMsg(Exception exc) {
        String message = exc.getMessage();
        return message == null ? exc.getClass().getSimpleName() : message;
    }
}
