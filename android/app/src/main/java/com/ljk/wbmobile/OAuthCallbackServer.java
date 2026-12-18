package com.ljk.wbmobile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 飞书 OAuth 的固定回调端口。
 *
 * <p>为什么单独开一个固定端口（3846）：飞书开放平台的「重定向 URL」白名单是
 * **精确匹配**的 —— 域名、路径、端口都得一字不差。网关端口在 3847~3851 之间
 * 浮动（3847 被占才往后挪），一挪白名单就废，授权必然失败。
 * 所以回调单独固定在 3846：白名单只填一条，App 重启也不变。
 *
 * <p>网关上的 {@code /_connectors/oauth/callback} 仍然保留，两边都能收授权码；
 * 3846 起不来时自动回落到网关端口，面板里显示的「重定向地址」始终是实际在用的那个。
 */
final class OAuthCallbackServer implements Runnable {

    static final int PORT = 3846;

    private static volatile int activePort = 0;

    private final java.util.concurrent.ThreadPoolExecutor workers = GatewayRequest.workers(4, "wb-oauth");
    private ServerSocket socket;
    private volatile boolean running;

    private OAuthCallbackServer() {
    }

    /** 实际在用的回调端口；0 表示没起来（调用方回落到网关端口） */
    static int activePort() {
        return activePort;
    }

    /**
     * 起一个监听。失败不抛异常 —— 回落到网关端口那条路照样能用。
     *
     * @return 实际在用的端口，0 表示没起来
     */
    static synchronized int start() {
        if (activePort > 0) return activePort;
        OAuthCallbackServer s = new OAuthCallbackServer();
        try {
            s.socket = new ServerSocket();
            s.socket.setReuseAddress(true);
            s.socket.bind(new InetSocketAddress("127.0.0.1", PORT), 16);
        } catch (IOException e) {
            GwLog.i("oauth callback: fixed port unavailable, fallback to gateway port");
            return 0;
        }
        s.running = true;
        activePort = PORT;
        Thread t = new Thread(s, "wb-oauth-cb");
        t.setDaemon(true);
        t.start();
        GwLog.i("oauth callback listening on 127.0.0.1:" + PORT);
        return activePort;
    }

    static void stop() {
        activePort = 0;
    }

    @Override
    public void run() {
        while (running) {
            try {
                final Socket c = socket.accept();
                try {
                    workers.execute(() -> handle(c));
                } catch (java.util.concurrent.RejectedExecutionException busy) {
                    c.close();
                }
            } catch (IOException e) {
                if (!running) return;
            }
        }
    }

    static boolean matches(GatewayRequest r, int port) {
        if (!r.localHost(port) || !"GET".equals(r.method) || r.query.isEmpty()) return false;
        String redirect = Connector.redirectUri();
        String expected = "http://127.0.0.1:" + port + r.path;
        return expected.equals(redirect) || ("/".equals(r.path) && expected.equals(redirect + "/"));
    }

    private void handle(Socket c) {
        try (Socket client = c) {
            if (!client.getInetAddress().isLoopbackAddress()) return;
            client.setSoTimeout(10000);
            InputStream in = new java.io.BufferedInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();
            try {
                GatewayRequest r = GatewayRequest.readHead(in);
                if (!matches(r, PORT)) throw new GatewayRequest.Invalid(400);
                callback(r, out);
            } catch (GatewayRequest.Invalid invalid) {
                respond(out, invalid.status, page(false, "无效的授权请求"));
            }
        } catch (IOException ignored) {
        }
    }

    static void callback(GatewayRequest r, OutputStream out) throws IOException {
        Map<String, String> q = OAuthState.query(r.query);
        String state = q.get("state");
        if (q.containsKey("error")) {
            boolean valid = Connector.consumeState(state);
            respond(out, 400, page(false, valid ? "授权已取消" : "授权请求无效或已过期"));
            return;
        }
        String result = Connector.oauthExchange(q.get("code"), state);
        boolean ok = false;
        String msg = "请重新发起授权";
        try {
            org.json.JSONObject j = new org.json.JSONObject(result);
            ok = j.optBoolean("ok", false);
            if (ok) msg = "请切回 WorkBuddy，点「刷新状态」。";
            else msg = j.optString("error", msg);
        } catch (Exception ignored) {}
        respond(out, ok ? 200 : 400, page(ok, android.text.TextUtils.htmlEncode(clipText(msg))));
    }

    private static String page(boolean ok, String msg) {
        return "<!doctype html><meta charset=utf-8>"
                + "<meta name=viewport content='width=device-width,initial-scale=1'>"
                + "<body style=\"margin:0;background:#101418;color:#e8edf3;font:16px/1.7 -apple-system,sans-serif;"
                + "display:flex;align-items:center;justify-content:center;height:100vh\">"
                + "<div style='text-align:center;padding:28px;max-width:320px'>"
                + "<div style='font-size:44px'>" + (ok ? "\u2705" : "\u274c") + "</div>"
                + "<h2 style='margin:12px 0 8px;font-size:18px'>" + (ok ? "授权成功" : "授权失败") + "</h2>"
                + "<p style='color:#8b97a6;font-size:13px;margin:0'>" + msg + "</p></div></body>";
    }

    private static void respond(OutputStream out, int code, String html) throws IOException {
        byte[] body = html.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "Bad Request") + "\r\n"
                + "Content-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n"
                + "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static String clipText(String s) {
        if (s == null) return "未知错误";
        String t = s.replace('\n', ' ');
        return t.length() > 200 ? t.substring(0, 200) + "…" : t;
    }
}
