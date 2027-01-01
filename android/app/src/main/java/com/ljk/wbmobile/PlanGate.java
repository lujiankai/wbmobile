package com.ljk.wbmobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 任务计划确认状态机（纯 Java，不依赖 Android，便于单测）。
 *
 * 协议（App 主导决定，不信任自由文本）：
 *  1. 用户发出新的任务消息（{@link #beginTask}）：推进任务代、作废旧计划提问与旧批准，进入 WAITING。
 *     只豁免已注册且不执行工具的控制命令（如 /compact）；以 / 开头的文件路径按普通任务处理。
 *  2. 模型通过 AskUserQuestion（header=WB_PLAN）提交计划卡。App 识别后自行渲染四个本地化按钮，
 *     回答只提交固定值：wb:plan:approve / wb:plan:delegate / wb:plan:adjust\n原文 / wb:plan:pause。
 *     计划卡每次到达都会推进计划版本、冻结旧批准并记录本次调用编号。
 *  3. PreToolUse 钩子（{@link #denyReason}）对除 AskUserQuestion 外的工具校验：
 *     只有当前任务代、当前计划版本、且由匹配的调用编号换来的 APPROVED/DELEGATED 才放行。
 *  4. 回答回传（{@link #onQuestionResolved}）必须带匹配的 toolCallId，且一次性消费；
 *     缺少编号、过期、回放、重复、旧任务代的回答一律忽略。自由文本永远不会被当作批准或委托，
 *     只按停止优先（PAUSED）或调整/解释（ADJUST）处理。
 *  5. 普通 AskUserQuestion（header 不是 WB_PLAN）只是澄清，不记录为计划提问、也不冻结已批准计划。
 *
 * 只拦截通过 App 主会话发出的任务（{@link #registerMain} / beginTask）；/v1 等独立会话不经过计划卡，
 * 由独立的中性提示词与权限流程约束，不在这里拦截。
 */
final class PlanGate {
    private PlanGate() {}

    enum Phase { WAITING, ADJUST, APPROVED, DELEGATED, PAUSED }

    static final String HEADER = "WB_PLAN";
    static final String TOKEN_PREFIX = "wb:plan:";
    static final String TOKEN_APPROVE = "wb:plan:approve";
    static final String TOKEN_ADJUST = "wb:plan:adjust";
    static final String TOKEN_DELEGATE = "wb:plan:delegate";
    static final String TOKEN_PAUSE = "wb:plan:pause";

    static final class State {
        Phase phase = Phase.WAITING;
        String guidance = "";
        String lastPrompt = "";
        long updatedAt = 0;
        int generation = 0;
        /** 计划版本：每次任务或每次提交 WB_PLAN 计划卡都会递增，用于让旧批准失效。 */
        int planVersion = 0;
        /** 当前批准绑定的计划版本；-1 表示无有效批准。 */
        int approvedVersion = -1;
        /** 当前任务代待回答的计划提问：callId -> planVersion。 */
        final Set<String> liveCards = new LinkedHashSet<>();
        final LinkedHashMap<String, Integer> pendingPlans = new LinkedHashMap<>();
        /** 同一工具和目标连续失败的次数，工具发现成功不算实际进展。 */
        int consecutiveFailures = 0;
        final LinkedHashMap<String, String> activeCalls = new LinkedHashMap<>();
        String lastFailure = "", hold = "", directory = "";
        String cause = "", diagnostic = "", failedTool = "", failedCall = "";
        int completed, failed;
        boolean readOnly;
        int maxTools, usedTools, maxFailures = 2;
        double maxCredits, usedCredits;
        long lastActivity;
        int idleSeconds;

        void clearLimits() {
            readOnly = false;
            directory = "";
            maxTools = usedTools = idleSeconds = 0;
            maxFailures = 2;
            maxCredits = usedCredits = 0;
            hold = lastFailure = "";
            cause = diagnostic = failedTool = failedCall = "";
            completed = failed = 0;
            consecutiveFailures = 0;
        }
    }

    private static final int MAX_SESSIONS = 32;
    private static final int MAX_MAIN_SESSIONS = 64;
    private static final Map<String, State> STATES = new LinkedHashMap<>();
    private static final Set<String> MAIN_SESSIONS = new LinkedHashSet<>();
    private static final Set<String> EXTERNAL_SESSIONS = new HashSet<>();
    static synchronized void registerExternal(String sid) {
        if (clean(sid).isEmpty() || MAIN_SESSIONS.contains(sid) || STATES.containsKey(sid))
            throw new IllegalArgumentException("外部会话编号冲突");
        EXTERNAL_SESSIONS.add(sid);
    }

    static synchronized void closeExternal(String sid) {
        EXTERNAL_SESSIONS.remove(sid);
    }

    private static String lastSession = "";
    private static volatile boolean protectionReady = false;
    private static volatile String protectionError = "";

    /** 不执行工具、不改变计划状态的控制命令白名单。 */
    private static final Set<String> CONTROL_COMMANDS = new HashSet<>(Arrays.asList(
            "/compact", "/clear", "/help", "/model", "/status", "/cost", "/skills"));

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }

    /** 引擎启动 / 恢复前台时由 PlanHooks.ensure 的结果设置；未就绪时主会话工具一律拒绝。 */
    static synchronized void setProtectionReady(boolean ready, String error) {
        protectionReady = ready;
        protectionError = ready || error == null ? "" : error;
    }

    static boolean isProtectionReady() {
        return protectionReady;
    }

    static String protectionError() {
        return protectionError;
    }

    /** 登记手机主会话（由 App 主聊天创建/恢复会话时调用）；未知会话按 /v1 外部策略放行。 */
    static synchronized void registerMain(String sessionId) {
        String sid = clean(sessionId);
        if (sid.isEmpty()) return;
        EXTERNAL_SESSIONS.remove(sid);
        MAIN_SESSIONS.remove(sid);
        MAIN_SESSIONS.add(sid);
        while (MAIN_SESSIONS.size() > MAX_MAIN_SESSIONS) {
            Iterator<String> it = MAIN_SESSIONS.iterator();
            it.next();
            it.remove();
        }
    }

    static synchronized boolean isMainSession(String sessionId) {
        return MAIN_SESSIONS.contains(clean(sessionId));
    }

    static synchronized void forgetMain(String sessionId) {
        MAIN_SESSIONS.remove(clean(sessionId));
    }

    static boolean isControlCommand(String text) {
        String t = clean(text);
        if (!t.startsWith("/")) return false;
        int end = 0;
        while (end < t.length() && !Character.isWhitespace(t.charAt(end))) end++;
        String head = t.substring(0, end).toLowerCase(Locale.ROOT);
        return CONTROL_COMMANDS.contains(head);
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
     * App 发送一条新的用户消息时调用。
     *
     *  - 已注册的控制命令（如 /compact）不改变当前任务状态与批准；
     *  - 其他消息（包括以 / 开头的文件路径）都是新任务：推进任务代、作废旧提问/旧批准并等待计划卡；
     *  - 只有完全匹配的短“继续/continue”才继承未暂停的已有状态（暂停后仍需重新计划）。
     */
    static synchronized void beginTask(String sessionId, String text) {
        String sid = clean(sessionId);
        if (sid.isEmpty()) return;
        String t = clean(text);
        if (isControlCommand(t)) return;
        registerMain(sid);
        lastSession = sid;
        State st = state(sid);
        st.lastPrompt = t.length() > 200 ? t.substring(0, 200) : t;
        st.updatedAt = System.currentTimeMillis();
        st.generation++;
        st.liveCards.clear();
        st.activeCalls.clear();
        st.pendingPlans.clear();
        if (isContinuationExact(t) && st.hold.isEmpty() && !st.readOnly && st.maxTools == 0
                && st.maxCredits == 0 && st.maxFailures == 2 && st.idleSeconds == 90) {
            if (st.phase == Phase.PAUSED) {
                st.phase = Phase.WAITING;
                st.guidance = "";
                st.approvedVersion = -1;
            } else if (st.phase == Phase.ADJUST) {
                st.phase = Phase.WAITING;
                st.guidance = "";
            }
            // APPROVED / DELEGATED 且当前计划版本已批准：保留批准继续执行。
            return;
        }
        st.guidance = "";
        st.phase = Phase.WAITING;
        st.clearLimits();
        st.approvedVersion = -1;
        st.planVersion++;
        st.consecutiveFailures = 0;
    }

    /**
     * 问答回传成功后更新。必须匹配当前任务代记录过的计划提问调用编号并一次性消费。
     * 没有 toolCallId、不匹配、重复、过期或旧任务代的回答都直接忽略。
     */
    static synchronized void onQuestionResolved(String sessionId, JSONObject params) {
        if (params == null) return;
        String sid = clean(sessionId);
        if (sid.isEmpty()) return;
        State st = STATES.get(sid);
        if (st == null) return;
        if (st.phase != Phase.WAITING && st.phase != Phase.ADJUST) return;

        if (!sid.equals(clean(params.optString("sessionId", sid)))) return;
        String callId = clean(params.optString("toolCallId", ""));
        if (callId.isEmpty()) return; // 无编号的旧回答/直接通道不允许批准计划
        Integer ver = st.pendingPlans.remove(callId);
        if (ver == null) return; // 旧任务/旧计划/回放/重复
        st.pendingPlans.clear(); // 本次计划提问已结算，其余旧提问一律作废
        if (ver != st.planVersion) return; // 过期计划版本

        if (params.has("decision") && !"allow".equals(params.optString("decision"))) {
            pause(sid);
            return;
        }
        Object answers = params.opt("answers");
        String token = decisionToken(answers);
        String raw = answersText(answers);
        st.updatedAt = System.currentTimeMillis();
        if (token == null) {
            if (raw.isEmpty()) {
                // 取消/关闭：不算决定，保持等待新的计划或指示。
                return;
            }
            // 自由输入永远不能批准或委托；停止优先，其余一律按调整/解释处理。
            if (hasStopIntent(raw)) {
                st.phase = Phase.PAUSED;
                st.approvedVersion = -1;
                st.guidance = "";
            } else {
                st.phase = Phase.ADJUST;
                st.approvedVersion = -1;
                st.guidance = raw.length() > 400 ? raw.substring(0, 400) : raw;
            }
            return;
        }
        if (TOKEN_APPROVE.equals(token) || TOKEN_DELEGATE.equals(token)) {
            if (!applyLimits(st, raw)) {
                pause(sid);
                return;
            }
            st.lastActivity = System.currentTimeMillis();
        }
        if (TOKEN_APPROVE.equals(token)) {
            st.phase = Phase.APPROVED;
            st.approvedVersion = ver;
            st.guidance = "";
        } else if (TOKEN_DELEGATE.equals(token)) {
            st.phase = Phase.DELEGATED;
            st.approvedVersion = ver;
            st.guidance = "";
        } else if (TOKEN_PAUSE.equals(token)) {
            st.phase = Phase.PAUSED;
            st.approvedVersion = -1;
            st.guidance = "";
        } else if (TOKEN_ADJUST.equals(token)) {
            st.phase = Phase.ADJUST;
            st.approvedVersion = -1;
            String text = adjustText(answers);
            st.guidance = text.length() > 400 ? text.substring(0, 400) : text;
        }
    }

    // Only report success to the plan UI after both the engine and the current gate accepted it.
    static synchronized void acceptReply(String sid, JSONObject payload, boolean card) {
        if (!card) return;
        if (!pending(sid, payload.optString("toolCallId"))) throw new IllegalStateException("计划已过期");
        String token = decisionToken(payload.opt("answers"));
        onQuestionResolved(sid, payload);
        State st = STATES.get(clean(sid));
        if (st == null || token == null || !st.pendingPlans.isEmpty()
                || (TOKEN_APPROVE.equals(token) && st.phase != Phase.APPROVED)
                || (TOKEN_DELEGATE.equals(token) && st.phase != Phase.DELEGATED)
                || (TOKEN_ADJUST.equals(token) && st.phase != Phase.ADJUST)
                || (TOKEN_PAUSE.equals(token) && st.phase != Phase.PAUSED))
            throw new IllegalStateException("计划决定未生效，请停止本轮后重新确认");
        if (st.maxCredits > 0 && st.usedCredits >= st.maxCredits
                && (st.phase == Phase.APPROVED || st.phase == Phase.DELEGATED)) limit(st, "credits");
    }

    private static boolean applyLimits(State st, String value) {
        try {
            int line = value.indexOf('\n');
            JSONObject p = line < 0 ? new JSONObject() : new JSONObject(value.substring(line+1));
            int calls = p.optInt("maxTools", 0), failures = p.optInt("maxFailures", 2);
            double credits = p.optDouble("maxCredits", 0);
            int idle = p.optInt("idleSeconds", 90);
            String dir = clean(p.optString("dir", ""));
            if (calls < 0 || failures < 1 || failures > 99 || !Double.isFinite(credits) || credits < 0
                    || idle < 0 || (!dir.isEmpty() && !dir.startsWith("/"))) return false;
            st.directory = dir.isEmpty() ? "" : new java.io.File(dir).getCanonicalPath();
            st.readOnly = p.optBoolean("readOnly", false) || !dir.isEmpty();
            st.maxTools = calls;
            st.maxFailures = failures;
            st.maxCredits = credits;
            st.idleSeconds = idle;
            st.hold = st.lastFailure = "";
            return true;
        } catch (Exception invalid) { return false; }
    }

    static synchronized boolean isDecision(Object answers) {
        return decisionToken(answers) != null;
    }

    // AskUserQuestion may interrupt before PreToolUse runs. Bind the actual ACP question
    // on receipt, never by trusting an answer, a button label or a replay from Flutter.
    static synchronized void observeCard(String sid, String id, JSONArray questions) {
        State st = STATES.get(clean(sid));
        String cid = clean(id);
        if (st == null || !isMainSession(sid) || !protectionReady || cid.isEmpty()
                || questions == null || questions.length() != 1 || st.liveCards.contains(cid)
                || st.phase == Phase.PAUSED || !st.hold.isEmpty()) return;
        JSONObject q = questions.optJSONObject(0);
        if (q == null || !HEADER.equals(clean(q.optString("header")))
                || q.isNull("question") || clean(q.optString("question")).isEmpty()) return;
        if (!pending(sid, cid) && denyReason(sid, "AskUserQuestion", cid, true) != null) return;
        st.liveCards.add(cid);
    }

    static synchronized boolean pending(String sid, String id) {
        State st = STATES.get(clean(sid));
        return st != null && st.pendingPlans.containsKey(clean(id));
    }

    private static boolean inScope(State st, String tool, String path) {
        if (!st.readOnly) return true;
        if (!Arrays.asList("Read", "Glob", "Grep", "LS").contains(tool)) return false;
        if (st.directory.isEmpty()) return true;
        if (path == null || path.length() > 4096 || !path.startsWith("/")) return false;
        try {
            String target = new java.io.File(path).getCanonicalPath();
            return target.equals(st.directory) || st.directory.equals("/") || target.startsWith(st.directory + java.io.File.separator);
        } catch (Exception e) { return false; }
    }

    // Sent back through PostToolUse / PostToolUseFailure in the same turn.
    static final String ANALYZE_FAILURE =
            "已达到同类失败上限，应用已暂停全部工具。现在优先用文字向用户汇报当前进度，不得调用工具、脚本、提问卡或重试。"
            + "结合用户原始目标、已批准计划和本轮实际工具结果，用用户的语言简短回答："
            + "1. 已完成且验证了什么，哪些改动已生效或尚未验证；2. 还未完成什么，停在哪一步，对目标有何影响；"
            + "3. 结合具体错误证据和各次尝试的异同分析卡点，区分已证实的原因和推测；"
            + "4. 推荐一个与刚才不同的下一步，说明理由、需要用户决定或提供什么，必要时建议修改范围。"
            + "缺少证据就说明无法确定和最小验证方法，不得编造。不要复述敏感信息或长日志。答完结束，等待用户决定。";

    static synchronized boolean canAnalyze(String sid) {
        State st = STATES.get(clean(sid));
        return st != null && "failures".equals(st.hold)
                && (st.maxCredits <= 0 || st.usedCredits < st.maxCredits);
    }

    private static String limit(State st, String reason) {
        st.hold = reason;
        st.phase = Phase.ADJUST;
        st.approvedVersion = -1;
        st.guidance = "failures".equals(reason) ? ANALYZE_FAILURE
                : "应用已暂停后续工具，请报告卡点和建议（修改范围 / 换方法 / 停止），等待用户决定。";
        return st.guidance;
    }

    static synchronized String hold(String sid) {
        State st = STATES.get(clean(sid));
        return st == null ? "" : st.hold;
    }

    // This snapshot survives cancellation. Never include the failure grouping key (it contains a path).
    static synchronized JSONObject pauseReport(String sid) {
        State st = STATES.get(clean(sid));
        if (st == null || st.hold.isEmpty()) return null;
        Map<String,Object> out = new LinkedHashMap<>();
        out.put("reason", st.hold);
        out.put("done", st.completed);
        out.put("failed", st.failed);
        out.put("pending", Math.max(0, st.usedTools - st.completed - st.failed));
        if ("failures".equals(st.hold)) {
            out.put("tool", st.failedTool);
            out.put("call", st.failedCall);
            out.put("cause", st.cause);
            out.put("diagnostic", st.diagnostic);
            out.put("count", st.consecutiveFailures);
            out.put("limit", st.maxFailures);
        } else if ("tools".equals(st.hold)) {
            out.put("count", st.usedTools);
            out.put("limit", st.maxTools);
        } else if ("credits".equals(st.hold)) {
            out.put("count", st.usedCredits);
            out.put("limit", st.maxCredits);
        }
        return new JSONObject(out);
    }

    static synchronized void usage(String sid, Object raw) {
        State st = STATES.get(clean(sid));
        if (st == null || raw == null) return;
        double value = 0;
        if (raw instanceof JSONObject) {
            JSONObject m = (JSONObject) raw;
            Iterator<String> keys = m.keys();
            while (keys.hasNext()) value += m.optDouble(keys.next(), 0);
        } else {
            try { value = Double.parseDouble(raw.toString()); }
            catch (NumberFormatException e) { return; }
        }
        if (Double.isFinite(value) && value >= 0) st.usedCredits = Math.max(value, st.usedCredits);
        if (st.maxCredits > 0 && st.usedCredits >= st.maxCredits && st.hold.isEmpty()
                && (st.phase == Phase.APPROVED || st.phase == Phase.DELEGATED)) limit(st, "credits");
    }

    static synchronized boolean idle(String sid, long now) {
        State st = STATES.get(clean(sid));
        if (st == null || st.idleSeconds == 0 || (st.phase != Phase.APPROVED && st.phase != Phase.DELEGATED)
                || now - st.lastActivity < st.idleSeconds * 1000L) return false;
        st.lastActivity = now;
        return true;
    }

    static synchronized void progress(String sid) {
        State st = STATES.get(clean(sid));
        if (st != null) st.lastActivity = System.currentTimeMillis();
    }

    static synchronized String denyReason(String sessionId, String toolName) {
        return denyReason(sessionId, toolName, "", false);
    }

    /**
     * 兼容旧调用：AskUserQuestion 默认按普通提问处理（不记录计划提问）。
     * 钩子网关应使用四参数重载并传入 plan=true（来自 header=WB_PLAN 的识别结果）。
     */
    static synchronized String denyReason(String sessionId, String toolName, String callId) {
        return denyReason(sessionId, toolName, callId, false);
    }

    /**
     * 钩子询问某个工具能否执行。
     *
     * @param planFlag 是否由钩子识别为 WB_PLAN 计划卡提问（仅 AskUserQuestion 有效）
     * @return null 表示放行；否则为拒绝原因（会作为工具结果返回给模型）。
     */
    static synchronized String denyReason(String sessionId, String toolName, String callId, boolean planFlag) {
        return denyReason(sessionId, toolName, callId, planFlag, "");
    }

    static synchronized String denyReason(String sessionId, String toolName, String callId, boolean planFlag, String path) {
        String sid = clean(sessionId);
        String tool = clean(toolName);
        State st = sid.isEmpty() ? null : STATES.get(sid);
        if (EXTERNAL_SESSIONS.contains(sid)) return null;
        if (st == null) return "计划保护状态丢失，已暂停工具调用。请重新发送当前任务或点击重试。";

        if ("failures".equals(st.hold)) return ANALYZE_FAILURE;
        if (st.phase == Phase.PAUSED && "AskUserQuestion".equals(tool))
            return "用户已暂停，停止派发工具和重复询问。请如实说明已完成的部分并等待新消息。";
        if ("AskUserQuestion".equals(tool)) {
            if (planFlag) {
                if (!st.hold.isEmpty()) return "已达到预算，请等用户恢复任务。";
                // A delayed hook for this same question must never reset a decision.
                if (st.liveCards.contains(clean(callId))) return null;
                if (!st.pendingPlans.isEmpty()) return "已有待决定的计划，请等待，不要重复提交。";
                if (!protectionReady) return "计划保护未就绪，已暂停工具调用。请点击重试后再继续。";
                String cid = clean(callId);
                if (cid.isEmpty()) {
                    return "计划卡缺少工具调用编号，无法绑定本次决定；请重新提交 header=WB_PLAN 的计划卡。";
                }
                // 新计划卡：推进版本并冻结旧批准，防止旧确认批准新范围。
                st.planVersion++;
                st.approvedVersion = -1;
                st.pendingPlans.clear();
                st.activeCalls.clear();
                st.consecutiveFailures = 0;
                st.pendingPlans.put(cid, st.planVersion);
                st.phase = Phase.WAITING;
                st.guidance = "";
                st.updatedAt = System.currentTimeMillis();
            }
            return null;
        }

        if (!protectionReady) {
            return "计划保护未就绪，已暂停工具调用。请点击重试后再继续。";
        }
        if (!st.pendingPlans.isEmpty()) {
            return "计划卡已显示，用户尚未做出决定。不要调用任何工具或换个工具重试；请等待用户在计划卡上选择。"
                    + "如果计划卡未显示，请用 header=WB_PLAN 的 AskUserQuestion 重新提交简短计划。";
        }
        switch (st.phase) {
            case APPROVED:
            case DELEGATED:
                if (st.approvedVersion != st.planVersion || st.planVersion <= 0)
                    return "计划批准已失效，请重新提交 WB_PLAN。";
                if (!clean(callId).isEmpty() && st.activeCalls.containsKey(clean(callId)))
                    return "重复工具调用，已阻止。";
                if (!inScope(st, tool, path)) {
                    st.phase = Phase.ADJUST;
                    st.approvedVersion = -1;
                    st.guidance = "超出只读工具或目录限制。请说明新增影响并用 WB_PLAN 重新确认。";
                    return st.guidance;
                }
                if (st.maxCredits > 0 && st.usedCredits >= st.maxCredits) return limit(st,"credits");
                if (st.maxTools > 0 && st.usedTools >= st.maxTools) return limit(st,"tools");
                st.usedTools++;
                st.lastActivity = System.currentTimeMillis();
                if (!clean(callId).isEmpty()) {
                    st.activeCalls.put(clean(callId), tool + "|" + clean(path));
                    if (st.activeCalls.size() > 128) st.activeCalls.remove(st.activeCalls.keySet().iterator().next());
                }
                return null;
            case PAUSED:
                return "用户已选择「先不做/暂停」。不要调用任何工具，也不要换个工具重试；"
                        + "请如实说明已经发生和尚未执行的操作，并等待用户新的指示。";
            case ADJUST:
                if (isAdjustOnly(st.guidance)) {
                    return "用户选择了「我来调整」，但还没有说明具体要改什么。"
                            + "请用 AskUserQuestion 询问用户要调整哪一步/哪一部分（或给出具体可选调整项让用户选择），"
                            + "按用户回答更新简短计划并重新提交 header=WB_PLAN 的计划卡；确认前不要调用其它工具。";
                }
                return "用户尚未确认计划，并给出了调整/答复：「" + st.guidance + "」。"
                        + "请按用户要求先给出更新后的简短计划（目标、步骤、影响范围、验收），"
                        + "再调用 header=WB_PLAN 的 AskUserQuestion 提交计划卡；确认前不要调用其它工具。";
            default:
                return "任务尚未经过用户确认计划：任何实际工具调用（包括只读查看、脚本、文件操作）"
                        + "都要先展示简短计划并由用户在应用计划卡上决定。请现在在回复中写出简短计划"
                        + "（目标、计划步骤、建议与影响范围；信息不足时把只读调查列为首个阶段），"
                        + "然后立即调用 AskUserQuestion（header 固定写 WB_PLAN）提交计划卡。"
                        + "在收到用户的计划卡决定前不要调用其它工具。";
        }
    }

    /**
     * PostToolUse 钩子上报工具结果：只有已批准/委托的任务计数。
     * 连续两次失败且期间没有成功结果时自动暂停工具，并提示模型报告卡点与建议。
     *
     * @return 非空时为要注入给模型的说明（additionalContext）。
     */
    static synchronized void pause(String sessionId) {
        State st = STATES.get(clean(sessionId));
        if (st == null) return;
        st.phase = Phase.PAUSED;
        st.approvedVersion = -1;
        st.pendingPlans.clear();
        st.activeCalls.clear();
    }

    static synchronized String onToolResult(String sessionId, String toolName, String callId, boolean failed) {
        return onToolResult(sessionId, toolName, callId, failed, "");
    }

    static synchronized String onToolResult(String sessionId, String toolName, String callId, boolean failed, String category) {
        return onToolResult(sessionId, toolName, callId, failed, category, "");
    }

    static synchronized String onToolResult(String sessionId, String toolName, String callId,
                                            boolean failed, String category, String diagnostic) {
        State st = STATES.get(clean(sessionId));
        if (st == null || !st.hold.isEmpty()) return "";
        String key = st.activeCalls.remove(clean(callId));
        if (key == null) return "";
        if (failed) {
            st.failed++;
            String label = key.substring(0, key.indexOf('|'));
            st.failedTool = label.matches("[a-zA-Z0-9_.:-]{1,96}") ? label : "";
            st.failedCall = clean(callId).matches("[a-zA-Z0-9_.:-]{1,160}") ? clean(callId) : "";
            if (!Arrays.asList("permission","missing","space","network","memory","timeout","dependency",
                    "compile","build","other").contains(category)) category = "other";
            st.cause = category;
            st.diagnostic = clean(diagnostic).matches("EACCES|EPERM|ENOENT|ENOSPC|EAI_AGAIN|ETIMEDOUT|ECONNRESET|ECONNREFUSED|(?:TS|CS)[0-9]{3,6}|exit -?[0-9]{1,5}")
                    ? diagnostic : "";
        } else st.completed++;
        if (key.startsWith("PowerShell|")) key = "Bash|";
        return recordResult(st, key + "|" + category, failed);
    }

    static synchronized String onToolResult(String sessionId, String toolName, boolean failed) {
        State st = STATES.get(clean(sessionId));
        return st == null ? "" : recordResult(st, toolName + "|", failed);
    }

    private static String recordResult(State st, String key, boolean failed) {
        if (st.phase != Phase.APPROVED && st.phase != Phase.DELEGATED) return "";
        if (key.startsWith("ToolSearch|") && !failed) return "";
        st.lastActivity = System.currentTimeMillis();
        if (!failed) {
            st.consecutiveFailures = 0;
            st.lastFailure = "";
            return "";
        }
        // Different scripts in the same shell are still one failing step.
        if (key.startsWith("PowerShell|")) key = "Bash|";
        if (!key.equals(st.lastFailure)) st.consecutiveFailures = 0;
        st.lastFailure = key;
        st.updatedAt = st.lastActivity;
        return ++st.consecutiveFailures < st.maxFailures ? "" : limit(st, "failures");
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
        copy.planVersion = st.planVersion;
        copy.approvedVersion = st.approvedVersion;
        copy.pendingPlans.putAll(st.pendingPlans);
        return copy;
    }

    static synchronized void forget(String sessionId) {
        String sid = clean(sessionId);
        STATES.remove(sid);
        if (sid.equals(lastSession)) lastSession = "";
    }

    static synchronized void resetAll() {
        STATES.clear();
        MAIN_SESSIONS.clear();
        lastSession = "";
    }

    // ---------------------------------------------------------------- 文本判定

    private static final String[] STOP_CUES = {
            "先不做", "先别做", "先停", "暂不执行", "暂不开始", "暂缓执行", "取消计划", "停止执行",
            "停止", "取消", "不要执行", "别执行", "不做这个", "不做了",
            "not now", "don't do", "do not do", "cancel", "stop"
    };

    private static final Set<String> CONTINUE_EXACT = new HashSet<>(Arrays.asList(
            "继续", "接着", "接着做", "继续做", "继续吧", "继续执行", "往下",
            "continue", "resume", "go on"));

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

    private static boolean hasStopIntent(String raw) {
        String t = clean(raw);
        if (t.isEmpty()) return false;
        return hasCue(t, t.toLowerCase(Locale.ROOT), STOP_CUES);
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
        String compact = prefix.replaceAll("\\s+", "");
        if (compact.endsWith("不得不") || compact.endsWith("不能不")) return false;
        for (String neg : NEGATIONS) {
            if (compact.endsWith(neg)) return true;
        }
        for (String neg : NEGATIONS_INLINE) {
            int at = compact.lastIndexOf(neg);
            if (at >= 0 && at + neg.length() >= compact.length() - 3) return true;
        }
        return false;
    }

    private static boolean isAdjustOnly(String g) {
        String s = clean(g).toLowerCase(Locale.ROOT).replaceAll("[\\s，。,.!！?？~～…、]+", "");
        return s.isEmpty() || s.equals("我来调整") || s.equals("调整") || s.equals("调整计划") || s.equals("修改")
                || s.equals("我要调整") || s.equals("我来改") || s.equals("adjust") || s.equals("change")
                || s.equals("adjust the plan") || s.equals("modify");
    }

    private static boolean isContinuationExact(String t) {
        if (t.isEmpty()) return false;
        String s = t.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        while (s.endsWith("。") || s.endsWith(".") || s.endsWith("！") || s.endsWith("!")) {
            s = s.substring(0, s.length() - 1);
        }
        return CONTINUE_EXACT.contains(s);
    }

    /**
     * 从答案中只识别 App 计划卡按钮写入的固定值。
     * 返回 null 时（普通标签、用户自由输入、空串）调用方不得据此批准或委托。
     */
    private static String decisionToken(Object answers) {
        java.util.List<String> vals = new java.util.ArrayList<>();
        collectStrings(answers, vals, 0);
        if (vals.size() != 1) return null;
        for (String v : vals) {
            String s = v.trim();
            if (s.equals(TOKEN_APPROVE) || s.startsWith(TOKEN_APPROVE + "\n{")) return TOKEN_APPROVE;
            if (s.equals(TOKEN_DELEGATE) || s.startsWith(TOKEN_DELEGATE + "\n{")) return TOKEN_DELEGATE;
            if (s.equals(TOKEN_PAUSE)) return TOKEN_PAUSE;
            if (s.equals(TOKEN_ADJUST) || s.startsWith(TOKEN_ADJUST + "\n") || s.startsWith(TOKEN_ADJUST + " ")) {
                return TOKEN_ADJUST;
            }
        }
        return null;
    }

    private static String adjustText(Object answers) {
        java.util.List<String> vals = new java.util.ArrayList<>();
        collectStrings(answers, vals, 0);
        for (String v : vals) {
            String s = v.trim();
            if (s.startsWith(TOKEN_ADJUST)) {
                String rest = s.substring(TOKEN_ADJUST.length()).trim();
                return rest;
            }
        }
        return "";
    }

    private static void collectStrings(Object v, java.util.List<String> out, int depth) {
        if (v == null || depth > 4) return;
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                Object x = o.opt(it.next());
                if (x != null && x != JSONObject.NULL) collectStrings(x, out, depth + 1);
            }
        } else if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            for (int i = 0; i < a.length(); i++) collectStrings(a.opt(i), out, depth + 1);
        } else if (v instanceof String) {
            String s = ((String) v).trim();
            if (!s.isEmpty()) out.add(s);
        }
    }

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
