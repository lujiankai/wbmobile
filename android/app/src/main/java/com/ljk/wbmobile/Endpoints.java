package com.ljk.wbmobile;

import java.net.URI;
import java.util.Locale;

final class Endpoints {
    private Endpoints() {}

    // 只接受一个完整的 origin。禁止用户信息、路径和会被不同 URL 解析器歧义处理的地址。
    static String base(String value, int defaultPort) {
        String raw = value == null ? "" : value.trim();
        if (raw.isEmpty() || defaultPort < 1 || defaultPort > 65535) return null;
        boolean explicit = raw.contains("://");
        try {
            URI uri = new URI(explicit ? raw : "https://" + raw);
            String host = uri.getHost();
            if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || !uri.getRawPath().matches("/*")
                    || uri.getRawAuthority().endsWith(":") || host.contains("%")) return null;
            host = host.toLowerCase(Locale.ROOT);
            if ("localhost".equals(host)) host = "127.0.0.1";
            boolean local = "127.0.0.1".equals(host) || "[::1]".equals(host);
            String scheme = explicit ? uri.getScheme().toLowerCase(Locale.ROOT)
                    : (local ? "http" : "https");
            if (!"https".equals(scheme) && !(local && "http".equals(scheme))) return null;
            int port = uri.getPort();
            if (port == 0 || port > 65535) return null;
            if (!explicit && port < 0 && (host.startsWith("[") || host.matches("[0-9.]+"))) {
                port = defaultPort;
            }
            return scheme + "://" + host + (port < 0 ? "" : ":" + port);
        } catch (Exception invalid) {
            return null;
        }
    }

    static boolean loginAllowed(String url) {
        if (url == null) return false;
        try {
            URI u = new URI(url);
            if (!"https".equalsIgnoreCase(u.getScheme()) || u.getRawUserInfo() != null
                    || u.getHost() == null || (u.getPort() != -1 && u.getPort() != 443)) return false;
            // 内嵌页用于引擎账号登录，飞书授权另走系统浏览器。
            // workbuddy.ai 是国际版（Google / GitHub）登录页；wxmpurl.cn / wxaurl.cn 是微信
            // 小程序 URL Link 托管页，页面会跳到 weixin:// 由本 Activity 交给系统拉起微信。
            switch (u.getHost().toLowerCase(Locale.ROOT)) {
                case "www.workbuddy.cn": case "workbuddy.cn": case "wb.tencentbuddy.com":
                case "copilot.tencent.com": case "www.codebuddy.cn": case "codebuddy.cn":
                case "codebuddy.ai": case "www.codebuddy.ai": case "code.codebuddy.ai":
                case "www.workbuddy.ai": case "workbuddy.ai":
                case "wxmpurl.cn": case "www.wxmpurl.cn": case "wxaurl.cn": case "www.wxaurl.cn":
                case "accounts.feishu.cn": case "open.feishu.cn": case "open.weixin.qq.com":
                case "graph.qq.com": case "xui.ptlogin2.qq.com": case "accounts.google.com":
                case "github.com": case "login.microsoftonline.com":
                    return true;
                default: return false;
            }
        } catch (Exception invalid) {
            return false;
        }
    }

    /**
     * 微信小程序授权协议（weixin://dl/business/...）。
     * 这类地址不能交给 WebView，必须由 LoginActivity 转成系统 Intent 拉起微信客户端。
     */
    static boolean wechatScheme(String url) {
        if (url == null) return false;
        try {
            URI u = new URI(url);
            return "weixin".equalsIgnoreCase(u.getScheme()) && u.getRawUserInfo() == null;
        } catch (Exception invalid) {
            return false;
        }
    }

    /**
     * 授权完成后是否落在产品域名上（且不再处于 /login、/oauth 路径）。
     * 仅用于 LoginActivity 的“已登录”提示：Google / GitHub / 微信 URL Link 等中间跳转不算。
     */
    static boolean loginLanding(String url) {
        if (url == null) return false;
        try {
            URI u = new URI(url);
            if (!"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null
                    || u.getRawUserInfo() != null) return false;
            String path = u.getPath() == null ? "" : u.getPath();
            if (path.contains("/login") || path.contains("/oauth")) return false;
            String host = u.getHost().toLowerCase(Locale.ROOT);
            for (String h : new String[]{
                    "www.workbuddy.cn", "workbuddy.cn", "www.workbuddy.ai", "workbuddy.ai",
                    "www.codebuddy.cn", "codebuddy.cn", "codebuddy.ai", "www.codebuddy.ai",
                    "wb.tencentbuddy.com", "copilot.tencent.com", "staging-copilot.tencent.com"}) {
                if (host.equals(h) || host.endsWith("." + h)) return true;
            }
            return false;
        } catch (Exception invalid) {
            return false;
        }
    }
}
