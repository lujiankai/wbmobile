package com.ljk.wbmobile;

import static org.junit.Assert.*;
import static com.ljk.wbmobile.WechatHandoff.Decision.*;
import org.junit.Test;

public class WechatHandoffTest {
    private static final String SOURCE = "https://www.workbuddy.cn/login/";
    private static final String LINK = "weixin://dl/business/?t=test-only";

    @Test public void silentLaunchWithoutPauseAllowsManualAndPageRetry() {
        WechatHandoff h = new WechatHandoff();
        h.navigate(SOURCE);
        assertEquals(LAUNCH, h.accept(LINK, true, 0));
        assertEquals(DUPLICATE, h.accept(LINK, true, 10));
        assertFalse(h.timeout(500));
        assertTrue(h.timeout(1800));
        assertEquals(LAUNCH, h.retry(1801));
        assertEquals(LINK, h.target());
        assertEquals(LAUNCH, h.accept(LINK, true, 4000));
    }

    @Test public void returnsFailuresAndExpiryAreRetryableWithoutAutomaticLoops() {
        WechatHandoff h = new WechatHandoff();
        h.navigate("https://wxaurl.cn/test");
        assertEquals(LAUNCH, h.accept(LINK, true, 0));
        h.stopWaiting();
        assertFalse(h.timeout(2100));
        assertEquals(LAUNCH, h.retry(2500));
        assertEquals(EXPIRED, h.retry(120000));
        assertNull(h.target());
        assertEquals(LAUNCH, h.accept(LINK, true, 120100));
    }

    @Test public void neverRetainUntrustedSubframeOrCrossNavigationLinks() {
        WechatHandoff h = new WechatHandoff();
        h.navigate(SOURCE);
        assertEquals(BLOCKED, h.accept(LINK, false, 0));
        assertEquals(BLOCKED, h.accept("weixin://unrelated/", true, 0));
        assertNull(h.target());
        assertEquals(LAUNCH, h.accept(LINK, true, 0));
        h.navigate("https://github.com/login");
        assertNull(h.target());
        assertEquals(EXPIRED, h.retry(2000));
        assertEquals(BLOCKED, h.accept(LINK, true, 3000));
    }
}
