package com.ljk.wbmobile;

import static org.junit.Assert.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class UpdateCheckerTest {
    private static JSONObject asset(String name, String url) throws Exception {
        return new JSONObject().put("name", name).put("browser_download_url", url).put("size", 50228864);
    }

    private static JSONObject release(String tag, boolean draft, String body, JSONArray assets) throws Exception {
        return new JSONObject().put("tag_name", tag).put("draft", draft).put("prerelease", true)
                .put("name", tag).put("body", body).put("assets", assets)
                .put("html_url", "https://github.com/lujiankai/wbmobile/releases/tag/" + tag)
                .put("published_at", "2026-12-27T02:40:00Z");
    }

    private static String body(int code) {
        return "Android 8.0+ · arm64-v8a · versionCode " + code + "\n\n"
                + "## 简体中文\n\n- **启动检查更新**：打开应用自动检查。\n- 点击[立即更新](https://github.com/lujiankai/wbmobile/releases)下载。\n\n"
                + "## English\n\n- **Update check on launch**: checks when you open the app.\n\n"
                + "## 日本語\n\n- **起動時に更新確認**：アプリを開くと確認します。\n\n"
                + "## 한국어\n\n- **시작 시 업데이트 확인**: 앱을 열면 확인합니다.\n\n"
                + "## SHA-256\n\n`aaaaaaaaaaaaaaaa`\n";
    }

    @Test public void picksHighestVersionCodeAndExtractsAllLanguages() throws Exception {
        JSONArray list = new JSONArray()
                .put(release("v2.0.0-alpha85", true, body(187), new JSONArray()
                        .put(asset("wb-2.0.0-alpha85-arm64.apk",
                                "https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha85/wb.apk"))))
                .put(release("v2.0.0-alpha84", false, body(186), new JSONArray()
                        .put(asset("notes.txt", "https://example.com/notes.txt"))
                        .put(asset("wb-2.0.0-alpha84-arm64.apk",
                                "https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha84/wb-2.0.0-alpha84-arm64.apk"))))
                .put(release("v2.0.0-alpha83", false, body(185), new JSONArray()
                        .put(asset("wb-2.0.0-alpha83-arm64.apk",
                                "https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha83/wb-2.0.0-alpha83-arm64.apk"))));
        JSONObject r = UpdateChecker.parseReleases(list.toString(), 185, "zh");
        assertTrue(r.getBoolean("hasUpdate"));
        assertEquals(186, r.getInt("versionCode"));
        assertEquals("2.0.0-alpha84", r.getString("versionName"));
        assertEquals("wb-2.0.0-alpha84-arm64.apk",
                r.getString("downloadUrl").substring(r.getString("downloadUrl").lastIndexOf('/') + 1));
        String zh = r.getString("notes");
        assertTrue(zh.contains("启动检查更新"));
        assertTrue(zh.contains("立即更新"));
        assertFalse(zh.contains("**"));
        assertFalse(zh.contains("https://"));
        assertFalse(zh.contains("Update check on launch"));
        // 本机已是 186：不再提示
        assertFalse(UpdateChecker.parseReleases(list.toString(), 186, "zh").getBoolean("hasUpdate"));
        // 各语言章节
        assertTrue(UpdateChecker.parseReleases(list.toString(), 185, "en").getString("notes")
                .contains("Update check on launch"));
        assertTrue(UpdateChecker.parseReleases(list.toString(), 185, "ja").getString("notes")
                .contains("起動時に更新確認"));
        assertTrue(UpdateChecker.parseReleases(list.toString(), 185, "ko").getString("notes")
                .contains("시작 시 업데이트 확인"));
    }

    @Test public void ignoresDraftMissingApkMissingCodeAndUntrustedUrl() throws Exception {
        JSONArray list = new JSONArray()
                .put(release("v2.0.0-alpha90", true, body(190), new JSONArray()
                        .put(asset("wb.apk", "https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha90/wb.apk"))))
                .put(release("v2.0.0-alpha87", false, "no code here", new JSONArray()
                        .put(asset("wb.apk", "https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha87/wb.apk"))))
                .put(release("v2.0.0-alpha88", false, body(188), new JSONArray()))
                .put(release("v2.0.0-alpha89", false, body(189), new JSONArray()
                        .put(asset("wb.apk", "https://evil.example.com/lujiankai/wbmobile/releases/wb.apk"))));
        JSONObject none = UpdateChecker.parseReleases(list.toString(), 186, "zh");
        assertFalse(none.getBoolean("hasUpdate"));
        // 不可信链接的 Release 被忽略后，只剩无 APK / 无版本号的条目
        assertFalse(UpdateChecker.parseReleases(list.toString(), 100, "zh").getBoolean("hasUpdate"));
        assertEquals(-1, UpdateChecker.extractVersionCode("no version here"));
        assertEquals(190, UpdateChecker.extractVersionCode("versionCode 190"));
    }

    @Test public void fallbackNotesRemoveMetaAndShaSection() {
        String raw = body(186) + "\n## 未知章节\n\n- some notes\n";
        String notes = UpdateChecker.extractNotes(raw, "fr");
        assertFalse(notes.contains("Android 8.0+"));
        assertFalse(notes.contains("aaaaaaaaaaaaaaaa"));
        assertTrue(notes.contains("启动检查更新"));
        assertTrue(notes.contains("some notes"));
        assertTrue(UpdateChecker.stripMarkdown("- **粗体** 与 `代码`\n\n\n- 第二项").startsWith("• 粗体 与 代码"));
        // 缺失章节时回退全文；空的说明返回空字符串
        assertEquals("", UpdateChecker.extractNotes("", "zh"));
    }

    @Test public void updateUrlMustBeHttpsGithubRepoRelease() {
        assertTrue(UpdateChecker.trustedUpdateUrl(
                "https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha84/wb-2.0.0-alpha84-arm64.apk"));
        assertTrue(UpdateChecker.trustedUpdateUrl(
                "https://github.com/lujiankai/wbmobile/releases/tag/v2.0.0-alpha84"));
        assertFalse(UpdateChecker.trustedUpdateUrl("http://github.com/lujiankai/wbmobile/releases/download/x.apk"));
        assertFalse(UpdateChecker.trustedUpdateUrl("https://evil.com/lujiankai/wbmobile/releases/download/x.apk"));
        assertFalse(UpdateChecker.trustedUpdateUrl("https://github.com/other/repo/releases/download/x.apk"));
        assertFalse(UpdateChecker.trustedUpdateUrl(null));
        assertFalse(UpdateChecker.trustedUpdateUrl(""));
    }

    @Test public void onlyCompleteCompatibleApks() throws Exception {
        JSONArray a = new JSONArray()
                .put(asset("wb-arm64.apk", "x").put("size", 0))
                .put(asset("wb-arm64.apk", "x").put("state", "starter"))
                .put(asset("wb-x86_64.apk", "x")).put(asset("wb-armeabi-v7a.apk", "x"));
        assertNull(UpdateChecker.pickApk(a));
        a.put(asset("wb-universal.apk", "ok").put("state", "uploaded"));
        assertEquals("ok", UpdateChecker.pickApk(a).getString("browser_download_url"));
    }

}
