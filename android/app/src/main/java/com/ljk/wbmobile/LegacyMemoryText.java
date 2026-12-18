package com.ljk.wbmobile;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 从导入的 Markdown 正文中选择一条相关事实。保留原文，预览和提交使用同一算法。 */
final class LegacyMemoryText {
    private LegacyMemoryText() {}

    private static final Pattern TITLE = Pattern.compile("^#{1,6}\\s+(.+)$");
    private static final Pattern BULLET = Pattern.compile("^(?:[-*+]\\s+|\\d+[.)]\\s+)");
    private static final Pattern PART = Pattern.compile("[^\\r\\n。！？；]+[。！？；]?");
    private static final int LIMIT = 100;

    static boolean applies(MemoryRanking.Item it) {
        return "legacy".equals(it.source) && !"exp".equals(it.type)
                && it.body != null && !it.body.isEmpty();
    }

    // 同一文档可能先问构建参数，再问发布渠道。仅对选中的片段去重。
    static String fingerprint(MemoryRanking.Item it, String line) {
        if (!applies(it) || line.equals(MemoryRanking.buildLine(it))) return "";
        return LegacyMemoryScanner.sha256(line.getBytes(StandardCharsets.UTF_8));
    }

    static String select(MemoryRanking.Item it, Set<String> terms) {
        if (!applies(it)) return it.summary;
        if (terms.isEmpty()) return null;
        String best = null, heading = "", fence = "";
        int bestScore = 0;
        boolean metadata = false, comment = false;
        String body = it.body;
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
            Matcher title = TITLE.matcher(line);
            if (title.matches()) {
                heading = MemoryRanking.oneLine(title.group(1), 32);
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
                    int score = hits(text, terms) * 3 + hits(label, terms) * 2;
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

    private static int hits(String text, Set<String> terms) {
        if (text.isEmpty()) return 0;
        String lower = text.toLowerCase(Locale.ROOT);
        int hits = 0;
        for (String term : terms) {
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
