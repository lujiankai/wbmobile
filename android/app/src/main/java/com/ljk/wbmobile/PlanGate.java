package com.ljk.wbmobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;

/**
 * 任务计划确认状态机（纯 Java，不依赖 Android，便于单测）。
 *
 * 交互协议：
 *  1. 用户发出新任务（App 调用 {@link #beginTask}），该会话推进任务代（generation），
 *     清空上一任务遗留的待回答计划提问编号并进入 WAITING；
 *  2. 引擎 PreToolUse 钩子对除 AskUserQuestion 以外的工具调用询问本类：
 *       - WAITING / ADJUST / PAUSED → 拒绝并给出给模型看的说明；
 *       - 用户明确委托（首句即委托，或问答里选择“你来决定”）→ DELEGATED，允许执行；
 *       - 用户确认（“按计划执行”）→ APPROVED，本任务后续工具都放行；
 *       - AskUserQuestion 始终放行，并记录该工具调用编号（当前任务代）；
 *  3. 用户对 AskUserQuestion 的回答在 App 回传引擎成功时同步到这里
 *     （{@link #onQuestionResolved}）。回答必须匹配本任务代记录过的工具调用编号，
 *     并一次性消费；旧任务、回放、重复或晚到的回答不会批准新任务。
 *
 * 否定表达（如“不要按计划执行，只解释”）不算同意/停止/委托；
 * 计划确认只是应用层的执行策略，不改变系统权限；真实授权仍由原有权限流程控制。
 * 只跟踪通过 App 主会话发出的任务（beginTask 登记过的 session），/v1 等独立会话不拦截。
 */
final class PlanGate {
    private PlanGate() {}

    enum Phase { WAITING, ADJUST, APPROVED, DELEGATED, PAUSED }

    static final class State {
        Phase phase = Phase.WAITING;
        String guidance = "";
        String lastPrompt = "";
        long updatedAt = 0;
        int generation = 0;
        final LinkedHashSet<String> pendingQuestions = new LinkedHashSet<>();
    }

    private static final int MAX_SESSIONS = 32;
    private static final int MAX_PENDING_CALLS = 8;
    private static final Map<String, State> STATES = new LinkedHashMap<>();
    private static String lastSession = "";

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }

    private static State state(String sessionId) {
        State st = STATES.get(sessionId);
        if (st == null) {
            if (STATES.size() >= MAX_SESSIONS) {
                Iterator<String> it = STATES.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            st = new State();
            STATES.put(sessionId, st);
        }
        return st;
    }

    /**
     * App 发送一条新的用户消息时调用。斜杠命令不改变当前任务状态；
     * “继续/接着做/continue”（未被否定时）继承本会话已有的待确认或已确认状态（暂停除外）。
     * 每次新的用户消息都会推进任务代并清空上一任务的待回答提问编号。
     */
    static synchronized void beginTask(String sessionId, String text) {
        String sid = clean(sessionId);
        if (sid.isEmpty()) return;
        String t = clean(text);
        if (t.startsWith("/")) return;
        lastSession = sid;
        State st = state(sid);
        st.lastPrompt = t.length() > 200 ? t.substring(0, 200) : t;
        st.updatedAt = System.currentTimeMillis();
        st.generation++;
        st.pendingQuestions.clear();
        if (isContinuation(t) && st.phase != Phase.PAUSED) {
            // 继续上一条任务：保留已确认/待确认/调整状态，不悄悄换成新任务。
            if (st.phase == Phase.ADJUST) st.phase = Phase.WAITING;
            return;
        }
        st.guidance = "";
        if (isDelegatedPrompt(t)) {
            st.phase = Phase.DELEGATED;
            return;
        }
        st.phase = Phase.WAITING;
    }

    /**
     * 问答回传成功后更新。必须匹配当前任务代记录过的 AskUserQuestion 调用编号：
     *  - params.toolCallId 非空时，必须仍在待回答集合中；
     *  - 为空时（直接 question 通道）仅当集合恰有 1 个待回答编号才消费它；
     *  - 匹配成功后立即消费该编号并清空同一任务的旧提问，重复/回放不再生效。
     * 只有待确认/调整阶段接受回答；旧任务或过期编号直接忽略。
     */
    static synchronized void onQuestionResolved(String sessionId, JSONObject params) {
        if (params == null) return;
        String sid = clean(sessionId);
        if (sid.isEmpty()) sid = clean(params.optString("sessionId", ""));
        if (sid.isEmpty()) sid = lastSession;
        if (sid.isEmpty()) return;
        State st = STATES.get(sid);
        if (st == null) return;
        if (st.phase != Phase.WAITING && st.phase != Phase.ADJUST) return;

        String callId = clean(params.optString("toolCallId", ""));
        boolean matched;
        if (!callId.isEmpty()) {
            matched = st.pendingQuestions.remove(callId);
        } else if (st.pendingQuestions.size() == 1) {
            Iterator<String> it = st.pendingQuestions.iterator();
            it.next();
            it.remove();
            matched = true;
        } else {
            matched = false;
        }
        if (!matched) return; // 旧任务、旧计划或回放的回答，不批准当前任务
        st.pendingQuestions.clear(); // 本次计划提问已结算，其余并发/旧提问一律作废

        String answer = answersText(params.opt("answers"));
        if (answer.isEmpty()) {
            // 用户取消/关闭提问：该次调用已结束，保持原状态等待新计划或新指示。
            return;
        }
        String lower = answer.toLowerCase(Locale.ROOT);
        st.updatedAt = System.currentTimeMillis();
        if (hasCue(answer, lower, DELEGATE_CUES)) {
            st.phase = Phase.DELEGATED;
            st.guidance = "";
        } else if (hasCue(answer, lower, STOP_CUES)) {
            st.phase = Phase.PAUSED;
            st.guidance = "";
        } else if (hasCue(answer, lower, APPROVE_CUES)) {
            st.phase = Phase.APPROVED;
            st.guidance = "";
        } else {
            // 用户输入了调整意见或其它答复：不视为同意，要求重新确认计划。
            st.phase = Phase.ADJUST;
            st.guidance = answer.length() > 400 ? answer.substring(0, 400) : answer;
        }
    }

    static synchronized String denyReason(String sessionId, String toolName) {
        return denyReason(sessionId, toolName, "");
    }

    /**
     * 钩子询问某个工具能否执行。
     *
     * @param callId 钩子传入的工具调用编号（仅 AskUserQuestion 用于绑定本次计划提问）。
     * @return null 表示放行；否则为拒绝原因（会作为工具结果返回给模型）。
     */
    static synchronized String denyReason(String sessionId, String toolName, String callId) {
        String sid = clean(sessionId);
        String tool = clean(toolName);
        State st = sid.isEmpty() ? null : STATES.get(sid);
        if (st == null) return null; // 非 App 主会话（如 /v1）不拦截
        if ("AskUserQuestion".equals(tool)) {
            // 征求意见的交互始终允许；待确认阶段记录本次调用编号作为计划版本凭据。
            String cid = clean(callId);
            if (!cid.isEmpty() && (st.phase == Phase.WAITING || st.phase == Phase.ADJUST)) {
                st.pendingQuestions.add(cid);
                while (st.pendingQuestions.size() > MAX_PENDING_CALLS) {
                    Iterator<String> it = st.pendingQuestions.iterator();
                    it.next();
                    it.remove();
                }
            }
            return null;
        }
        switch (st.phase) {
            case APPROVED:
            case DELEGATED:
                return null;
            case PAUSED:
                return "用户已选择「先不做/暂停」。不要调用任何工具，也不要换个工具重试；"
                        + "请简要说明未执行任何操作，并等待用户新的指示。";
            case ADJUST:
                if (isAdjustOnly(st.guidance)) {
                    return "用户选择了「我来调整」，但还没有说明具体要改什么。"
                            + "请用 AskUserQuestion 询问用户要调整哪一步/哪一部分（或给出具体可选调整项让用户选择），"
                            + "按用户回答更新简短计划并再次确认；确认前不要调用其它工具。";
                }
                return "用户尚未确认计划，并给出了调整/答复：「" + st.guidance + "」。"
                        + "请按用户要求先给出更新后的简短计划（目标、步骤、影响范围、验收），"
                        + "再调用 AskUserQuestion 让用户选择「按计划执行 / 我来调整 / 你来决定 / 先不做」；"
                        + "确认前不要调用其它工具。";
            default:
                return "任务尚未经过用户确认计划：任何实际工具调用（包括只读查看、脚本、文件操作）"
                        + "都要先展示简短计划并由用户决定。请现在在回复中写出简短计划（目标、计划步骤、"
                        + "建议与影响范围；信息不足时把只读调查列为首个阶段），然后立即调用 AskUserQuestion 工具，"
                        + "问题中写明该计划，提供四个选项：「按计划执行」「我来调整」「你来决定」「先不做」。"
                        + "在收到用户选择前不要调用其它工具。";
        }
    }

    static synchronized State stateFor(String sessionId) {
        State st = STATES.get(clean(sessionId));
        if (st == null) return null;
        State copy = new State();
        copy.phase = st.phase;
        copy.guidance = st.guidance;
        copy.lastPrompt = st.lastPrompt;
        copy.updatedAt = st.updatedAt;
        copy.generation = st.generation;
        copy.pendingQuestions.addAll(st.pendingQuestions);
        return copy;
    }

    static synchronized void forget(String sessionId) {
        STATES.remove(clean(sessionId));
        if (clean(sessionId).equals(lastSession)) lastSession = "";
    }

    static synchronized void resetAll() {
        STATES.clear();
        lastSession = "";
    }

    // ---------------------------------------------------------------- 文本判定

    private static final String[] APPROVE_CUES = {
            "按计划执行", "按计划进行", "同意计划", "批准计划", "开始执行", "可以执行",
            "proceed with the plan", "approve the plan", "approve", "go ahead", "execute the plan", "start executing"
    };
    private static final String[] DELEGATE_CUES = {
            "你来决定", "交给你决定", "交给你判断", "交给你", "你看着办", "你自己决定", "自行决定",
            "你决定", "由你决定", "你判断", "你来做主", "不用问我", "不必问我", "无需确认",
            "you decide", "your call", "you choose", "delegate"
    };
    private static final String[] STOP_CUES = {
            "先不做", "先别做", "先停", "暂不执行", "暂不开始", "暂缓执行", "取消计划", "停止执行",
            "停止", "取消", "不要执行", "别执行", "不做这个", "不做了",
            "not now", "don't do", "do not do", "cancel", "stop"
    };
    private static final String[] CONTINUE_CUES = {
            "继续", "接着", "接着做", "继续做", "继续吧", "往下", "继续执行", "continue", "resume", "go on"
    };

    /** 前导否定词（长的在前，避免子串误判）。 */
    private static final String[] NEGATIONS = {
            "不要", "不用", "不想", "不希望", "不能", "不可", "不得", "不必", "无需", "拒绝",
            "并非", "不是", "没有", "暂不", "先不", "别", "不", "勿", "非", "未", "没"
    };
    private static final String[] NEGATIONS_INLINE = {
            "不要", "不用", "不想", "不希望", "拒绝", "并非", "不是", "暂不", "先不",
            "不能", "不可", "不得", "不必", "无需", "没有"
    };
    private static final String[] EN_NEG_WORDS = {
            "not", "no", "don't", "dont", "never", "without", "refuse", "won't", "cant", "cannot", "can't"
    };

    /**
     * 匹配某类关键词，忽略被否定的出现。
     * 例："不要按计划执行，只解释" 中的“按计划执行”前有“不要”，不算批准；
     *     "不要停止，按计划执行" 中的“停止”前有“不要”，但“按计划执行”有效。
     */
    private static boolean hasCue(String raw, String lower, String[] cues) {
        for (String cue : cues) {
            String c = cue.toLowerCase(Locale.ROOT);
            int from = 0;
            while (true) {
                int idx = lower.indexOf(c, from);
                if (idx < 0) break;
                if (asciiCue(cue)) {
                    int end = idx + c.length();
                    boolean leftOk = idx == 0 || !isWordChar(lower.charAt(idx - 1));
                    boolean rightOk = end >= lower.length() || !isWordChar(lower.charAt(end));
                    if (!leftOk || !rightOk) {
                        from = idx + Math.max(1, c.length());
                        continue;
                    }
                }
                if (!isNegated(lower, idx)) return true;
                from = idx + Math.max(1, c.length());
            }
        }
        return false;
    }

    private static boolean asciiCue(String cue) {
        for (int i = 0; i < cue.length(); i++) {
            char ch = cue.charAt(i);
            if (ch >= 0x80) return false;
        }
        return true;
    }

    private static boolean isWordChar(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '\'';
    }

    private static boolean isNegated(String lower, int cueIndex) {
        int start = Math.max(0, cueIndex - 12);
        for (int k = cueIndex - 1; k >= start; k--) {
            char ch = lower.charAt(k);
            if (ch == '，' || ch == ',' || ch == '。' || ch == '；' || ch == ';' || ch == '！' || ch == '!'
                    || ch == '？' || ch == '?' || ch == '\n' || ch == '、') {
                start = k + 1;
                break;
            }
        }
        String prefix = lower.substring(start, cueIndex).trim();
        if (prefix.isEmpty()) return false;
        // 英文：看前面最多 4 个单词是否含否定（don't / not / never 等）
        String[] words = prefix.split("[^a-z']+");
        int checked = 0;
        for (int i = words.length - 1; i >= 0 && checked < 4; i--) {
            String w = words[i];
            if (w.isEmpty()) continue;
            checked++;
            for (String neg : EN_NEG_WORDS) {
                if (w.equals(neg)) return true;
            }
        }
        // 中文：去掉空白后看分句内否定词的位置
        String compact = prefix.replaceAll("\\s+", "");
        if (compact.endsWith("不得不") || compact.endsWith("不能不")) return false;
        for (String neg : NEGATIONS) {
            if (compact.endsWith(neg)) return true;
        }
        // 否定词出现在同一分句靠前位置（如“我不同意按计划执行”）
        for (String neg : NEGATIONS_INLINE) {
            int at = compact.lastIndexOf(neg);
            if (at >= 0 && at + neg.length() >= compact.length() - 3) return true;
        }
        return false;
    }

    private static boolean isAdjustOnly(String g) {
        String s = clean(g).toLowerCase(Locale.ROOT).replaceAll("[\\s，。,.!！?？~～…、]+", "");
        return s.equals("我来调整") || s.equals("调整") || s.equals("调整计划") || s.equals("修改")
                || s.equals("我要调整") || s.equals("我来改") || s.equals("adjust") || s.equals("change")
                || s.equals("adjust the plan") || s.equals("modify");
    }

    private static boolean isContinuation(String t) {
        if (t.isEmpty()) return false;
        String lower = t.toLowerCase(Locale.ROOT);
        String s = t.replaceAll("[\\s，。,.!！?？~～…、]+", "").toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return false;
        for (String c : CONTINUE_CUES) {
            String cs = c.toLowerCase(Locale.ROOT);
            if (s.equals(cs)) {
                int idx = lower.indexOf(cs);
                if (idx < 0 || !isNegated(lower, idx)) return true;
            }
            if (s.contains(cs) && s.length() <= 12) {
                int idx = lower.indexOf(cs);
                if (idx >= 0 && !isNegated(lower, idx)) return true;
            }
        }
        return false;
    }

    /** 用户最初请求里已经明确委托（如“你看着办，直接做”“全权交给你”）；否定句不算。 */
    static boolean isDelegatedPrompt(String text) {
        String t = clean(text);
        if (t.isEmpty()) return false;
        String lower = t.toLowerCase(Locale.ROOT);
        return hasCue(t, lower, DELEGATE_CUES);
    }

    /** 把任意结构的答案（字符串 / 数组 / 对象）摊平成可读文本。 */
    private static String answersText(Object answers) {
        StringBuilder b = new StringBuilder();
        collect(answers, b, 0);
        return b.toString().trim();
    }

    private static void collect(Object v, StringBuilder b, int depth) {
        if (v == null || depth > 4 || b.length() > 1200) return;
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                Object x = o.opt(it.next());
                if (x != null && x != JSONObject.NULL) {
                    if (b.length() > 0) b.append(' ');
                    collect(x, b, depth + 1);
                }
            }
        } else if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            for (int i = 0; i < a.length(); i++) {
                if (i > 0) b.append(' ');
                collect(a.opt(i), b, depth + 1);
            }
        } else if (v instanceof String) {
            String s = ((String) v).trim();
            if (!s.isEmpty()) b.append(s);
        } else if (v instanceof Number || v instanceof Boolean) {
            b.append(v);
        }
    }
}
