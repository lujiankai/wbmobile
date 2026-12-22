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

    @Test public void negatedMemoryInstructionsWithInterposedWordsAreExcluded() {
        for (String t : new String[]{
                "不要把刚才说的记下来", "别把我说的记住", "我不希望你记住这件事",
                "千万别把我刚才说的记下来", "这段对话不要保存到记忆里", "下次别用记忆回答我",
                "这次不要使用智能记忆，打包应用", "禁止将对话写入记忆", "别再查询我的记忆了",
                "不需要记住这些", "不用记了"}) {
            assertTrue(t, MemoryGuard.excludeTurn(t));
        }
        for (String t : new String[]{
                "特别记录一下这个实验的结果", "别人记住的方法挺好的", "别的功能要记住",
                "识别一下界面", "不要用旧版本", "我不得不记住这个密码", "这只是识别记录",
                "请记住：每次只编译 ARM64"}) {
            assertFalse(t, MemoryGuard.excludeTurn(t));
        }
    }

    @Test public void englishCopulaCredentialPhrasesAreBlocked() {
        for (String t : new String[]{
                "my password is hunter2", "password is 12345678", "the token is abcdef123456",
                "the api key is abcdef1234567890", "session_id is abc12345",
                "记住我的 password is hunter2"}) {
            assertTrue(t, MemoryGuard.looksSecret(t));
        }
        assertFalse(MemoryGuard.looksSecret("登录密码不要外发"));
        assertFalse(MemoryGuard.looksSecret("这个 token 过期了就重新登录"));
    }

    @Test public void headersAndQuotedSecretsAreBlocked() {
        org.junit.Assert.assertTrue(MemoryGuard.looksSecret("Cookie: a=abc"));
        org.junit.Assert.assertTrue(MemoryGuard.looksSecret("{\"password\":\"abc\"}"));
        org.junit.Assert.assertTrue(MemoryGuard.looksSecret("Authorization: Basic Zm9v"));
    }
}
