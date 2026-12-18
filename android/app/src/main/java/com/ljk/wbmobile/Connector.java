package com.ljk.wbmobile;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 连接器（Connector）管理。
 *
 * 目前只有飞书一个连接器，机制是 **MCP**：
 *   1) 把 assets/mcp/feishu-mcp.mjs 释放到 files/mcp/
 *   2) 用 App 自带的 libnode.so 当 node 可执行文件去跑它（stdio）
 *   3) 建会话时把这段配置塞进 ACP 的 mcpServers，引擎就会拉起子进程并注册工具
 *
 * 为什么用 MCP 而不是在 Java 层直接调飞书 API：
 *   AI 需要知道"有哪些工具、参数是什么"，MCP 的 tools/list 就是干这个的；
 *   直接调 API 的话模型无从得知能力边界，只能瞎猜。
 */
final class Connector {

    private static final String PREF = "connectors";
    private static final String K_ENABLED = "feishu_enabled";
    private static final String K_APP_ID = "feishu_app_id";
    private static final String K_SECRET = "feishu_app_secret";
    private static final String K_USER_TOKEN = "feishu_user_token";
    private static final String K_SCOPE = "feishu_scope";
    private static final String K_REDIRECT = "feishu_redirect";
    private static final String K_LAST_ERR = "feishu_last_oauth_error";
    private static final String K_LAST_ERR_AT = "feishu_last_oauth_error_at";

    /**
     * 默认申请的权限。
     *
     * <p>只放"用户身份能授权"的权限。原先这里还带着
     * {@code im:message:send_as_bot} —— 那是应用（机器人）权限，不走用户授权，
     * 混进用户 scope 会让飞书在授权页直接报"应用未申请该权限"。
     *
     * <p>2026-11-16：主人已在开放平台开通写权限，docx / wiki / bitable
     * 三个 readonly 换成读写版（飞书的读写 scope 已包含读，不必再叠 readonly）。
     * ★ 这三个值必须与开放平台「权限管理 → 已开通」的标识一字不差，
     * 多一个或错一个，授权页就报 20068「应用未申请该权限」。
     */
    private static final String DEFAULT_SCOPE =
            "im:message im:chat:readonly docx:document "
                    + "wiki:wiki bitable:app";

    private static final String ASSET = "mcp/feishu-mcp.cjs";
    private static final String MJS = "feishu-mcp.cjs";

    private static Context appCtx;

    private Connector() {
    }

    static void init(Context context) {
        appCtx = context.getApplicationContext();
        McpHttp.init(appCtx);
        try {
            ensureMjs();
        } catch (Throwable th) {
            GwLog.i("connector ensureMjs failed: " + th);
        }
    }

    /**
     * 网关起来之后调一次：把配置刷进引擎 + 关掉工具延迟加载。
     *
     * 为什么每次启动都要做：配置写在引擎的 USER 文件里，而端口是每次启动
     * 重新分配的（3847~3851），旧配置里的 url 可能指向一个已经不用的端口。
     * 另外主人升级安装包后，引擎的 settings.json 可能被重置。
     */
    /**
     * 连接器状态里带一个「引擎是否已经注册过这个 MCP server」的标记。
     *
     * ★ 这是「要不要重启引擎」的唯一判据。
     *
     *   引擎的 MCP 配置是**进程启动时读一次**就永久缓存的
     *   （McpConfigManager.scopeDataCache 没有 TTL，session/new 走的是另一个
     *   DYNAMIC scope、不重读文件）—— 所以**第一次**把连接器加进引擎时，
     *   必须让引擎重启一次才能看到 .mcp.json。
     *
     *   但**改凭证根本不需要重启**：
     *     · 工具列表是固定的 16 个 feishu_*，不随凭证变化；
     *     · 凭证在 McpHttp 里是**每次调用现读**的
     *       （Connector.userToken() / appId() / appSecret() 直读 SharedPreferences，
     *        tenant token 缓存还带 key 校验，换了凭证会自动失效重取）；
     *     · 引擎每轮请求都会重新 listTools（SDK 层 cacheToolsList 默认 false）。
     *   所以改了 App ID / Secret / scope / 授权后，**下一条消息立刻生效**。
     *
     * @return 引擎是否已经注册过（true = 不用重启）
     */
    static boolean engineHasMcpServer() {
        try {
            return McpHttp.hitCount() > 0;
        } catch (Throwable th) {
            return false;
        }
    }

    static void onGatewayReady() {
        try {
            if (!enabled() || !ready()) return;
            if (LocalServer.currentPort() <= 0) return;
            writeEngineMcpConfig();
            disableDeferToolLoading();
            GwLog.i("connector synced on gateway ready");
        } catch (Throwable th) {
            GwLog.i("connector onGatewayReady failed: " + th);
        }
    }

    private static Secrets secrets() { return new Secrets(appCtx, PREF); }

    static SharedPreferences sp() {
        return appCtx.getSharedPreferences(PREF, 0);
    }

    // ------------------------------------------------------------- 文件释放

    static File mcpDir() {
        File d = new File(appCtx.getFilesDir(), "mcp");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static File mjsFile() {
        return new File(mcpDir(), MJS);
    }

    /** libnode.so 就是 node 可执行文件（引擎自己也是这么跑的） */
    static String nodePath() {
        return new File(appCtx.getApplicationInfo().nativeLibraryDir, "libnode.so").getAbsolutePath();
    }

    static String mjsPath() {
        return mjsFile().getAbsolutePath();
    }

    /** assets 里的 mjs 与磁盘副本大小不同就覆盖（改了脚本升级包后自动生效） */
    static void ensureMjs() throws Exception {
        byte[] asset = readAsset();
        File f = mjsFile();
        if (f.exists() && f.length() == asset.length) return;
        OutputStream os = new FileOutputStream(f);
        os.write(asset);
        os.flush();
        os.close();
        GwLog.i("connector mjs released, " + asset.length + " bytes");
    }

    private static byte[] readAsset() throws Exception {
        InputStream is = appCtx.getAssets().open(ASSET);
        ByteArrayOutputStream bos = new ByteArrayOutputStream(65536);
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        return bos.toByteArray();
    }

    // ------------------------------------------------------------- 配置读写

    static boolean enabled() {
        return sp().getBoolean(K_ENABLED, false);
    }

    static String appId() {
        return secrets().read(K_APP_ID);
    }

    static String appSecret() {
        return secrets().read(K_SECRET);
    }

    static String userToken() {
        return secrets().read(K_USER_TOKEN);
    }

    /** 旧版默认只读 scope（11-16 之前）—— 命中就自动迁移到读写版 */
    private static final String OLD_DEFAULT_SCOPE =
            "im:message im:chat:readonly docx:document:readonly "
                    + "wiki:wiki:readonly bitable:app:readonly";

    /** 本次授权申请的 scope（可在面板里改，默认最小集） */
    static String scope() {
        String s = sp().getString(K_SCOPE, "");
        if (s == null || s.trim().isEmpty()) return DEFAULT_SCOPE;
        String t = s.trim();
        // ★ 升级迁移：旧版把只读 scope 存进了 SharedPreferences，若不处理，
        //   主人升级后直接点授权会继续申请旧权限，写工具全部 99991400。
        //   只认"精确等于旧默认值"这一种情况，主人手动填的自定义 scope 一律不动。
        if (OLD_DEFAULT_SCOPE.equals(t)) {
            sp().edit().putString(K_SCOPE, "").commit();
            return DEFAULT_SCOPE;
        }
        return t;
    }

    static void setScope(String s) {
        sp().edit().putString(K_SCOPE, s == null ? "" : s.trim()).commit();
    }

    static synchronized void save(String appId, String secret, String userToken, boolean enable) {
        String id = appId == null ? "" : appId.trim();
        String sc = secret == null ? "" : secret.trim();
        String ut = userToken == null ? "" : userToken.trim();

        // ★ 打码回显保护（client_id 请求不合法的元凶）
        //   面板上的 App ID 是打码显示的（cli_ab…wxyz）。旧版本把这段打码串回填进
        //   输入框，用户不改直接点保存，真实 App ID 就被替换成了带省略号的假值；
        //   之后 OAuth 把 client_id=cli_ab…wxyz 发给飞书，飞书只能回一句
        //   「client_id 请求不合法」。
        //   这里把打码残留一律当作"用户没改"：有原值就沿用；原值本身已是打码残留
        //   （说明早被写坏了）就存空，逼用户重新填一次真值。
        if (id.isEmpty() || isMaskArtifact(id)) id = isMaskArtifact(appId()) ? "" : appId();
        if (isMaskArtifact(sc)) sc = isMaskArtifact(appSecret()) ? "" : appSecret();
        if (isMaskArtifact(ut)) ut = isMaskArtifact(userToken()) ? "" : userToken();

        // 空值同样当"没改"处理：App Secret 从不回显，用户只想改 App ID 时没法
        // 重填 Secret，若按空串落库就会把手里的 Secret 悄悄抹掉，之后所有接口 401。
        if (sc.isEmpty()) sc = appSecret();
        if (ut.isEmpty()) ut = userToken();

        if (!id.equals(appId()) || !sc.equals(appSecret()) || !enable) OAUTH.clear();
        SharedPreferences.Editor edit = sp().edit();
        Secrets vault = secrets();
        vault.put(edit, K_APP_ID, id);
        vault.put(edit, K_SECRET, sc);
        vault.put(edit, K_USER_TOKEN, ut);
        if (!edit.putBoolean(K_ENABLED, enable).commit()) throw new IllegalStateException("连接器配置保存失败");
        // 顺手把 MCP 配置刷进引擎（新建会话才生效）
        try {
            if (enable) {
                writeEngineMcpConfig();
                disableDeferToolLoading();
            }
        } catch (Throwable th) {
            GwLog.i("save->writeEngineMcpConfig failed: " + th);
        }
    }

    /** 配置是否够用（有 App ID 与 Secret 才算可用） */
    static boolean ready() {
        return !appId().isEmpty() && !appSecret().isEmpty();
    }

    // --------------------------------------------------------- mcpServers

    /**
     * 组装 ACP session/new 的 mcpServers 数组。
     *
     * 未启用 / 未配置时返回空数组 —— 引擎行为与之前完全一致。
     */
    static JSONArray mcpServersJson() {
        JSONArray arr = new JSONArray();
        try {
            if (!enabled() || !ready() || !LocalServer.localEngine()) return arr;
            int port = LocalServer.currentPort();
            if (port <= 0) {
                GwLog.i("connector: gateway not listening, skip mcp");
                return arr;
            }

            // ★★ 必须是 http 传输，不能传 stdio 的 command/args：
            //   引擎 ACP 握手声明 mcpCapabilities:{http:true,sse:true}（没有 stdio），
            //   它内部 convertAcpMcpServersToDynamic() 里 stdio 分支还要求 env 是
            //   数组 [{name,value}]。实测即使按数组传，session/new 也成功但子进程
            //   根本不启动，模型列出的工具里没有任何 feishu_*。
            //   改成 http 后由引擎主动 POST 到 http://127.0.0.1:<port>/mcp。
            JSONObject srv = new JSONObject();
            srv.put("name", "feishu");
            srv.put("type", "http");
            srv.put("url", "http://127.0.0.1:" + port + "/mcp");
            srv.put("headers", new JSONArray().put(new JSONObject()
                    .put("name", "x-wb-token").put("value", LocalServer.keys().mcp)));
            arr.put(srv);

            GwLog.i("connector mcp server: http://127.0.0.1:" + port + "/mcp");
        } catch (Throwable th) {
            GwLog.i("connector mcpServers failed: " + th);
        }
        return arr;
    }

    // --------------------------------------------------------------- 状态

    static String statusJson() {
        JSONObject root = new JSONObject();
        try {
            JSONObject f = new JSONObject();
            f.put("enabled", enabled());
            f.put("ready", ready());
            f.put("appId", mask(appId()));
            // 面板专用：打码值与"能不能用"分开给。appId 只用于展示，
            // 前端绝对不能拿它回填输入框（回填过就写坏过，见 save() 注释）。
            f.put("appIdMask", mask(appId()));
            f.put("appIdValid", appIdValid(appId()));
            f.put("appIdProblem", appIdProblem());
            f.put("scope", scope());
            f.put("redirectUri", redirectUri());
            f.put("lastOauthError", lastOauthError());
            // 引擎是否已经注册过这个 MCP server —— 决定「要不要重启引擎」
            f.put("engineRegistered", engineHasMcpServer());
            f.put("hasSecret", !appSecret().isEmpty());
            f.put("identity", userToken().isEmpty() ? "tenant" : "user");
            f.put("userName", sp().getString("feishu_user_name", ""));
            f.put("userTokenAt", sp().getLong("feishu_user_token_at", 0L));
            f.put("mcpUrl", LocalServer.currentPort() > 0
                    ? "http://127.0.0.1:" + LocalServer.currentPort() + "/mcp" : "");
            f.put("mjs", mjsPath());
            f.put("mjsExists", mjsFile().exists());
            f.put("node", nodePath());
            f.put("tools", 16);
            // 引擎到底有没有来请求过 MCP 端点 —— 排障的关键指标
            try {
                f.put("mcpDiag", new JSONObject(McpHttp.diagJson()));
            } catch (Throwable ignored) {
            }
            root.put("ok", true);
            root.put("feishu", f);
        } catch (Throwable th) {
            try {
                root.put("ok", false);
                root.put("error", String.valueOf(th));
            } catch (Throwable ignored) {
            }
        }
        return root.toString();
    }

    private static String mask(String s) {
        if (s == null || s.isEmpty()) return "";
        if (s.length() <= 8) return s.charAt(0) + "***";
        return s.substring(0, 6) + "…" + s.substring(s.length() - 4);
    }

    /**
     * 飞书 App ID 的形状：cli_ + 约 16 位小写字母数字（如 cli_a5ca35a685b0x26e）。
     *
     * <p>不校验它真实存在（那得联网），只挡明显填错的情况 —— 让错误在点授权那一瞬间
     * 就说清楚，而不是把脏值拼进 URL，让飞书回一句含糊的「client_id 请求不合法」。
     */
    static boolean appIdValid(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (!t.startsWith("cli_") || t.length() < 12 || t.length() > 40) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') continue;
            return false;
        }
        return true;
    }

    /** App ID 的问题描述，空串表示没问题（面板展示与授权前置检查共用） */
    static String appIdProblem() {
        String id = appId();
        if (id.isEmpty()) {
            return "还没填 App ID：飞书开放平台 → 凭证与基础信息 → 复制 cli_ 开头那串";
        }
        if (isMaskArtifact(id)) {
            return "App ID 是打码残留（" + id + "），已被旧版本写坏，请整串重新填一次";
        }
        if (!id.startsWith("cli_")) {
            return "App ID 应以 cli_ 开头；现在这串更像 App Secret（" + mask(id) + "）";
        }
        if (!appIdValid(id)) {
            return "App ID 含非法字符或长度不对，正确形状是 cli_ 加约 16 位小写字母数字";
        }
        return "";
    }

    /** 判断是不是"打码回显值"而不是真凭证（cli_ab…wxyz / a*** / xxx...yyy） */
    static boolean isMaskArtifact(String s) {
        if (s == null || s.isEmpty()) return false;
        return s.indexOf('…') >= 0
                || s.indexOf('\u2026') >= 0
                || s.contains("***")
                || s.contains("...");
    }

    // --------------------------------------------------------------- 测试

    /**
     * 直接调飞书接口验证凭证（不经过 MCP，面板上点「测试」用）。
     * 同步阻塞，调用方需在工作线程执行。
     */
    static String test() {
        JSONObject out = new JSONObject();
        try {
            if (!ready()) {
                out.put("ok", false);
                out.put("error", "还没填 App ID / App Secret");
                return out.toString();
            }
            // 1) 换 tenant_access_token
            JSONObject body = new JSONObject();
            body.put("app_id", appId());
            body.put("app_secret", appSecret());
            JSONObject r1 = postJson("https://open.feishu.cn/open-apis/auth/v3/tenant_access_token/internal",
                    body.toString(), null);
            int code = r1.optInt("code", -1);
            if (code != 0) {
                out.put("ok", false);
                out.put("error", "凭证无效：code=" + code + " " + r1.optString("msg"));
                return out.toString();
            }
            String token = r1.optString("tenant_access_token", "");

            // 2) 拉一次群列表，确认 IM 权限已开
            JSONObject r2 = getJson("https://open.feishu.cn/open-apis/im/v1/chats?page_size=20", token);
            int c2 = r2.optInt("code", -1);
            JSONObject data = r2.optJSONObject("data");
            int chats = 0;
            if (data != null) {
                JSONArray items = data.optJSONArray("items");
                chats = items == null ? 0 : items.length();
            }
            out.put("ok", true);
            out.put("identity", "tenant_access_token");
            out.put("chats", chats);
            if (c2 != 0) {
                out.put("warn", "token 正常，但读取群列表失败（code=" + c2 + " " + r2.optString("msg")
                        + "）。请在开放平台给应用开 im:chat:readonly 权限并发布版本");
            }
            return out.toString();
        } catch (Throwable th) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(th));
            } catch (Throwable ignored) {
            }
            return out.toString();
        }
    }

    // ==================================================== 写引擎的 MCP 配置

    /**
     * 把飞书 MCP 配置写进引擎自己的配置文件。
     *
     * <h3>为什么不能只靠 ACP 的 mcpServers 参数</h3>
     * 实测（alpha55/56）三条路都不通，模型列出的工具里始终没有 {@code feishu_*}：
     *   · stdio（command + args）：引擎 ACP 只声明 http/sse 能力，且它内部
     *     convertAcpMcpServersToDynamic 对 stdio 要求 env 是数组；即便按数组传，
     *     session/new 成功但子进程压根不启动；
     *   · http（type + url）：会话建得起来，但工具没注册；
     *   · 项目级 {@code <cwd>/.mcp.json}：写进 /sdcard/.mcp.json 也不生效 ——
     *     项目级 MCP 属于不可信来源，引擎要用户「批准」才加载，而 ACP 没有批准 UI。
     *
     * 所以走 **USER 级配置文件**：引擎启动时会读它，不经过任何批准流程。
     * 候选路径来自引擎的 getMcpCandidatePaths(RG.USER)：
     *   getHomeDir()/<Ow>、getHomeDir()/<wX>、getMcpHomeBaseDir()/<ps>
     * 常量名被混淆了，所以把常见组合都写一遍（引擎取第一个存在的文件）。
     *
     * ★ 改了配置必须重启引擎进程才生效（配置有 scopeDataCache 缓存）。
     */
    static String writeEngineMcpConfig() {
        JSONObject out = new JSONObject();
        JSONArray written = new JSONArray();
        try {
            if (!enabled() || !ready()) {
                out.put("ok", false);
                out.put("error", "连接器未启用或没填凭证");
                return out.toString();
            }
            int port = LocalServer.currentPort();
            if (port <= 0) {
                out.put("ok", false);
                out.put("error", "网关没在监听");
                return out.toString();
            }
            JSONObject server = new JSONObject();
            server.put("type", "http");
            server.put("url", "http://127.0.0.1:" + port + "/mcp");
            server.put("headers", new JSONObject().put("x-wb-token", "${WB_MCP_TOKEN}"));
            JSONObject root = new JSONObject();
            root.put("mcpServers", new JSONObject().put("feishu", server));
            String text = root.toString(2);

            // ★ 必须是引擎真实的 HOME：Engine.homeDir() = files/home（老机上可能是 home2）。
            //   一开始写成 getFilesDir() 了，配置落到 files/.codebuddy/，引擎根本读不到。
            File home = Engine.homeDir(appCtx);
            if (home == null || !home.exists()) home = new File(appCtx.getFilesDir(), "home");
            File dotCb = new File(home, ".codebuddy");
            File mcpHome = new File(home, "mcp");
            if (!dotCb.exists()) dotCb.mkdirs();

            File[] targets = new File[]{
                    new File(dotCb, ".mcp.json"),
                    new File(dotCb, "mcp.json"),
                    new File(home, ".mcp.json"),
                    new File(home, "mcp.json"),
                    new File(mcpHome, "feishu.json"),
            };
            for (File f : targets) {
                try {
                    File parent = f.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    FileOutputStream os = new FileOutputStream(f);
                    os.write(text.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    os.close();
                    written.put(f.getAbsolutePath());
                } catch (Throwable th) {
                    GwLog.i("write mcp config failed " + f + ": " + th);
                }
            }
            GwLog.i("connector mcp config written: " + written);
            out.put("ok", true);
            out.put("written", written);
            out.put("needRestart", true);
            return out.toString();
        } catch (Throwable th) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(th));
            } catch (Throwable ignored) {
            }
            return out.toString();
        }
    }

    /**
     * 关掉引擎的「延迟加载工具」策略，让 MCP 工具直接进模型可见的工具表。
     *
     * <h3>为什么必须这么做</h3>
     * 实测：MCP 连上、tools/list 也拉到了全部工具，但模型列出的工具里没有
     * {@code feishu_*}。用 ToolSearch 搜 "feishu" 才找到，名字是
     * {@code mcp__feishu__feishu_send_message} 这种。也就是说工具被放进了
     * **延迟加载池**：模型不知道它们存在，自然不会主动去搜、更不会用。
     * 试过 mcpServers 里传 {@code _meta.defer_loading=false} 无效 ——
     * 引擎那段逻辑要求同时有 {@code _meta.serverName} 才认，而且最终还会被
     * 全局开关覆盖。
     *
     * 全局开关在引擎的 deferToolConfigService 里，优先级：
     *   process.env[混淆名] → settings.json 的 "deferToolLoading" → 产品配置
     * 这里改 settings.json（App 对 files/home 有写权限）。
     *
     * ★ settings.json 是引擎自己生成的，所以只做「读 → 加一个字段 → 写回」，
     *   解析失败就原样跳过，绝不覆盖成空文件。
     */
    static String disableDeferToolLoading() {
        JSONObject out = new JSONObject();
        try {
            File home = Engine.homeDir(appCtx);
            File f = new File(new File(home, ".codebuddy"), "settings.json");
            if (!f.exists()) {
                out.put("ok", false);
                out.put("error", "引擎 settings.json 不存在（引擎还没起过？）");
                return out.toString();
            }
            String raw = readFile(f);
            if (raw == null || raw.trim().isEmpty()) {
                out.put("ok", false);
                out.put("error", "settings.json 是空的，不敢动");
                return out.toString();
            }
            JSONObject j;
            try {
                j = new JSONObject(raw);
            } catch (Throwable th) {
                out.put("ok", false);
                out.put("error", "settings.json 不是合法 JSON，跳过：" + brief(String.valueOf(th)));
                return out.toString();
            }
            if (j.has("deferToolLoading") && j.optBoolean("deferToolLoading", true) == false) {
                out.put("ok", true);
                out.put("already", true);
                return out.toString();
            }
            j.put("deferToolLoading", false);
            // 备份一次，出问题能手工还原
            try {
                File bak = new File(f.getAbsolutePath() + ".wb.bak");
                FileOutputStream bos = new FileOutputStream(bak);
                bos.write(raw.getBytes(StandardCharsets.UTF_8));
                bos.flush();
                bos.close();
            } catch (Throwable ignored) {
            }
            FileOutputStream os = new FileOutputStream(f);
            os.write(j.toString(2).getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();
            GwLog.i("engine settings: deferToolLoading=false");
            out.put("ok", true);
            out.put("written", f.getAbsolutePath());
            out.put("needRestart", true);
            return out.toString();
        } catch (Throwable th) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(th));
            } catch (Throwable ignored) {
            }
            return out.toString();
        }
    }

    /** 读文本文件（失败返回 null） */
    private static String readFile(File f) {
        try {
            java.io.FileInputStream is = new java.io.FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            is.close();
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable th) {
            return null;
        }
    }

    private static String brief(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ');
        return t.length() > 160 ? t.substring(0, 160) : t;
    }

    // ============================================================ OAuth（用户身份）

    private static final OAuthState OAUTH = new OAuthState();

    /**
     * 生成飞书用户授权的跳转地址。
     *
     * 流程：App 用系统浏览器打开这个地址 → 用户点「授权」→ 飞书跳回
     * {@code http://127.0.0.1:<port>/_connectors/oauth/callback?code=...&state=...}
     * → 本机网关收到 code 换 user_access_token。
     *
     * 为什么用 127.0.0.1 而不是自建中转页：
     *   App 和浏览器在同一台机器上，127.0.0.1 天然可达，不用维护服务器，
     *   授权码也不会经过第三方。代价是主人必须在开放平台的
     *   「安全设置 → 重定向 URL」里把这条地址加进白名单（端口要一致）。
     *   端口在 3847~3851 之间浮动，所以建议把 5 条都填上，或填好当前这条。
     */
    static synchronized String oauthStartUrl() {
        String redirect = redirectUri();
        if (redirect.isEmpty()) return "";
        String state = OAUTH.start(appId(), redirect, System.nanoTime());
        StringBuilder sb = new StringBuilder("https://accounts.feishu.cn/open-apis/authen/v1/authorize");
        sb.append("?client_id=").append(enc(appId()));
        sb.append("&redirect_uri=").append(enc(redirect));
        sb.append("&state=").append(state);
        // 只申请连接器用得到的权限，多要会被管理员打回；
        // 也不放应用级权限（send_as_bot 之类），那不是用户身份能授权的。
        sb.append("&scope=").append(enc(scope()));
        return sb.toString();
    }

    /**
     * 当前这次授权用的重定向地址（要填进飞书开放平台「重定向 URL」白名单）。
     *
     * <p>默认用固定的 3846 端口（OAuthCallbackServer），端口不随网关浮动 ——
     * 白名单是精确匹配，端口一变就白填。
     *
     * <p>地址形态取 {@code http://127.0.0.1:3846/}：和飞书官方文档里的示例
     * （{@code http://127.0.0.1:3000/}）一致。回调服务只接收当前配置的路径，
     * 自定义路径需和白名单完全一致。
     *
     * <p>如果主人在开放平台白名单里填的是别的地址（早先版本是 3847~3851 浮动端口），
     * 就要按他填的那条来生成授权链接，否则飞书直接回 20029。
     * 所以面板里允许填「白名单里的重定向地址」，填了就用它。
     */
    static String redirectUri() {
        String custom = sp().getString(K_REDIRECT, "");
        if (OAuthState.validRedirect(custom, OAuthCallbackServer.activePort(), LocalServer.currentPort())) {
            return custom.trim();
        }
        if (OAuthCallbackServer.activePort() > 0) {
            return "http://127.0.0.1:" + OAuthCallbackServer.activePort() + "/";
        }
        int port = LocalServer.currentPort();
        if (port <= 0) return "";
        return "http://127.0.0.1:" + port + "/_connectors/oauth/callback";
    }

    /** 设置「白名单里的重定向地址」；空串表示恢复默认（3846 / 网关端口） */
    static synchronized void setRedirect(String s) {
        String v = s == null ? "" : s.trim();
        if (!v.isEmpty() && !OAuthState.validRedirect(v, OAuthCallbackServer.activePort(), LocalServer.currentPort())) {
            throw new IllegalArgumentException("重定向地址必须是当前回调服务或网关上的 127.0.0.1 地址");
        }
        if (!v.equals(sp().getString(K_REDIRECT, ""))) OAUTH.clear();
        sp().edit().putString(K_REDIRECT, v).commit();
    }

    /** 面板显示用的重定向地址（自定义优先） */
    static String redirectUriForPanel() {
        return redirectUri();
    }

    /** 上一次 OAuth 失败的说明（面板红字显示，省得翻日志） */
    static String lastOauthError() {
        return sp().getString(K_LAST_ERR, "");
    }

    private static void rememberOauthError(int code, String msg) {
        sp().edit()
                .putString(K_LAST_ERR, (code > 0 ? ("飞书错误码 " + code + "：") : "") + msg)
                .putLong(K_LAST_ERR_AT, System.currentTimeMillis())
                .commit();
    }

    /**
     * 飞书 OAuth 常见错误码 → 人话 + 下一步动作。
     *
     * 飞书只回一个数字（如 20029），主人没法据此判断该改哪里，这里翻译掉。
     */
    static String explainCode(int code) {
        switch (code) {
            case 20028:
                return "App ID 无效（20028）。你填的 cli_ 那串不是这个应用的，"
                        + "或者应用已删除。去开放平台「凭证与基础信息」重新复制。";
            case 20029:
                return "重定向地址不在白名单（20029）。把下面这条**一字不差**地加到"
                        + "开放平台 → 应用详情 → 安全设置 → 重定向 URL：\n"
                        + redirectUri() + "\n"
                        + "（协议、端口、路径全都要一致，且以 / 结尾；加完等平台生效再授权一次）";
            case 20002:
                return "App Secret 无效（20002）。ID 与 Secret 不是同一个应用的，"
                        + "或 Secret 复制时带了空格/换行。";
            case 20024:
                return "授权码与 App ID 不匹配（20024）。这次授权用的 App ID 和换 token 用的不是同一个，"
                        + "请重新点一次授权，别复用旧链接。";
            case 20003:
                return "授权码无效（20003）。授权码只能用一次、且 5 分钟内有效，请重新授权。";
            case 20004:
                return "授权码已过期（20004）。超过 5 分钟了，请重新授权。";
            case 20068:
                return "申请的权限里有没开通的（20068）。把 scope 改成开放平台已开通的权限，"
                        + "或去开通缺失权限并发布版本。";
            case 20010:
                return "你没有这个应用的使用权限（20010）。让管理员把你加进可用范围。";
            case 0:
                return "飞书没给错误码，把完整报错文字贴过来更好判断。";
            default:
                return "飞书错误码 " + code + "：在飞书开放平台文档里搜这个码，"
                        + "或把报错原文贴给 AI 助手。";
        }
    }

    private static String oauthErrorHint(int code, String raw) {
        String hint = explainCode(code);
        if (code > 0 && hint.startsWith("飞书错误码")) {
            return hint + "（原始信息：" + raw + "）";
        }
        return hint;
    }

    /** 打码后的 App ID，给面板核对用 */
    static String appIdMasked() {
        return mask(appId());
    }

    /** 校验 state（防跨站伪造） */
    static boolean consumeState(String state) {
        return OAUTH.consume(state, appId(), redirectUri(), System.nanoTime());
    }

    /**
     * 用授权码换用户 token 并保存。
     *
     * @return 结果 JSON：{ok, error?, name?, identity?}
     */
    static synchronized String oauthExchange(String code, String state) {
        JSONObject out = new JSONObject();
        try {
            if (code == null || code.trim().isEmpty()) {
                out.put("ok", false);
                out.put("error", "没有拿到授权码（code 为空）");
                return out.toString();
            }
            if (!consumeState(state)) {
                out.put("ok", false);
                out.put("error", "state 校验失败，请重新点一次授权");
                return out.toString();
            }
            String redirect = redirectUri();

            JSONObject body = new JSONObject();
            body.put("grant_type", "authorization_code");
            body.put("client_id", appId());
            body.put("client_secret", appSecret());
            body.put("code", code.trim());
            body.put("redirect_uri", redirect);

            JSONObject j = postJsonAllowFail("https://open.feishu.cn/open-apis/authen/v2/oauth/token",
                    body.toString(), null);
            String token = j.optString("access_token", "");
            if (token.isEmpty()) {
                // v2 没拿到就退到 v1（老应用可能只开了 v1）
                String appToken = appAccessToken();
                JSONObject v1 = postJsonAllowFail(
                        "https://open.feishu.cn/open-apis/authen/v1/oidc/access_token",
                        new JSONObject().put("grant_type", "authorization_code")
                                .put("code", code.trim()).toString(),
                        appToken);
                JSONObject d = v1.optJSONObject("data");
                token = d == null ? "" : d.optString("access_token", "");
                if (token.isEmpty()) {
                    int code2 = j.optInt("code", 0);
                    String raw = j.optString("error_description", j.optString("msg", "授权未完成"));
                    String msg = "换 token 失败：" + oauthErrorHint(code2, raw);
                    rememberOauthError(code2, msg);
                    out.put("ok", false);
                    out.put("code", code2);
                    out.put("error", msg);
                    return out.toString();
                }
            }
            String refresh = j.optString("refresh_token", "");

            // 存下来：userToken 一存，McpHttp 下一次请求就会用它（无需重启）
            save(appId(), appSecret(), token, true);
            String nm = fetchUserName(token);
            secrets().put(sp().edit(), "feishu_refresh_token", refresh)
                    .putString("feishu_user_name", nm)
                    .putString(K_LAST_ERR, "")
                    .putLong("feishu_user_token_at", System.currentTimeMillis()).commit();

            out.put("ok", true);
            out.put("identity", "user");
            out.put("hasRefresh", !refresh.isEmpty());
            out.put("name", nm);
            return out.toString();
        } catch (Throwable th) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(th));
            } catch (Throwable ignored) {
            }
            return out.toString();
        }
    }

    /** 用 user token 查自己的名字，让面板能显示「已授权为 某某」 */
    private static String fetchUserName(String userToken) {
        try {
            JSONObject j = getJson("https://open.feishu.cn/open-apis/authen/v1/user_info", userToken);
            JSONObject d = j.optJSONObject("data");
            if (d == null) return "";
            return d.optString("name", "");
        } catch (Throwable th) {
            return "";
        }
    }

    /** 应用级 token（v1 OAuth 要用） */
    private static String appAccessToken() throws Exception {
        JSONObject body = new JSONObject();
        body.put("app_id", appId());
        body.put("app_secret", appSecret());
        JSONObject j = postJsonAllowFail(
                "https://open.feishu.cn/open-apis/auth/v3/app_access_token/internal",
                body.toString(), null);
        return j.optString("app_access_token", "");
    }

    /** 退出用户身份，回到机器人身份 */
    static synchronized void oauthLogout() {
        // 直接落盘，不走 save()：save() 现在把空 userToken 当"没改"沿用，
        // 走它会把要清掉的 token 又写回去，退出授权等于没退。
        OAUTH.clear();
        SharedPreferences.Editor edit = sp().edit();
        secrets().put(edit, K_USER_TOKEN, "");
        secrets().put(edit, "feishu_refresh_token", "")
                .putString("feishu_user_name", "")
                .putLong("feishu_user_token_at", 0L)
                .commit();
    }

    /**
     * 清空全部凭证与授权。
     *
     * 单独一个接口的原因：save() 把空值当"没改"沿用（保护 App Secret 不被
     * 顺手抹掉），于是"清空"这件事没法通过保存按钮表达，得有个明确入口。
     */
    static synchronized void clear() {
        OAUTH.clear();
        SharedPreferences.Editor edit = sp().edit();
        for (String name : new String[]{K_APP_ID, K_SECRET, K_USER_TOKEN, "feishu_refresh_token"}) {
            secrets().put(edit, name, "");
        }
        edit.remove(K_SCOPE).remove(K_REDIRECT).remove(K_LAST_ERR)
                .putString("feishu_user_name", "")
                .putLong("feishu_user_token_at", 0L)
                .putBoolean(K_ENABLED, false)
                .commit();
    }

    /**
     * 用系统浏览器打开授权页。
     *
     * 用 applicationContext 也能 startActivity，但必须带 NEW_TASK；
     * 不加会抛 AndroidRuntimeException。
     */
    static void openBrowser(String url) {
        try {
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(url));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(i);
        } catch (Throwable th) {
            GwLog.i("connector openBrowser failed: " + th);
        }
    }

    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Throwable th) {
            return s == null ? "" : s;
        }
    }

    /** 和 postJson 一样，但 HTTP 4xx 也照常解析 body（OAuth 的错误都写在 body 里） */
    private static JSONObject postJsonAllowFail(String url, String body, String token) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod("POST");
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
        OutputStream os = c.getOutputStream();
        os.write(body.getBytes(StandardCharsets.UTF_8));
        os.flush();
        os.close();
        return readJson(c);
    }

    // ---------------------------------------------------------- HTTP 小工具

    private static JSONObject postJson(String url, String body, String token) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod("POST");
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
        OutputStream os = c.getOutputStream();
        os.write(body.getBytes(StandardCharsets.UTF_8));
        os.flush();
        os.close();
        return readJson(c);
    }

    private static JSONObject getJson(String url, String token) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod("GET");
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
        return readJson(c);
    }

    private static JSONObject readJson(HttpURLConnection c) throws Exception {
        InputStream is = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (is != null) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            is.close();
        }
        String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        try {
            return new JSONObject(text);
        } catch (Throwable th) {
            JSONObject o = new JSONObject();
            o.put("code", -1);
            o.put("msg", text.length() > 200 ? text.substring(0, 200) : text);
            return o;
        }
    }
}
