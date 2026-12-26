package com.ljk.wbmobile;

import static org.junit.Assert.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

public class PlanGateTest {
    @Before public void reset() {
        PlanGate.resetAll();
    }

    private static JSONObject answers(String callId, String value) throws Exception {
        JSONObject ans = new JSONObject().put("q", value);
        JSONObject p = new JSONObject().put("sessionId", "s1").put("answers", ans);
        if (callId != null) p.put("toolCallId", callId);
        return p;
    }

    /** 模拟引擎 PreToolUse 钩子放行一次 AskUserQuestion，并登记该调用编号。 */
    private static void ask(String session, String callId) {
        assertNull(PlanGate.denyReason(session, "AskUserQuestion", callId));
    }

    @Test public void mainSessionMustAskPlanBeforeAnyOtherTool() {
        PlanGate.beginTask("s1", "读一下下载目录里的报告，告诉我失败原因");
        String r = PlanGate.denyReason("s1", "Read", "c-1");
        assertNotNull(r);
        assertTrue(r.contains("AskUserQuestion"));
        assertTrue(r.contains("按计划执行"));
        // 征求意见的交互始终允许
        assertNull(PlanGate.denyReason("s1", "AskUserQuestion", "c-2"));
        // 其它只读工具同样先拦截
        assertNotNull(PlanGate.denyReason("s1", "Glob", "c-3"));
        assertNotNull(PlanGate.denyReason("s1", "Bash", "c-4"));
    }

    @Test public void approvedReleasesOnlyCurrentTaskAndNewPromptResets() throws Exception {
        PlanGate.beginTask("s1", "检查设备状态");
        assertNotNull(PlanGate.denyReason("s1", "Bash", "c-0"));
        ask("s1", "c-1");
        PlanGate.onQuestionResolved("s1", answers("c-1", "按计划执行"));
        assertNull(PlanGate.denyReason("s1", "Bash", "c-2"));
        assertNull(PlanGate.denyReason("s1", "Write", "c-3"));
        // 新任务重新需要确认
        PlanGate.beginTask("s1", "把刚才的结果写到文件");
        assertNotNull(PlanGate.denyReason("s1", "Write", "c-4"));
    }

    @Test public void adjustKeepsGateClosedWithGuidanceAndNeedsFreshQuestion() throws Exception {
        PlanGate.beginTask("s1", "清理临时文件");
        ask("s1", "c-1");
        PlanGate.onQuestionResolved("s1", answers("c-1", "只检查第一步"));
        String r = PlanGate.denyReason("s1", "Bash", "c-2");
        assertNotNull(r);
        assertTrue(r.contains("只检查第一步"));
        assertTrue(r.contains("AskUserQuestion"));
        // 调整后必须重新发起 AskUserQuestion 并确认，旧调用编号无效
        PlanGate.onQuestionResolved("s1", answers("c-1", "按计划执行"));
        assertNotNull(PlanGate.denyReason("s1", "Bash", "c-3"));
        ask("s1", "c-4");
        PlanGate.onQuestionResolved("s1", answers("c-4", "按计划执行"));
        assertNull(PlanGate.denyReason("s1", "Bash", "c-5"));
    }

    @Test public void stopAndDelegatePaths() throws Exception {
        PlanGate.beginTask("s1", "改配置");
        ask("s1", "c-1");
        PlanGate.onQuestionResolved("s1", answers("c-1", "先不做"));
        String stop = PlanGate.denyReason("s1", "Edit", "c-2");
        assertNotNull(stop);
        assertTrue(stop.contains("先不做"));
        // 新任务可重新开始
        PlanGate.beginTask("s1", "解释一下配置");
        assertNotNull(PlanGate.denyReason("s1", "Read", "c-3"));
        ask("s1", "c-4");
        PlanGate.onQuestionResolved("s1", answers("c-4", "你来决定"));
        assertNull(PlanGate.denyReason("s1", "Read", "c-5"));
        assertNull(PlanGate.denyReason("s1", "Bash", "c-6"));
    }

    @Test public void initialDelegationSkipsWaitingButStillShowsPlanByPrompt() {
        PlanGate.beginTask("s1", "你看着办，直接帮我把日志清一下");
        assertNull(PlanGate.denyReason("s1", "Bash", "c-1"));
        PlanGate.beginTask("s2", "查看当前时间");
        assertNotNull(PlanGate.denyReason("s2", "Bash", "c-2"));
    }

    @Test public void continuationInheritsApprovalAndPausedNeedsNewPlan() throws Exception {
        PlanGate.beginTask("s1", "修登录");
        ask("s1", "c-1");
        PlanGate.onQuestionResolved("s1", answers("c-1", "按计划执行"));
        PlanGate.beginTask("s1", "继续");
        assertNull(PlanGate.denyReason("s1", "Edit", "c-2"));
        PlanGate.beginTask("s1", "停，先别做");
        assertNotNull(PlanGate.denyReason("s1", "Edit", "c-3"));
        ask("s1", "c-4");
        PlanGate.onQuestionResolved("s1", answers("c-4", "先不做"));
        PlanGate.beginTask("s1", "继续");
        assertNotNull(PlanGate.denyReason("s1", "Edit", "c-5"));
    }

    @Test public void otherSessionsAndSlashCommandsAreNotGated() throws Exception {
        PlanGate.beginTask("s1", "任务");
        // 未通过 App 主会话登记过的 session（例如 /v1）不拦截
        assertNull(PlanGate.denyReason("v1-session", "Bash", "c-0"));
        // 斜杠命令不改变已有任务状态
        ask("s1", "c-1");
        PlanGate.onQuestionResolved("s1", answers("c-1", "按计划执行"));
        PlanGate.beginTask("s1", "/compact");
        assertNull(PlanGate.denyReason("s1", "Bash", "c-2"));
        PlanGate.forget("s1");
        assertNull(PlanGate.denyReason("s1", "Bash", "c-3"));
    }

    @Test public void arrayAnswersAndReplayIgnored() throws Exception {
        PlanGate.beginTask("s1", "整理文件");
        ask("s1", "c-1");
        JSONArray arr = new JSONArray().put("按计划执行").put("只做第一步");
        JSONObject p = new JSONObject().put("sessionId", "s1").put("toolCallId", "c-1")
                .put("answers", new JSONObject().put("q", arr));
        PlanGate.onQuestionResolved("s1", p);
        assertNull(PlanGate.denyReason("s1", "Bash", "c-2"));
        // 已确认后的迟到/回放答案不改变当前任务
        PlanGate.beginTask("s1", "新任务");
        assertNotNull(PlanGate.denyReason("s1", "Bash", "c-3"));
        // 旧调用的确认不能批准新任务
        PlanGate.onQuestionResolved("s1", answers("c-1", "按计划执行"));
        assertNotNull(PlanGate.denyReason("s1", "Bash", "c-4"));
        ask("s1", "c-5");
        PlanGate.onQuestionResolved("s1", answers("c-5", "按计划执行"));
        PlanGate.onQuestionResolved("s1", answers("c-5", "先不做"));
        assertNull(PlanGate.denyReason("s1", "Bash", "c-6"));
    }

    @Test public void canceledQuestionConsumesCallAndKeepsWaiting() throws Exception {
        PlanGate.beginTask("s1", "任务");
        ask("s1", "c-1");
        PlanGate.onQuestionResolved("s1", new JSONObject().put("sessionId", "s1")
                .put("toolCallId", "c-1").put("answers", JSONObject.NULL));
        assertNotNull(PlanGate.denyReason("s1", "Read", "c-2"));
        // 取消后该次提问已作废，迟到的回答不能再生效
        PlanGate.onQuestionResolved("s1", answers("c-1", "按计划执行"));
        assertNotNull(PlanGate.denyReason("s1", "Read", "c-3"));
        ask("s1", "c-4");
        PlanGate.onQuestionResolved("s1", answers("c-4", "按计划执行"));
        assertNull(PlanGate.denyReason("s1", "Read", "c-5"));
    }

    @Test public void negatedApprovalDoesNotApprove() throws Exception {
        PlanGate.beginTask("s1", "制定执行方案");
        ask("s1", "c-1");
        PlanGate.onQuestionResolved("s1", answers("c-1", "不要按计划执行，只解释"));
        String r = PlanGate.denyReason("s1", "Bash", "c-2");
        assertNotNull("否定句不得被当成批准", r);
        PlanGate.State st = PlanGate.stateFor("s1");
        assertEquals(PlanGate.Phase.ADJUST, st.phase);
        assertTrue(st.guidance.contains("不要按计划执行，只解释"));
        assertTrue(r.contains("不要按计划执行，只解释"));
        // 重新确认后才放行
        ask("s1", "c-3");
        PlanGate.onQuestionResolved("s1", answers("c-3", "按计划执行"));
        assertNull(PlanGate.denyReason("s1", "Bash", "c-4"));
    }

    @Test public void otherNegationForms() throws Exception {
        // 不按计划执行
        PlanGate.beginTask("s1", "任务A");
        ask("s1", "a1");
        PlanGate.onQuestionResolved("s1", answers("a1", "不按计划执行"));
        assertNotNull(PlanGate.denyReason("s1", "Read", "a2"));
        assertEquals(PlanGate.Phase.ADJUST, PlanGate.stateFor("s1").phase);

        // 不要你决定，只解释（不是委托）
        PlanGate.beginTask("s1", "任务B");
        ask("s1", "b1");
        PlanGate.onQuestionResolved("s1", answers("b1", "不要你决定，只解释"));
        assertEquals(PlanGate.Phase.ADJUST, PlanGate.stateFor("s1").phase);
        assertNotNull(PlanGate.denyReason("s1", "Bash", "b2"));

        // 否定停止但批准有效
        PlanGate.beginTask("s1", "任务C");
        ask("s1", "c1");
        PlanGate.onQuestionResolved("s1", answers("c1", "不要停止，按计划执行"));
        assertEquals(PlanGate.Phase.APPROVED, PlanGate.stateFor("s1").phase);
        assertNull(PlanGate.denyReason("s1", "Bash", "c2"));

        // 批准后附带不提额外操作，不应误判成停止
        PlanGate.beginTask("s1", "任务D");
        ask("s1", "d1");
        PlanGate.onQuestionResolved("s1", answers("d1", "按计划执行，不做额外修改"));
        assertEquals(PlanGate.Phase.APPROVED, PlanGate.stateFor("s1").phase);
        assertNull(PlanGate.denyReason("s1", "Bash", "d2"));
    }

    @Test public void oldConfirmationCannotApproveNewTaskInSameSession() throws Exception {
        PlanGate.beginTask("s1", "旧任务：清理缓存");
        ask("s1", "old-1");
        // 用户还没回答旧计划，就发了新任务
        PlanGate.beginTask("s1", "新任务：只读查看日志");
        assertNotNull(PlanGate.denyReason("s1", "Read", "r-1"));
        // 旧计划的确认这时才到达（携带旧调用编号）
        PlanGate.onQuestionResolved("s1", answers("old-1", "按计划执行"));
        assertNotNull("旧确认不能批准新任务", PlanGate.denyReason("s1", "Read", "r-2"));
        // 不带调用编号的旧通道回答也不能批准
        PlanGate.onQuestionResolved("s1", answers(null, "按计划执行"));
        assertNotNull(PlanGate.denyReason("s1", "Read", "r-3"));
        // 新任务自己发起并确认才放行
        ask("s1", "new-1");
        PlanGate.onQuestionResolved("s1", answers("new-1", "按计划执行"));
        assertNull(PlanGate.denyReason("s1", "Read", "r-4"));
    }

    @Test public void wrongOrDuplicateCallIdIgnored() throws Exception {
        PlanGate.beginTask("s1", "任务");
        ask("s1", "c-1");
        // 伪造/不匹配的编号不能批准
        PlanGate.onQuestionResolved("s1", answers("other", "按计划执行"));
        assertNotNull(PlanGate.denyReason("s1", "Bash", "c-2"));
        // 正确编号批准一次
        PlanGate.onQuestionResolved("s1", answers("c-1", "按计划执行"));
        assertNull(PlanGate.denyReason("s1", "Bash", "c-3"));

        // 调整后同一编号重复回放不能把"按计划执行"补上
        PlanGate.beginTask("s1", "任务2");
        ask("s1", "c-4");
        PlanGate.onQuestionResolved("s1", answers("c-4", "只做第一步"));
        assertEquals(PlanGate.Phase.ADJUST, PlanGate.stateFor("s1").phase);
        PlanGate.onQuestionResolved("s1", answers("c-4", "按计划执行"));
        assertNotNull(PlanGate.denyReason("s1", "Bash", "c-5"));
        assertEquals(PlanGate.Phase.ADJUST, PlanGate.stateFor("s1").phase);
    }

    @Test public void directQuestionWithoutCallIdOnlyConsumesSolePending() throws Exception {
        PlanGate.beginTask("s1", "任务");
        ask("s1", "c-1");
        // 直接 question 通道（无 toolCallId）且仅一个待回答提问 → 接受
        PlanGate.onQuestionResolved("s1", answers(null, "按计划执行"));
        assertEquals(PlanGate.Phase.APPROVED, PlanGate.stateFor("s1").phase);

        // 多个待回答提问时无法确定归属，拒绝
        PlanGate.beginTask("s1", "任务2");
        ask("s1", "c-2");
        ask("s1", "c-3");
        PlanGate.onQuestionResolved("s1", answers(null, "按计划执行"));
        assertEquals(PlanGate.Phase.WAITING, PlanGate.stateFor("s1").phase);
        assertNotNull(PlanGate.denyReason("s1", "Bash", "c-4"));
    }

    @Test public void continuationInvalidatesOldPendingQuestion() throws Exception {
        PlanGate.beginTask("s1", "整理日志");
        ask("s1", "c-1");
        PlanGate.beginTask("s1", "继续");
        // 继续继承待确认状态，但旧提问已作废
        PlanGate.onQuestionResolved("s1", answers("c-1", "按计划执行"));
        assertNotNull(PlanGate.denyReason("s1", "Bash", "c-2"));
        ask("s1", "c-3");
        PlanGate.onQuestionResolved("s1", answers("c-3", "按计划执行"));
        assertNull(PlanGate.denyReason("s1", "Bash", "c-4"));
    }

    @Test public void negatedContinuationAndDelegationPromptAreNotSpecial() throws Exception {
        PlanGate.beginTask("s1", "任务");
        ask("s1", "c-1");
        PlanGate.onQuestionResolved("s1", answers("c-1", "按计划执行"));
        PlanGate.beginTask("s1", "不要继续");
        assertNotNull("“不要继续”不是继续指令", PlanGate.denyReason("s1", "Bash", "c-2"));

        PlanGate.beginTask("s2", "不要你决定，只解释");
        assertNotNull("否定委托不算委托", PlanGate.denyReason("s2", "Bash", "c-3"));
    }
}
