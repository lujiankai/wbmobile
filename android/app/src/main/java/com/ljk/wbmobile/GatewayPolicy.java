package com.ljk.wbmobile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

final class GatewayPolicy {
    enum Route { STATIC, OPENAI, EXEC, MCP, MEMORY_MCP, PROXY, CONFIG, CONNECTORS, ADB, VSCREEN,
        ENV, SKILLS, PLUGINS, DIAG, ATTACH, MEMORY, EXPMEM, PLAN_GATE, UNKNOWN }

    private static final Pattern STATIC = Pattern.compile(
            "/(?:index\\.html|app\\.js|style\\.css|sw\\.js|manifest\\.webmanifest|icon\\.svg|icon-(?:192|512)\\.png)?");
    private static final Pattern OPENAI_PATH = Pattern.compile("/(?:v1/)?(?:models|chat/completions)");
    private static final Pattern API = Pattern.compile("/api/v1/(?:health|acp(?:/connect)?|auth/account/(?:login|logout|status)"
            + "|plugins/(?:marketplaces/browse|uninstall)|sessions(?:/[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,255}(?:/history|/replay|/rename)?)?)");
    private static final SecureRandom RANDOM = new SecureRandom();
    final String app = randomToken();
    final String memoryMcp = randomToken(); // 仅本进程，随聊天 ACP 会话注册，不写文件。
    final String exec, mcp, openai;
    private String web;
    private long webStart;

    GatewayPolicy(String exec, String mcp, String openai) {
        this.exec = exec;
        this.mcp = mcp;
        this.openai = openai;
    }

    static String randomToken() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        StringBuilder s = new StringBuilder(64);
        for (byte v : b) s.append(Character.forDigit((v & 255) >>> 4, 16)).append(Character.forDigit(v & 15, 16));
        return s.toString();
    }

    static boolean matches(String expected, String actual) {
        return expected != null && !expected.isEmpty() && actual != null && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    synchronized String issueWebKey() {
        webStart = System.nanoTime();
        return web = randomToken();
    }

    private synchronized boolean webKey(String value) {
        return System.nanoTime() - webStart < TimeUnit.MINUTES.toNanos(30) && matches(web, value);
    }

    static Route route(String path) {
        if (STATIC.matcher(path).matches()) return Route.STATIC;
        if (API.matcher(path).matches()) return Route.PROXY;
        if (OPENAI_PATH.matcher(path).matches()) return Route.OPENAI;
        switch (path) {
            case "/_exec": return Route.EXEC;
            case "/_cfg": return Route.CONFIG;
            case "/mcp": return Route.MCP;
            case "/mcp/memory": return Route.MEMORY_MCP;
            case "/_diag": return Route.DIAG;
            case "/_attach": return Route.ATTACH;
            case "/_memory": return Route.MEMORY;
            case "/_exp_report": return Route.EXPMEM;
            case "/_plan_gate": return Route.PLAN_GATE;
            case "/_env": case "/_env/mode": case "/_env/root": case "/_env/shizuku":
            case "/_env/shizuku-open": case "/_env/allfiles": case "/_env/restart":
                return Route.ENV;
            case "/_skills": case "/_skills/toggle": return Route.SKILLS;
            case "/_plugins": case "/_plugins/state": case "/_plugins/enable": case "/_plugins/restart":
                return Route.PLUGINS;
            case "/_connectors": case "/_connectors/status": case "/_connectors/test":
            case "/_connectors/openPortal": case "/_connectors/oauth/start":
            case "/_connectors/oauth/manual": case "/_connectors/oauth/logout":
            case "/_connectors/syncMcp": case "/_connectors/explain": case "/_connectors/clear":
            case "/_connectors/off": case "/_connectors/save":
                return Route.CONNECTORS;
            case "/_vscreen": case "/_vscreen/start": case "/_vscreen/stop": case "/_vscreen/create":
            case "/_vscreen/status": case "/_vscreen/close": case "/_vscreen/launch": case "/_vscreen/see":
            case "/_vscreen/shot": case "/_vscreen/key": case "/_vscreen/swipe": case "/_vscreen/tap":
            case "/_vscreen/text": case "/_vscreen/kill":
                return Route.VSCREEN;
            case "/_adb": case "/_adb/status": case "/_adb/pair": case "/_adb/discover":
            case "/_adb/pairNotify": case "/_adb/pairNotifyCancel": case "/_adb/connect":
            case "/_adb/stop": case "/_adb/identity": case "/_adb/shell":
                return Route.ADB;
            default: return Route.UNKNOWN;
        }
    }

    // 0 表示允许。公开的静态资源中没有口令，OAuth 仅经独立的回调处理器。
    int authorize(GatewayRequest r, Route route, int port) {
        if (!r.localHost(port)) return 403;
        if (route == Route.STATIC) return "GET".equals(r.method) ? 0 : 405;
        String origin = r.headers.get("origin");
        String site = r.headers.get("sec-fetch-site");
        if (origin != null && !origin.equalsIgnoreCase("http://" + r.headers.get("host"))) return 403;
        if (site != null && !"same-origin".equals(site) && !"none".equals(site)) return 403;
        String key = r.headers.get("x-wb-token");
        switch (route) {
            case PROXY:
                if ("/api/v1/auth/account/logout".equals(r.path)) {
                    if (!"POST".equals(r.method)) return 405;
                    return matches(app, key) ? 0 : 401;
                }
                break;
            case OPENAI:
                String auth = r.headers.get("authorization");
                return auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)
                        && matches(openai, auth.substring(7).trim()) ? 0 : 401;
            case EXEC: return matches(exec, key) ? 0 : 403;
            case EXPMEM: return matches(exec, key) ? 0 : 403;
            case PLAN_GATE: return matches(exec, key) ? 0 : 403;
            case MCP: return matches(mcp, key) ? 0 : 401;
            case MEMORY_MCP: return matches(memoryMcp, key) ? 0 : 401;
            case UNKNOWN: return 404;
            case VSCREEN:
                if (matches(exec, key)) return 0;
                break;
            case ADB:
                if ("/_adb/shell".equals(r.path)) return matches(exec, key) ? 0 : 403;
                break;
            default: break;
        }
        if (matches(app, key)) return 0;
        if (route != Route.CONNECTORS && !(route == Route.CONFIG && !"GET".equals(r.method))
                && webKey(key)) return 0;
        return 401;
    }
}
