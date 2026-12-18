package com.ljk.wbmobile;

import java.net.URI;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 单次浏览器授权。进程重启、配置变化或发起新授权都会使上一次请求失效。 */
final class OAuthState {
    static final long TTL = TimeUnit.MINUTES.toNanos(5);
    private String nonce, client, target;
    private long issued;

    synchronized String start(String clientId, String redirect, long now) {
        nonce = GatewayPolicy.randomToken();
        client = clientId;
        target = redirect;
        issued = now;
        return nonce;
    }

    synchronized void clear() { nonce = client = target = null; }

    synchronized boolean consume(String state, String clientId, String redirect, long now) {
        if (!GatewayPolicy.matches(nonce, state) || !client.equals(clientId) || !target.equals(redirect)
                || now - issued < 0 || now - issued >= TTL) return false;
        clear();
        return true;
    }

    static boolean validRedirect(String value, int fixed, int gateway) {
        try {
            URI u = new URI(value);
            return "http".equals(u.getScheme()) && "127.0.0.1".equals(u.getHost())
                    && u.getRawUserInfo() == null && u.getRawQuery() == null && u.getRawFragment() == null
                    && u.getPort() > 0 && (u.getPort() == fixed || u.getPort() == gateway)
                    && u.getRawPath().matches("/[A-Za-z0-9_./-]*|") && !u.getRawPath().contains("..");
        } catch (Exception invalid) { return false; }
    }

    static Map<String, String> query(String raw) throws GatewayRequest.Invalid {
        Map<String, String> values = new HashMap<>();
        try {
            for (String part : raw.substring(raw.startsWith("?") ? 1 : 0).split("&")) {
                String[] pair = part.split("=", 2);
                String k = URLDecoder.decode(pair[0], "UTF-8");
                String v = pair.length == 2 ? URLDecoder.decode(pair[1], "UTF-8") : "";
                if (values.put(k, v) != null) throw new IllegalArgumentException();
            }
        } catch (Exception invalid) { throw new GatewayRequest.Invalid(400); }
        return values;
    }
}
