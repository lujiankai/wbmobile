package com.ljk.wbmobile;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class GatewayTest {
    @Test public void ordinaryToolMentionsDoNotForceXmlOrRetries() throws Exception {
        org.json.JSONArray msgs = new org.json.JSONArray().put(new org.json.JSONObject()
                .put("role","system").put("content","请解释工具的含义。"));
        assertFalse(WbBrain.hasToolInfo(msgs, null));
        assertFalse(WbBrain.buildPrompt(msgs, null, WbBrain.STRATEGY_CN).contains("<invoke"));
        assertTrue(WbBrain.mentionsTools("Only emit <function_calls>"));
        org.json.JSONArray tools = new org.json.JSONArray().put(new org.json.JSONObject()
                .put("type","function").put("function",new org.json.JSONObject().put("name","describe")));
        String optional = WbBrain.buildPrompt(msgs, tools, WbBrain.STRATEGY_OPTIONAL);
        assertTrue(optional.contains("Otherwise respond in plain text"));
        assertFalse(optional.contains("Emit exactly one"));
        assertFalse(WbBrain.buildPrompt(msgs, tools, WbBrain.STRATEGY_PLAIN).contains("Tool Call Format"));
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final GatewayPolicy policy = new GatewayPolicy("exec", "mcp", "openai");

    private static ByteArrayInputStream input(String raw) {
        return new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static GatewayRequest request(String path, String headers) throws Exception {
        return GatewayRequest.readHead(input("POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1:3847\r\n"
                + headers + "\r\n"));
    }

    private int status(String path, String headers) throws Exception {
        GatewayRequest r = request(path, headers);
        return policy.authorize(r, GatewayPolicy.route(r.path), 3847);
    }

    @Test public void accountLogoutRequiresAppPost() throws Exception {
        String path = "/api/v1/auth/account/logout";
        String key = "X-WB-Token: " + policy.app + "\r\n";
        assertEquals(0, status(path, key));
        assertEquals(401, status(path, ""));
        assertEquals(401, status(path, "X-WB-Token: " + policy.issueWebKey() + "\r\n"));
        GatewayRequest get = GatewayRequest.readHead(input(
                "GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1:3847\r\n" + key + "\r\n"));
        assertEquals(405, policy.authorize(get, GatewayPolicy.route(path), 3847));
    }

    @Test public void rejectMissingAndCrossSiteCredentials() throws Exception {
        for (String path : Arrays.asList("/_cfg", "/_diag", "/_adb/shell", "/_env/root", "/_exec",
                "/_memory", "/_skills", "/_plugins", "/_connectors/oauth/start", "/mcp",
                "/api/v1/acp", "/_attach", "/_vscreen/start", "/v1/models", "/chat/completions")) {
            int code = status(path, "");
            assertTrue(path, code == 401 || code == 403);
        }
        String key = "X-WB-Token: " + policy.app + "\r\n";
        assertEquals(403, status("/_env", key + "Origin: null\r\n"));
        assertEquals(403, status("/_env", key + "Origin: https://other.example\r\n"));
        assertEquals(403, status("/_env", key + "Sec-Fetch-Site: cross-site\r\n"));
        assertEquals(0, status("/_env", key + "Origin: http://127.0.0.1:3847\r\nSec-Fetch-Site: same-origin\r\n"));
        GatewayRequest wrong = request("/_env", key);
        wrong.headers.put("host", "invalid.example:3847");
        assertEquals(403, policy.authorize(wrong, GatewayPolicy.Route.ENV, 3847));
    }

    @Test public void separateClientKeysAndRotateBrowserAccess() throws Exception {
        String app = "x-wb-token: " + policy.app + "\r\n";
        String browser = "x-wb-token: " + policy.issueWebKey() + "\r\n";
        assertEquals(0, status("/_vscreen/see", browser));
        assertEquals(403, status("/_adb/shell", browser));
        assertEquals(401, status("/_cfg", browser));
        assertEquals(401, status("/_connectors/save", browser));
        policy.issueWebKey();
        assertEquals(401, status("/_vscreen/see", browser));
        assertEquals(403, status("/_exec", app));
        assertEquals(403, status("/_adb/shell", app));
        assertEquals(0, status("/_adb/shell", "x-wb-token: exec\r\n"));
        assertEquals(0, status("/_exec", "x-wb-token: exec\r\n"));
        assertEquals(0, status("/mcp", "x-wb-token: mcp\r\n"));
        assertEquals(401, status("/mcp", app));
        assertEquals(401, status("/_diag", "x-wb-token: mcp\r\n"));
        assertEquals(0, status("/v1/models", "Authorization: Bearer openai\r\n"));
        assertEquals(401, status("/v1/models", app));
        assertEquals(401, status("/_diag", "Authorization: Bearer openai\r\n"));
        assertEquals(0, status("/api/v1/sessions/abc-41/replay?cwd=%2Fsdcard", app));
        assertEquals(404, status("/api/v1/sessions/../auth/login", app));
        assertEquals(404, status("/api/v1/auth/login", app));
        assertEquals(404, status("/_adb/shell/models", "Authorization: Bearer openai\r\n"));
    }

    @Test public void expReportIsLocalExecOnly() throws Exception {
        assertEquals(403, status("/_exp_report", ""));
        assertEquals(403, status("/_exp_report", "x-wb-token: " + policy.app + "\r\n"));
        assertEquals(0, status("/_exp_report", "x-wb-token: exec\r\n"));
        assertEquals(404, status("/_exp_report/x", "x-wb-token: exec\r\n"));
    }

    @Test public void staticPageIsPublicButReadOnlyConfigIsPrivate() throws Exception {
        for (String path : new String[]{"/", "/app.js", "/_cfg", "/_diag"}) {
            GatewayRequest r = GatewayRequest.readHead(input("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1:3847\r\n\r\n"));
            assertEquals(path.startsWith("/_") ? 401 : 0, policy.authorize(r, GatewayPolicy.route(path), 3847));
        }
    }

    @Test public void rejectNewWorkWhenWorkersAreFull() throws Exception {
        java.util.concurrent.ThreadPoolExecutor pool = GatewayRequest.workers(1, "unit-test");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            pool.execute(() -> {
                started.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(started.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.RejectedExecutionException.class, () -> pool.execute(() -> {}));
            assertEquals(0, pool.getQueue().size());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test public void rejectAmbiguousOrOversizedMessages() throws Exception {
        assertEquals(400, assertThrows(GatewayRequest.Invalid.class,
                () -> request("/", "HOST: other.example\r\n")).status);
        assertEquals(431, assertThrows(GatewayRequest.Invalid.class,
                () -> request("/", "X-Long: " + "x".repeat(8200) + "\r\n")).status);
        StringBuilder headers = new StringBuilder();
        for (int i = 0; i < 65; i++) headers.append("X-").append(i).append(": x\r\n");
        assertEquals(431, assertThrows(GatewayRequest.Invalid.class,
                () -> request("/", headers.toString())).status);
        assertEquals(413, assertThrows(GatewayRequest.Invalid.class, () ->
                request("/", "Content-Length: 4194305\r\n").readBody(input(""))).status);
        assertEquals(400, assertThrows(GatewayRequest.Invalid.class, () ->
                request("/", "Content-Length: 1\r\nTransfer-Encoding: chunked\r\n").readBody(input(""))).status);
        GatewayRequest r = request("/", "Transfer-Encoding: chunked\r\n");
        assertArrayEquals(new byte[]{97, 98, 99}, r.readBody(input("1\r\na\r\n2\r\nbc\r\n0\r\n\r\n")));
        assertEquals(413, assertThrows(GatewayRequest.Invalid.class, () ->
                r.readBody(input("1\r\na\r\n400000\r\n"))).status);
        assertEquals(400, assertThrows(GatewayRequest.Invalid.class, () ->
                r.readBody(input("2\r\na"))).status);
    }

    @Test public void cleanExpiredAndRejectPartialOrOverQuotaAttachments() throws Exception {
        File dir = tmp.newFolder();
        File old = new File(dir, "old");
        Files.write(old.toPath(), "old".getBytes(StandardCharsets.UTF_8));
        assertTrue(old.setLastModified(System.currentTimeMillis() - Attachments.MAX_AGE - 10000));
        GatewayRequest r = request("/_attach", "Content-Length: 3\r\n");
        File kept = Attachments.store(dir, "name.txt", r, input("abc"));
        assertFalse(old.exists());
        assertEquals("abc", new String(Files.readAllBytes(kept.toPath()), StandardCharsets.UTF_8));
        assertThrows(GatewayRequest.Invalid.class, () -> Attachments.store(dir, "x", r, input("ab")));
        try (RandomAccessFile f = new RandomAccessFile(kept, "rw")) {
            f.setLength(Attachments.TOTAL_LIMIT - 1);
        }
        assertEquals(413, assertThrows(GatewayRequest.Invalid.class,
                () -> Attachments.store(dir, "x", r, input("abc"))).status);
        assertEquals(1, dir.list().length);
    }

    @Test public void stateBoundToOneClientAndRedirectWithExpiry() throws Exception {
        OAuthState state = new OAuthState();
        String first = state.start("a", "r", 1);
        String token = state.start("a", "r", 2);
        assertNotEquals(first, token);
        assertEquals(64, token.length());
        for (String invalid : new String[]{null, "", " ", first, token + " "})
            assertFalse(state.consume(invalid, "a", "r", 3));
        assertFalse(state.consume(token, "b", "r", 3));
        assertFalse(state.consume(token, "a", "s", 3));
        assertTrue(state.consume(token, "a", "r", 3));
        assertFalse(state.consume(token, "a", "r", 4));
        String expired = state.start("a", "r", 0);
        assertFalse(state.consume(expired, "a", "r", OAuthState.TTL));
        assertThrows(GatewayRequest.Invalid.class, () -> OAuthState.query("?state=x&state=y"));
        assertTrue(OAuthState.validRedirect("http://127.0.0.1:3846/", 3846, 3847));
        assertFalse(OAuthState.validRedirect("http://127.0.0.1:3846@invalid.example/", 3846, 3847));
        assertFalse(OAuthState.validRedirect("http://127.0.0.1:3848/", 3846, 3847));
    }

    @Test public void simultaneousCallbacksCanOnlyConsumeOnce() throws Exception {
        OAuthState state = new OAuthState();
        String token = state.start("a", "r", 0);
        AtomicInteger accepted = new AtomicInteger();
        CountDownLatch gate = new CountDownLatch(1);
        Thread[] threads = new Thread[8];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                try { gate.await(); } catch (InterruptedException e) { return; }
                if (state.consume(token, "a", "r", 1)) accepted.incrementAndGet();
            });
            threads[i].start();
        }
        gate.countDown();
        for (Thread t : threads) t.join();
        assertEquals(1, accepted.get());
    }

    @Test public void jsonAndStreamingContentRoundTrip() throws Exception {
        String payload = "😀\r\n\"quoted\"\\\t\u0001";
        org.json.JSONObject msg = LocalServer.object("role", "assistant", "content", payload);
        for (boolean stream : new boolean[]{false, true}) {
            org.json.JSONObject json = OpenAiHandler.completion("id", 1, payload, stream, msg, stream ? null : "stop");
            org.json.JSONObject copy = new org.json.JSONObject(json.toString());
            org.json.JSONObject choice = copy.getJSONArray("choices").getJSONObject(0);
            assertEquals(payload, copy.getString("model"));
            assertEquals(payload, choice.getJSONObject(stream ? "delta" : "message").getString("content"));
            assertTrue(choice.has("finish_reason"));
            assertEquals(stream, choice.isNull("finish_reason"));
        }
    }

    @Test public void onlyLoopbackCanUseCleartext() {
        assertEquals("http://127.0.0.1:8891", Endpoints.base("127.0.0.1", 8891));
        assertEquals("http://127.0.0.1:8891", Endpoints.base("localhost", 8891));
        assertEquals("http://[::1]:8891", Endpoints.base("[::1]", 8891));
        assertEquals("https://192.168.1.1:8890", Endpoints.base("192.168.1.1", 8890));
        assertEquals("https://host.example:123", Endpoints.base("host.example:123", 8890));
        for (String value : new String[]{"http://example.com", "http://127.0.0.1.evil.example",
                "http://127.0.0.1@invalid.example", "https://user@host.example", "https://example.com/a",
                "http://192.168.0.1", "https://a#x", "host:99999", "ftp://invalid.example"}) {
            assertNull(value, Endpoints.base(value, 8890));
        }
    }

    @Test public void wechatMiniProgramLinksAndInternationalLoginHosts() {
        // 国际版登录页与回调落在 workbuddy.ai
        assertTrue(Endpoints.loginAllowed("https://www.workbuddy.ai/login?platform=workbuddy&state=x"));
        assertTrue(Endpoints.loginAllowed("https://workbuddy.ai/login"));
        // 微信 URL Link 托管页 / 短链（页内再跳 weixin://）
        assertTrue(Endpoints.loginAllowed("https://wxmpurl.cn/gUghONJlNrq"));
        assertTrue(Endpoints.loginAllowed("https://wxaurl.cn/gUghONJlNrq"));
        // 伪造域名不放行
        for (String bad : new String[]{"https://www.workbuddy.ai.evil.com/login", "https://evilwxmpurl.cn/x",
                "https://wxmpurl.cn@evil.com/x", "http://wxmpurl.cn/x", "weixin://dl/business/?t=x"}) {
            assertFalse(bad, Endpoints.loginAllowed(bad));
        }
        // weixin:// 是交给系统拉起微信的协议，不当作 WebView 页面
        assertTrue(Endpoints.wechatScheme("weixin://dl/business/?t=gUghONJlNrq"));
        assertTrue(Endpoints.wechatScheme("weixin://dl/business/?appid=wx907c65e5e107ddcf&path=subpackages%2Flogin%2Fh5-auth%2Findex&query=user_code=x"));
        for (String bad : new String[]{"https://weixin.qq.com/", "http://weixin://x",
                "weixin://user@dl/business/?t=x", "javascript:alert(1)", ""}) {
            assertFalse(bad, Endpoints.wechatScheme(bad));
        }
        String ticket = "weixin://dl/business/?t=sample";
        assertTrue(Endpoints.allowWechatLaunch("https://www.workbuddy.cn/login", ticket, true));
        assertTrue(Endpoints.allowWechatLaunch("https://wxmpurl.cn/sample", ticket, true));
        assertFalse(Endpoints.allowWechatLaunch("https://www.workbuddy.cn/login", ticket, false));
        assertFalse(Endpoints.allowWechatLaunch("https://github.com/login", ticket, true));
        assertFalse(Endpoints.allowWechatLaunch(null, ticket, true));
        assertFalse(Endpoints.allowWechatLaunch("https://example.org", ticket, true));
        for (String bad : new String[]{"weixin://dl/business/?t=", "weixin://dl/business/",
                "weixin://dl/other/?t=x", "weixin://dl:80/business/?t=x",
                "weixin://dl/business/?appid=wx123", "weixin://other/business/?t=x"}) {
            assertFalse(bad, Endpoints.wechatScheme(bad));
        }
    }

    @Test public void signInRequiresExplicitEngineConfirmation() {
        assertEquals(LoginStatus.AUTHENTICATED, LoginStatus.parse("{\"data\":{\"authenticated\":true}}"));
        assertEquals(LoginStatus.AUTHENTICATED, LoginStatus.parse("{\"authenticated\":true}"));
        assertEquals(LoginStatus.WAITING, LoginStatus.parse("{\"authenticated\":false}"));
        assertEquals(LoginStatus.FAILED, LoginStatus.parse(
                "{\"data\":{\"authenticated\":false,\"loginError\":\"account.login.failed\"}}"));
        for (String invalid : new String[]{"", "{}", "{\"authenticated\":\"true\"}", "{\"data\":null}"}) {
            assertEquals(LoginStatus.UNAVAILABLE, LoginStatus.parse(invalid));
        }
    }

    @Test public void restrictLoginOriginsAndRequireBootstrapKey() {
        assertTrue(Endpoints.loginAllowed("https://www.workbuddy.cn/login?a=b"));
        assertTrue(Endpoints.loginAllowed("https://accounts.feishu.cn/"));
        for (String invalid : new String[]{"https://www.workbuddy.cn.example.com", "http://www.workbuddy.cn",
                "https://www.workbuddy.cn@other.example", "file:///local", "https://www.workbuddy.cn:8443"})
            assertFalse(Endpoints.loginAllowed(invalid));
        assertThrows(IllegalArgumentException.class, () -> VScreenBootstrap.arguments(new String[0], ""));
        String key = "X".repeat(43) + "=";
        assertArrayEquals(new String[]{"--port", "8899", "--token", key},
                VScreenBootstrap.arguments(new String[]{"--port", "8899"}, key));
    }
}
