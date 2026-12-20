package com.ljk.wbmobile;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 在获准分享的正文中选择相关事实。预览、提交和工具共用选择规则。 */
final class LegacyMemoryText {
    private LegacyMemoryText() {}

    private static final Pattern TITLE = Pattern.compile("^#{1,6}\\s+(.+)$");
    private static final Pattern BULLET = Pattern.compile("^(?:[-*+]\\s+|\\d+[.)]\\s+)");
    private static final Pattern PART = Pattern.compile("[^\\r\\n。！？；]+[。！？；]?");
    private static final Pattern INDEX_LINK = Pattern.compile(
            "(?i)\\[([^\\]\\r\\n]{1,256})\\]\\(\\s*<?[^)\\r\\n]{1,1024}\\.md(?:[#?][^)\\r\\n]*)?>?\\s*\\)");
    private static final int LIMIT = 100;

    static boolean applies(MemoryRanking.Item it) {
        return (it.shareBody != null ? it.shareBody : "legacy".equals(it.source)) && !"exp".equals(it.type)
                && it.body != null && !it.body.isEmpty();
    }

    // 同一文档可能先问构建参数，再问发布渠道。仅对选中的片段去重。
    static String fingerprint(MemoryRanking.Item it, String line) {
        if (!applies(it) || line.equals(MemoryRanking.buildLine(it))) return "";
        return LegacyMemoryScanner.sha256(line.getBytes(StandardCharsets.UTF_8));
    }

    static String select(MemoryRanking.Item it, Set<String> terms) {
        String summary = cleanLink(it.summary == null ? "" : it.summary);
        if (!applies(it)) return summary;
        boolean legacy = "legacy".equals(it.source);
        // 单主题笔记常常把主题写在摘要或文件名里，正文只有具体参数。
        // 文件名只用本地已导入条目的短标签，不跟随 Markdown 链接，也不访问原路径。
        String topic = legacy ? it.tags : summary;
        if (topic == null || (legacy && !topic.matches("[\\p{L}\\p{N} _-]{2,64}"))) topic = "";
        if (legacy) topic = topic.replaceFirst("(?i)^(reference|feedback|project|user)[_-]", "");
        String label = topicHits(topic, terms) > 0 ? MemoryRanking.oneLine(topic, 24) : "";
        String fragment = terms.isEmpty() ? null : passage(it.body, terms, label);
        if (legacy || summary == null) return fragment;
        if (fragment == null || summary.contains(fragment)) return summary;
        String prefix = MemoryRanking.oneLine(summary, 24);
        if (fragment.contains(summary) || fragment.startsWith(prefix + " · ")) return fragment;
        return prefix + " · " + fragment;
    }

    // 索引只能指向旧文件，不能作为一条事实发送给模型。
    private static String cleanLink(String line) {
        Matcher link = INDEX_LINK.matcher(line);
        if (!link.find()) return line;
        String fact = link.replaceAll("").replaceFirst("^[\\s*+\\-—–:：>#|]+", "").trim();
        if (fact.length() < 4) return null;
        return link.replaceAll("$1");
    }

    private static String passage(String body, Set<String> terms, String topic) {
        String best = null, heading = topic, fence = "";
        int bestScore = 0;
        boolean metadata = false, comment = false;
        for (int pos = 0; pos < body.length(); ) {
            int end = body.indexOf('\n', pos);
            if (end < 0) end = body.length();
            String line = body.substring(pos, end).trim();
            if (pos == 0 && line.startsWith("\ufeff")) line = line.substring(1).trim();
            boolean first = pos == 0;
            pos = end + 1;
            if (line.isEmpty()) continue;
            if (metadata || (first && line.equals("---"))) {
                metadata = first || !(line.equals("---") || line.equals("..."));
                continue;
            }
            if (!fence.isEmpty()) {
                if (line.startsWith(fence)) fence = "";
                continue;
            }
            if (comment || line.contains("<!--")) {
                comment = !line.contains("-->");
                continue;
            }
            if (line.startsWith("~~~") || line.startsWith("```")) {
                fence = line.substring(0, 3);
                continue;
            }
            line = cleanLink(line);
            if (line == null) continue;
            Matcher title = TITLE.matcher(line);
            if (title.matches()) {
                heading = MemoryRanking.oneLine(title.group(1), 32);
                if (topicHits(heading, terms) == 0 && !topic.isEmpty()) heading = topic;
                continue;
            }
            line = BULLET.matcher(line).replaceFirst("");
            Matcher part = PART.matcher(line);
            while (part.find()) {
                String sentence = part.group().trim();
                if (sentence.isEmpty() || MemoryGuard.excludeTurn(sentence)) continue;
                // 长段落按固定窗口检索，避免截掉段尾事实，也避免把整篇送入上下文。
                for (int start = 0; start < sentence.length(); ) {
                    int stop = Math.min(sentence.length(), start + LIMIT);
                    if (stop < sentence.length() && Character.isHighSurrogate(sentence.charAt(stop - 1))) stop--;
                    String text = sentence.substring(start, stop).trim();
                    String label = heading.isEmpty() || text.startsWith(heading) ? "" : heading;
                    int textHits = hits(text, terms);
                    int score = textHits * 3 + topicHits(label, terms) * 2;
                    if (score > bestScore && !text.isEmpty()) {
                        String candidate = label.isEmpty() ? text : label + " · " + text;
                        if (!MemoryGuard.excludeTurn(candidate)) {
                            best = candidate;
                            bestScore = score;
                        }
                    }
                    if (stop == sentence.length()) break;
                    start = stop - 32;
                    if (Character.isLowSurrogate(sentence.charAt(start))) start++;
                }
            }
        }
        return best;
    }

    private static int topicHits(String text, Set<String> terms) {
        if (text.isEmpty() || "memory".equalsIgnoreCase(text)) return 0;
        return hits(text, terms, true);
    }

    private static int hits(String text, Set<String> terms) {
        return hits(text, terms, false);
    }

    private static int hits(String text, Set<String> terms, boolean topic) {
        if (text.isEmpty()) return 0;
        String lower = text.toLowerCase(Locale.ROOT);
        int hits = 0;
        for (String term : terms) {
            if (topic && ("记忆".equals(term) || "记住".equals(term) || "memory".equals(term))) continue;
            if (lower.contains(term)) {
                hits += 2;
            } else {
                for (String variant : MemoryRanking.variants(term)) {
                    if (lower.contains(variant)) {
                        hits++;
                        break;
                    }
                }
            }
        }
        return hits;
    }
}
