package com.ljk.wbmobile;

/** Per-login state. Keep the link in memory only. An accepted Intent is not a successful launch. */
final class WechatHandoff {
    static final long RETRY_MS = 1800;
    private static final long LINK_LIFETIME_MS = 120_000;

    enum Decision { LAUNCH, DUPLICATE, BLOCKED, EXPIRED }

    private String source;
    private String pending;
    private long receivedAt;
    private long attemptedAt;
    private boolean waiting;

    void navigate(String page) {
        source = Endpoints.loginAllowed(page) ? page : null;
        pending = null;
        waiting = false;
    }

    Decision accept(String url, boolean mainFrame, long now) {
        if (!Endpoints.allowWechatLaunch(source, url, mainFrame)) return Decision.BLOCKED;
        if (url.equals(pending) && now - attemptedAt < RETRY_MS) return Decision.DUPLICATE;
        pending = url;
        receivedAt = now;
        return retry(now);
    }

    Decision retry(long now) {
        if (pending == null || now - receivedAt >= LINK_LIFETIME_MS) {
            pending = null;
            waiting = false;
            return Decision.EXPIRED;
        }
        if (waiting && now - attemptedAt < RETRY_MS) return Decision.DUPLICATE;
        attemptedAt = now;
        waiting = true;
        return Decision.LAUNCH;
    }

    String target() { return pending; }

    boolean timeout(long now) {
        if (!waiting || now - attemptedAt < RETRY_MS) return false;
        waiting = false;
        return true;
    }

    void stopWaiting() { waiting = false; }
}
