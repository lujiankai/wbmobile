package com.ljk.wbmobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 启动时检查 GitHub Release 的新版本信息。
 *
 * 版本判定以 versionCode 为准：Release 说明首行包含 `versionCode N`（发布模板约定），
 * 远程最大 versionCode 大于本机已安装的 versionCode 才提示更新。
 * 更新内容按当前界面语言从 Release 说明的 `## 简体中文 / English / 日本語 / 한국어`
 * 段落中提取，去掉 Markdown 标记后以纯文本展示。
 * 只读取公开 Release 列表，不上传任何用户信息；网络失败静默返回无更新。
 */
final class UpdateChecker {
    private UpdateChecker() {}

    static final String RELEASES_API =
            "https://api.github.com/repos/lujiankai/wbmobile/releases?per_page=10";
    static final String DOWNLOAD_PREFIX =
            "https://github.com/lujiankai/wbmobile/releases/";
    private static final Pattern VERSION_CODE = Pattern.compile("(?i)versionCode\\s*(\\d+)");

    /** 合并列表里所有非草稿 Release，选 versionCode 最大的带 APK 资产的版本。 */
    static JSONObject parseReleases(String text, int currentCode, String lang) throws Exception {
        JSONArray arr = new JSONArray(text == null ? "[]" : text);
        JSONObject best = null;
        JSONObject bestAsset = null;
        int bestCode = -1;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject rel = arr.optJSONObject(i);
            if (rel == null || rel.optBoolean("draft", false)) continue;
            String body = rel.optString("body", "");
            int code = extractVersionCode(body);
            if (code <= 0) continue;
            JSONObject asset = pickApk(rel.optJSONArray("assets"));
            if (asset == null) continue;
            String url = asset.optString("browser_download_url", "");
            if (!trustedUpdateUrl(url)) continue;
            if (code > bestCode) {
                best = rel;
                bestAsset = asset;
                bestCode = code;
            }
        }
        if (best == null || bestAsset == null) return new JSONObject().put("hasUpdate", false);
        String tag = best.optString("tag_name", "").trim();
        String name = tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
        if (name.isEmpty()) name = best.optString("name", "").trim();
        return new JSONObject()
                .put("hasUpdate", bestCode > currentCode)
                .put("versionCode", bestCode)
                .put("versionName", name)
                .put("notes", extractNotes(best.optString("body", ""), lang))
                .put("downloadUrl", bestAsset.optString("browser_download_url", ""))
                .put("sizeBytes", bestAsset.optLong("size", 0))
                .put("htmlUrl", best.optString("html_url", ""))
                .put("publishedAt", best.optString("published_at", ""));
    }

    /** 网络检查：失败、超时或非 200 都返回 hasUpdate=false（不打扰用户）。 */
    static JSONObject fetch(int currentCode, String lang) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(RELEASES_API);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "WorkBuddy-Mobile");
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            int status = conn.getResponseCode();
            if (status != 200) return noUpdate();
            String body;
            try (InputStream in = conn.getInputStream()) {
                body = readAll(in);
            }
            return parseReleases(body, currentCode, lang == null ? "" : lang);
        } catch (Throwable ignored) {
            return noUpdate();
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    static JSONObject noUpdate() {
        try {
            return new JSONObject().put("hasUpdate", false);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    static int extractVersionCode(String body) {
        if (body == null) return -1;
        Matcher m = VERSION_CODE.matcher(body);
        if (!m.find()) return -1;
        try {
            int v = Integer.parseInt(m.group(1));
            return v > 0 ? v : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 只接受上传完成、正大小、明确匹配 arm64-v8a 或标注 universal 的 APK。
     * 架构不符、上传未完成（starter）或大小为 0 的包不推荐，避免把第一个 APK 当作通用包。
     */
    static JSONObject pickApk(JSONArray assets) {
        if (assets == null) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.optJSONObject(i);
            if (a == null) continue;
            String name = a.optString("name", "").toLowerCase(Locale.ROOT);
            String url = a.optString("browser_download_url", "");
            if (!name.endsWith(".apk") || url.isEmpty()) continue;
            String state = a.optString("state", "uploaded");
            if (!"uploaded".equalsIgnoreCase(state)) continue;
            if (a.optLong("size", 0) <= 0) continue;
            if (!compatibleApk(name)) continue;
            return a;
        }
        return null;
    }

    /** 仅明确标注 arm64/aarch64 或 universal 的安装包可在当前 arm64-v8a 手机上安装。 */
    static boolean compatibleApk(String lowerName) {
        if (lowerName == null) return false;
        String n = lowerName.toLowerCase(Locale.ROOT);
        if (n.contains("arm64") || n.contains("aarch64")) return true;
        if (n.contains("universal")) return true;
        return false;
    }

    /** 只允许 GitHub 仓库自身的 Release 链接，避免被 API 数据里异常链接带到其它站点。 */
    static boolean trustedUpdateUrl(String url) {
        if (url == null) return false;
        try {
            URI u = URI.create(url.trim());
            if (!"https".equalsIgnoreCase(u.getScheme())) return false;
            if (!"github.com".equalsIgnoreCase(u.getHost())) return false;
            String path = u.getPath();
            return path != null && path.startsWith("/lujiankai/wbmobile/releases/");
        } catch (Throwable e) {
            return false;
        }
    }

    /** 按界面语言抽取 Release 说明对应章节；找不到则用去掉元信息与 SHA 段的全文。 */
    static String extractNotes(String body, String lang) {
        if (body == null) return "";
        String[] lines = body.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1);
        String target = sectionName(lang);
        int start = -1;
        int end = lines.length;
        for (int i = 0; i < lines.length; i++) {
            String heading = h2(lines[i]);
            if (heading == null) continue;
            if (start < 0) {
                if (target != null && heading.equalsIgnoreCase(target)) start = i + 1;
            } else {
                end = i;
                break;
            }
        }
        if (start >= 0) {
            StringBuilder b = new StringBuilder();
            for (int i = start; i < end; i++) b.append(lines[i]).append('\n');
            String out = stripMarkdown(b.toString());
            if (!out.isEmpty()) return out;
        }
        // 兜底：跳过首行 meta（Android 8.0+...versionCode）和 SHA-256 段。
        StringBuilder b = new StringBuilder();
        boolean skipSha = false;
        for (int i = 0; i < lines.length; i++) {
            String heading = h2(lines[i]);
            if (heading != null) {
                skipSha = heading.toLowerCase(Locale.ROOT).contains("sha-256");
                if (skipSha) continue;
                b.append(lines[i]).append('\n');
                continue;
            }
            if (i == 0 && lines[i].contains("versionCode")) continue;
            if (!skipSha) b.append(lines[i]).append('\n');
        }
        return stripMarkdown(b.toString());
    }

    private static String sectionName(String lang) {
        String l = lang == null ? "" : lang.toLowerCase(Locale.ROOT);
        if (l.startsWith("zh")) return "简体中文";
        if (l.startsWith("en")) return "English";
        if (l.startsWith("ja")) return "日本語";
        if (l.startsWith("ko")) return "한국어";
        return null;
    }

    private static String h2(String line) {
        if (line == null) return null;
        String t = line.trim();
        if (!t.startsWith("## ") || t.startsWith("###")) return null;
        return t.substring(3).trim();
    }

    /** 把 Release 说明的 Markdown 转成适合弹窗显示的纯文本。 */
    static String stripMarkdown(String s) {
        if (s == null || s.isEmpty()) return "";
        String[] lines = s.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1);
        StringBuilder b = new StringBuilder();
        boolean prevBlank = true;
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                if (!prevBlank) b.append('\n');
                prevBlank = true;
                continue;
            }
            // 标题行保留文字；列表转圆点；链接只保留可读文字。
            line = line.replaceAll("^#{1,6}\\s+", "");
            line = line.replaceAll("^[-*]\\s+", "• ");
            line = line.replaceAll("\\[([^\\]]+)]\\([^)]*\\)", "$1");
            line = line.replace("**", "").replace("__", "").replace("`", "");
            line = line.replaceAll("\\s+$", "");
            if (!line.isEmpty()) {
                b.append(line).append('\n');
                prevBlank = false;
            }
        }
        String out = b.toString().replaceAll("\\n{3,}", "\n\n").trim();
        return out;
    }
}
