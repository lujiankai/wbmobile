package com.ljk.wbmobile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 第二阶段「自动学习」的本地规则引擎（纯 Java，可在 JVM 单测里直接覆盖）。
 *
 * 原则（对应交接书 §6）：
 *   · 只读用户自己发的消息和 App 自己记录的上一轮工具摘要，不读网页/文件/第三方聊天/工具输出正文；
 *   · 不调模型、不每轮总结、不把历史整段发出去；
 *   · 产生的只是「候选」，默认进待确认列表，用户点了确认才进正式记忆；
 *   · 明确要求记住 / 反复纠正 / 重复偏好 / 项目决定 / 有成功证据的操作 五类来源；
 *   · 候选先过 MemoryGuard（凭证/验证码/令牌不入库；经验步骤去掉绝对坐标）。
 */
final class MemoryLearn {
    static final int MAX_TEXT = 500;

    private MemoryLearn() {
    }

    static class Input {
        String text = "";
        String projectId = "";
        List<String> recent = new ArrayList<>();
        boolean prevHadTools = false;
        boolean prevToolsOk = false;
        String prevGoal = "";
        List<String> prevSteps = new ArrayList<>();
    }

    static class Candidate {
        String type = "pref";       // pref | project | exp
        String scope = "user";      // user | project
        String summary = "";
        String body = "";
        String tags = "";
        String factKey = "";
        String reason = "";
        String goal = "";
        String preconditions = "";
        String steps = "";
        String successCriteria = "";
        String appPackage = "";
        String appVersion = "";
    }

    // ------------------------------------------------------------------ 词表

    // Only explicit, directed requests produce a candidate. A recall question is not a request to save.
    private static final Pattern REMEMBER_PREFIX = Pattern.compile(
            "^(?:(?:please\\s+)?(?:remember|memorize)(?:\\s+that)?(?=[\\s,:：])"
            + "|(?:これを)?(?:覚えておいて|覚えて|記憶して)(?:ください|ね)?(?=[\\s、,:：。])"
            + "|기억해(?:\\s*(?:줘요?|주세요|두세요))?(?=[\\s,:：]))[\\s、,:：。]+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern REMEMBER_SUFFIX = Pattern.compile(
            "[\\s、,:：]*(?:(?:と|って)?(?:覚えておいて|覚えて|記憶して)(?:ください|ね)?"
            + "|기억해\\s*(?:줘요?|주세요|두세요|둬))$");
    private static final Pattern PERSISTENT_PREFERENCE = Pattern.compile(
            "^(?:from now on[, ]|always (?:use|write|reply|respond) |今後は|これからは|앞으로는\\s|앞으로 항상\\s)",
            Pattern.CASE_INSENSITIVE);
    private static final String[] REMEMBER_CUES = {
            "记住", "记下来", "记一下", "记着", "别忘了", "要记得", "牢记"};
    private static final String[] FUTURE_CUES = {
            "以后", "今后", "从今以后", "从今往后", "往后", "之后都", "以后都", "下次", "每次", "一律", "统一用", "统一都"};
    private static final String[] FUTURE_BLACKLIST = {
            "以后再说", "下次吧", "以后有空", "下次再", "以后再看", "回头再说", "改天", "以后吧", "下回吧", "下次说"};
    private static final String[] DECISION_WORDS = {
            "决定", "约定", "就这么定", "就用", "选型", "架构", "规范", "统一标准"};
    private static final String[] CORRECTION_CUES = {
            "不对", "错了", "不是这样", "不是这个", "你搞错", "理解错", "我说的是", "我的意思是",
            "不是让你", "不要用", "别用", "不能用", "以后不要", "别再", "应该是", "应该用", "改成", "改为"};
    private static final String[] FIX_CUES = {
            "应该", "要", "用", "别", "不要", "改成", "改为", "不是"};
    private static final String[] PROJECT_DECISION_CUES = {
            "决定", "就这么定", "拍板", "约定", "统一用", "统一为", "统一按照", "统一到", "规范是",
            "技术栈", "架构用", "方案用", "定为"};
    private static final String[] PREFERENCE_CUES = {
            "都要", "都按", "一律", "总是", "一直", "统一", "每次", "别用", "别把", "别再", "别点", "别发",
            "不要", "必须", "优先", "习惯", "喜欢", "我希望", "我要求", "请用", "请都", "尽量", "以后"};
    private static final String[] SENSITIVE_OPS = {
            "支付", "付款", "转账", "发消息", "发送消息", "删除", "卸载", "注销", "退出登录"};

    private static final Set<String> CONFIRM_PHRASES = new HashSet<>(Arrays.asList(
            "对", "对的", "对呀", "好", "好的", "好了", "好吧", "行了", "可以", "可以了", "成功了", "成功",
            "搞定", "完成了", "没问题", "ok", "太好了", "完美", "就这样", "是的", "嗯", "嗯嗯", "赞",
            "厉害", "牛", "成了", "好用"));

    // ------------------------------------------------------------------ 入口

    static List<Candidate> analyze(Input in) {
        List<Candidate> out = new ArrayList<>();
        if (in == null) return out;
        String raw = in.text == null ? "" : in.text.trim();
        if (raw.isEmpty() || raw.startsWith("/")) return out;
        if (raw.length() > MAX_TEXT) return out;
        if (MemoryGuard.excludeTurn(raw)) return out;
        String text = clean(raw);

        Candidate c = explicitRemember(text, in);
        if (c == null) c = correction(text, in);
        if (c == null) c = projectDecision(text, in);
        if (c == null) c = repeatedPreference(text, in);
        if (c == null) c = successEvidence(text, in);
        if (c == null) return out;
        // 候选再兜一次哨兵：凭证/验证码/令牌绝对不入库
        if (MemoryGuard.looksSecret(c.summary + "\n" + c.body + "\n" + c.steps + "\n" + c.goal)) return out;
        out.add(c);
        return out;
    }

    static String clean(String s) {
        String t = s == null ? "" : s.trim();
        t = t.replaceAll("^[\\s,，.。!！?？~～、;；:：]+", "");
        t = t.replaceAll("[\\s,，.。!！?？~～、;；:：]+$", "");
        return t.replaceAll("\\s+", " ");
    }

    private static boolean containsAny(String text, String[] words) {
        for (String w : words) {
            if (text.contains(w)) return true;
        }
        return false;
    }

    private static String stripRememberCue(String text) {
        String t = text;
        t = t.replaceFirst("^(请|你|帮我|麻烦|要|记得)?\\s*(记住|记下来|记一下|记着|别忘了|要记得|牢记)[：:，,\\s]*", "");
        return t.trim();
    }

    private static String scopeFor(Input in) {
        return in.projectId != null && !in.projectId.isEmpty() ? "project" : "user";
    }

    // ------------------------------------------------------------------ 规则 A：明确要求记住

    private static Candidate explicitRemember(String text, Input in) {
        boolean question = in.text.trim().endsWith("?") || in.text.trim().endsWith("？");
        String directed = question ? text : REMEMBER_PREFIX.matcher(text).replaceFirst("");
        if (!question && directed.equals(text)) directed = REMEMBER_SUFFIX.matcher(text).replaceFirst("");
        boolean explicit = !directed.equals(text);
        boolean rememberCue = explicit || containsAny(text, REMEMBER_CUES);
        boolean futureCue = (containsAny(text, FUTURE_CUES) && !containsAny(text, FUTURE_BLACKLIST))
                || (!question && PERSISTENT_PREFERENCE.matcher(text).find());
        if (!rememberCue && !futureCue) return null;

        String summary = explicit ? directed.trim() : rememberCue ? stripRememberCue(text) : text;
        if (explicit && summary.isEmpty()) return null;
        if (summary.isEmpty() || summary.length() > 160) summary = text;
        summary = MemoryRanking.oneLine(summary, 120);
        String substance = summary.replaceAll("[\\p{Punct}\\s，。！？、；：]", "");
        if (substance.length() < 4) return null;

        Candidate c = new Candidate();
        boolean projectBound = in.projectId != null && !in.projectId.isEmpty();
        boolean decisionLike = containsAny(text, DECISION_WORDS) || text.toLowerCase(Locale.ROOT).contains("project ")
                || text.contains("プロジェクト") || text.contains("프로젝트");
        c.type = (projectBound && (decisionLike || text.contains("项目"))) ? "project" : "pref";
        c.scope = scopeFor(in);
        c.summary = summary;
        c.reason = rememberCue ? "明确要求记住（原话触发）" : "带「以后/下次/一律」等长期偏好措辞";
        return c;
    }

    // ------------------------------------------------------------------ 规则 B：纠正

    private static Candidate correction(String text, Input in) {
        if (!containsAny(text, CORRECTION_CUES)) return null;
        if (text.length() < 6) return null;
        // 只有情绪没有“该怎么改”的，不生成候选
        boolean hasFix = false;
        for (String w : FIX_CUES) {
            if (text.contains(w)) {
                hasFix = true;
                break;
            }
        }
        if (!hasFix) return null;
        Candidate c = new Candidate();
        c.type = "pref";
        c.scope = scopeFor(in);
        c.summary = MemoryRanking.oneLine(text, 120);
        c.reason = "疑似纠正（请确认要不要长期记住）";
        return c;
    }

    // ------------------------------------------------------------------ 规则 C：项目决定

    private static Candidate projectDecision(String text, Input in) {
        if (in.projectId == null || in.projectId.isEmpty()) return null;
        if (!containsAny(text, PROJECT_DECISION_CUES)) return null;
        if (text.length() < 6) return null;
        Candidate c = new Candidate();
        c.type = "project";
        c.scope = "project";
        c.summary = MemoryRanking.oneLine(text, 120);
        c.reason = "项目决定（当前会话已绑定项目）";
        return c;
    }

    // ------------------------------------------------------------------ 规则 D：重复偏好

    static boolean looksPreference(String text) {
        if (text == null) return false;
        String t = text.trim();
        if (t.length() < 6 || t.length() > MAX_TEXT) return false;
        if (t.startsWith("/")) return false;
        return containsAny(t, PREFERENCE_CUES);
    }

    /** 给「重复偏好」跨会话计数用的规整信号（去掉标点空白后小写）。 */
    static String signal(String text) {
        if (text == null) return "";
        return text.toLowerCase(Locale.ROOT).replaceAll("[\\p{Punct}\\s，。！？、；：（）()【】《》\"'“”‘’]", "");
    }

    private static Candidate repeatedPreference(String text, Input in) {
        if (!looksPreference(text)) return null;
        String norm = signal(text);
        if (norm.length() < 4) return null;
        for (String r : in.recent) {
            if (r == null) continue;
            String rr = r.trim();
            if (rr.length() < 6 || rr.startsWith("/")) continue;
            if (rr.length() > 300) rr = rr.substring(0, 300);
            double sim = similarity(text, rr);
            if (sim >= 0.55) {
                Candidate c = new Candidate();
                c.type = "pref";
                c.scope = scopeFor(in);
                c.summary = MemoryRanking.oneLine(text, 120);
                c.reason = "重复偏好（与上文相似度 " + Math.round(sim * 100) + "%）";
                return c;
            }
        }
        return null;
    }

    /** 中文按双字切分的 Jaccard 相似度 + 包含关系（纯本地、可解释）。 */
    static double similarity(String a, String b) {
        String na = signal(a);
        String nb = signal(b);
        if (na.isEmpty() || nb.isEmpty()) return 0;
        if (na.equals(nb)) return 1.0;
        if (na.contains(nb) || nb.contains(na)) {
            double ratio = (double) Math.min(na.length(), nb.length()) / Math.max(na.length(), nb.length());
            return Math.max(0.55, ratio);
        }
        Set<String> sa = bigrams(na);
        Set<String> sb = bigrams(nb);
        if (sa.isEmpty() || sb.isEmpty()) return 0;
        int inter = 0;
        for (String g : sa) {
            if (sb.contains(g)) inter++;
        }
        int union = sa.size() + sb.size() - inter;
        return union == 0 ? 0 : (double) inter / union;
    }

    private static Set<String> bigrams(String s) {
        Set<String> out = new HashSet<>();
        if (s.length() < 2) {
            if (!s.isEmpty()) out.add(s);
            return out;
        }
        for (int i = 0; i + 1 < s.length(); i++) out.add(s.substring(i, i + 2));
        return out;
    }

    // ------------------------------------------------------------------ 规则 E：有成功证据的操作

    static boolean isConfirmPhrase(String text) {
        if (text == null) return false;
        String t = clean(text).toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        if (t.isEmpty() || t.length() > 8) return false;
        return CONFIRM_PHRASES.contains(t);
    }

    private static Candidate successEvidence(String text, Input in) {
        if (!isConfirmPhrase(text)) return null;
        if (!in.prevHadTools || !in.prevToolsOk) return null;
        if (in.prevGoal == null || in.prevGoal.trim().isEmpty()) return null;
        if (in.prevSteps == null || in.prevSteps.isEmpty()) return null;

        StringBuilder steps = new StringBuilder();
        int n = 0;
        for (String s : in.prevSteps) {
            if (s == null) continue;
            String one = MemoryRanking.oneLine(MemoryGuard.stripAbsoluteCoords(s), 80);
            if (one.isEmpty()) continue;
            n++;
            if (steps.length() > 0) steps.append('\n');
            steps.append(n).append(". ").append(one);
            if (n >= 8) break;
        }
        if (n == 0) return null;

        Candidate c = new Candidate();
        c.type = "exp";
        c.scope = "user"; // 经验默认本账号通用，跨会话可复用；绑定项目时不强制限项目
        c.goal = MemoryRanking.oneLine(in.prevGoal, 80);
        c.steps = steps.toString();
        c.successCriteria = "用户确认：" + MemoryRanking.oneLine(text, 30);
        c.summary = MemoryRanking.oneLine("已验证：" + c.goal, 80);
        c.body = "目标：" + c.goal + "\n前置条件：未记录（执行前先核对当前界面与版本）\n步骤：\n" + c.steps
                + "\n成功判据：" + c.successCriteria;
        c.reason = "有成功证据的操作（" + n + " 步工具全部成功 + 用户确认）";
        if (containsAny(text + in.prevGoal + steps, SENSITIVE_OPS)) {
            c.reason += "；涉及敏感操作，每次仍按当次授权执行";
        }
        if (MemoryGuard.hasAbsoluteCoords(in.prevGoal + " " + steps)) {
            c.reason += "；已去掉绝对坐标，仅保留语义步骤";
        }
        return c;
    }
}
