package com.ljk.wbmobile;

import static org.junit.Assert.*;

import org.junit.Test;

/** 敏感信息哨兵 & 绝对坐标清洗的纯函数单测。 */
public class MemoryGuardTest {

    @Test public void detectsSecrets() {
        assertTrue(MemoryGuard.looksSecret("记住验证码是 123456"));
        assertTrue(MemoryGuard.looksSecret("密码是 Abc12345"));
        assertTrue(MemoryGuard.looksSecret("password: hunter2xyz"));
        assertTrue(MemoryGuard.looksSecret("token=abcd1234efgh"));
        assertTrue(MemoryGuard.looksSecret("Cookie: sessionid=abc123456"));
        assertTrue(MemoryGuard.looksSecret("卡号 6222021234567890123"));
        assertTrue(MemoryGuard.looksSecret("身份证 11010519491231002X"));
        assertTrue(MemoryGuard.looksSecret("sk-1234567890abcdefgh"));
    }

    @Test public void normalTextsPass() {
        assertFalse(MemoryGuard.looksSecret("以后打包只要 ARM64"));
        assertFalse(MemoryGuard.looksSecret("登录密码不要外发"));
        assertFalse(MemoryGuard.looksSecret("这个 token 过期了就重新登录"));
        assertFalse(MemoryGuard.looksSecret("报告用 Word，12 号字"));
        assertFalse(MemoryGuard.looksSecret(""));
        assertFalse(MemoryGuard.looksSecret(null));
    }

    @Test public void detectsAbsoluteCoords() {
        assertTrue(MemoryGuard.hasAbsoluteCoords("点击(123, 456)"));
        assertTrue(MemoryGuard.hasAbsoluteCoords("点（88，99）"));
        assertTrue(MemoryGuard.hasAbsoluteCoords("x=10, y=20"));
        assertTrue(MemoryGuard.hasAbsoluteCoords("坐标(300,400)"));
        assertTrue(MemoryGuard.hasAbsoluteCoords("点击 123,456 打开"));
        assertFalse(MemoryGuard.hasAbsoluteCoords("点击右上角齿轮"));
        assertFalse(MemoryGuard.hasAbsoluteCoords(""));
    }

    @Test public void stripsAbsoluteCoordsToSemanticPlaceholder() {
        assertEquals("点击（按语义定位）打开设置", MemoryGuard.stripAbsoluteCoords("点击(123, 456)打开设置"));
        assertEquals("点（按语义定位）", MemoryGuard.stripAbsoluteCoords("点（88，99）"));
        assertEquals("滑动（按语义定位）列表", MemoryGuard.stripAbsoluteCoords("滑动 10,20 列表"));
        assertEquals("点击右上角齿轮", MemoryGuard.stripAbsoluteCoords("点击右上角齿轮"));
    }

    @Test public void headersAndQuotedSecretsAreBlocked() {
        org.junit.Assert.assertTrue(MemoryGuard.looksSecret("Cookie: a=abc"));
        org.junit.Assert.assertTrue(MemoryGuard.looksSecret("{\"password\":\"abc\"}"));
        org.junit.Assert.assertTrue(MemoryGuard.looksSecret("Authorization: Basic Zm9v"));
    }
}
