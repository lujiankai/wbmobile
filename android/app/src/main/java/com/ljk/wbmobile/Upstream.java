package com.ljk.wbmobile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** A bearer is only ever used with the exact origin that issued it. */
final class Upstream {
    private static final class Session {
        final String base, token;
        final long since = System.nanoTime();
        Session(String base, String token) { this.base = base; this.token = token; }
    }

    private final Config cfg;
    private volatile Session session;
    private volatile Session extSession;

    Upstream(Config cfg) { this.cfg = cfg; }

    synchronized void useEngine(String password) {
        cfg.save("127.0.0.1", Engine.PORT, password);
        session = null;
        extSession = null;
    }

    synchronized boolean isLocalEngine() {
        return ("http://127.0.0.1:" + Engine.PORT).equals(cfg.base());
    }

    synchronized void configure(String method, byte[] data, OutputStream out, int port, int level) throws IOException {
        if ("GET".equals(method)) {
            LocalServer.json(out, LocalServer.object("host", cfg.host(), "port", cfg.port(),
                    "hasPassword", !cfg.password().isEmpty(), "connected", session != null,
                    "localPort", port, "priv", Priv.name(level), "privLevel", level, "canPriv", level >= 1).toString());
            return;
        }
        if (!"POST".equals(method)) throw new GatewayRequest.Invalid(405);
        JSONObject request;
        try {
            request = new JSONObject(new String(data, StandardCharsets.UTF_8));
        } catch (Exception invalid) {
            throw new GatewayRequest.Invalid(400);
        }
        String host = request.optString("host", "").trim();
        int targetPort = request.optInt("port", cfg.port());
        String base = Endpoints.base(host, targetPort);
        if (base == null) {
            LocalServer.err(out, 400, "INVALID_HOST", "地址无效，连接电脑需要 HTTPS");
            return;
        }
        String password = request.optString("password", "");
        if (password.isEmpty() && base.equals(cfg.base())) password = cfg.password();
        if (password.isEmpty()) {
            LocalServer.err(out, 400, "PASSWORD_REQUIRED", "更改地址或端口时请重新输入密码");
            return;
        }
        Session next = login(base, password);
        if (next == null) {
            LocalServer.err(out, 400, "LOGIN_FAIL", "登录失败，请检查密码和服务地址");
            return;
        }
        cfg.save(host, targetPort, password);
        session = next;
        LocalServer.json(out, "{\"ok\":true}");
    }

    private static HttpURLConnection open(String base, String path) throws IOException {
        URL url = new URL(base + path);
        HttpURLConnection c = (HttpURLConnection) ("http".equals(url.getProtocol())
                ? url.openConnection(Proxy.NO_PROXY) : url.openConnection());
        c.setInstanceFollowRedirects(false);
        c.setUseCaches(false);
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("x-codebuddy-request", "1");
        return c;
    }

    private static void send(HttpURLConnection c, byte[] data) throws IOException {
        if (data.length == 0) return;
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(data.length);
        try (OutputStream stream = c.getOutputStream()) { stream.write(data); }
    }

    private static Session login(String base, String password) {
        if (base == null || password.isEmpty()) return null;
        HttpURLConnection c = null;
        try {
            c = open(base, "/api/v1/auth/login");
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/json");
            send(c, new JSONObject().put("password", password).toString().getBytes(StandardCharsets.UTF_8));
            if (c.getResponseCode() != 200) return null;
            String token = new JSONObject(new String(LocalServer.readAll(c.getInputStream()),
                    StandardCharsets.UTF_8)).optString("token", "");
            return token.isEmpty() ? null : new Session(base, token);
        } catch (Exception failure) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private synchronized Session current() {
        String base = cfg.base();
        if (base == null) return null;
        if (session == null || !base.equals(session.base)
                || System.nanoTime() - session.since >= TimeUnit.HOURS.toNanos(6)) {
            session = login(base, cfg.password());
        }
        return session;
    }

    /** /v1 兼容接口使用的独立中性引擎会话（端口 8892），不与主引擎共用提示词文件。 */
    private synchronized Session currentExternal() {
        String base = "http://127.0.0.1:" + Engine.EXT_PORT;
        if (extSession == null || !base.equals(extSession.base)
                || System.nanoTime() - extSession.since >= TimeUnit.HOURS.toNanos(6)) {
            extSession = login(base, cfg.password());
        }
        return extSession;
    }

    void proxy(GatewayRequest request, byte[] data, OutputStream out) throws IOException {
        boolean external = request.headers != null
                && "external".equalsIgnoreCase(request.headers.get("x-wb-lane"));
        Session active = external ? currentExternal() : current();
        if (active == null) {
            LocalServer.err(out, 502, "UPSTREAM_DOWN", "上游未就绪，或登录失败");
            return;
        }
        // ACP 权限回包只等响应头，不能再等一个无限 SSE 流。
        boolean reply = false;
        if ("/api/v1/acp".equals(request.path) && "POST".equals(request.method)) {
            try {
                JSONObject message = new JSONObject(new String(data, StandardCharsets.UTF_8));
                reply = message.has("result") && !message.has("method");
            } catch (Exception invalid) { throw new GatewayRequest.Invalid(400); }
        }
        HttpURLConnection c = null;
        boolean sent = false;
        try {
            c = open(active.base, request.path + request.query);
            c.setRequestMethod(request.method);
            c.setReadTimeout(reply ? 5000 : ("/api/v1/acp".equals(request.path) ? 0 : 60000));
            c.setRequestProperty("Origin", active.base);
            c.setRequestProperty("Referer", active.base + "/");
            c.setRequestProperty("Accept-Encoding", "identity");
            Map<String, String> h = request.headers;
            for (String name : new String[]{"acp-connection-id", "content-type", "accept"}) {
                if (h.containsKey(name)) c.setRequestProperty(name, h.get(name));
            }
            c.setRequestProperty("Authorization", "Bearer " + active.token);
            send(c, data);
            int status = c.getResponseCode();
            if (status == 401) {
                synchronized (this) {
                    if (external) {
                        if (extSession == active) extSession = null;
                    } else if (session == active) {
                        session = null;
                    }
                }
            }
            if (reply) {
                LocalServer.writeAll(out, status, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            String type = c.getContentType();
            if (type == null || !type.toLowerCase(java.util.Locale.ROOT).startsWith("text/event-stream"))
                type = "application/json; charset=utf-8";
            else type = "text/event-stream; charset=utf-8";
            sent = true;
            out.write(("HTTP/1.1 " + status + " " + LocalServer.reason(status)
                    + "\r\nContent-Type: " + type + "\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            if (in != null) {
                try (InputStream source = in) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = source.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        out.flush();
                    }
                }
            }
        } catch (Exception e) {
            if (!sent) LocalServer.err(out, 502, "UPSTREAM_DOWN", "连不上电脑端");
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
