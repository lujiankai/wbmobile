package com.ljk.wbmobile;

import static org.junit.Assert.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

public class PlanGateTest {
    private static final String SID = "s1";

    @Before public void reset() {
        PlanGate.resetAll();
        PlanGate.setProtectionReady(true, "");
    }

    private static JSONObject answers(String callId, String value) throws Exception {
        JSONObject ans = new JSONObject().put("q", value);
        JSONObject p = new JSONObject().put("sessionId", SID).put("answers", ans);
        if (callId != null) p.put("toolCallId", callId);
        return p;
    }

    private static void askPlan(String callId) {
        assertNull(PlanGate.denyReason(SID, "AskUserQuestion", callId, true));
    }

    private static void answer(String callId, String value) throws Exception {
        PlanGate.onQuestionResolved(SID, answers(callId, value));
    }

    private static void approved() throws Exception {
        PlanGate.beginTask(SID, "读一下下载目录里的报告");
        askPlan("p1");
        answer("p1", PlanGate.TOKEN_APPROVE);
    }

    @Test public void mainSessionMustAskPlanCardBeforeAnyOtherTool() throws Exception {
        PlanGate.beginTask(SID, "读一下下载目录里的报告，告诉我失败原因");
        String r = PlanGate.denyReason(SID, "Read", "c-1", false);
        assertNotNull(r);
        assertTrue(r.contains("AskUserQuestion"));
        assertTrue(r.contains("WB_PLAN"));
        // 普通澄清 AskUserQuestion 可以显示，但不登记为计划卡，仍不能批准
        assertNull(PlanGate.denyReason(SID, "AskUserQuestion", "q-ordinary", false));
        answer("q-ordinary", PlanGate.TOKEN_APPROVE);
        assertNotNull(PlanGate.denyReason(SID, "Read", "c-2", false));
        // 计划卡放行并登记；其它工具仍拦截
        askPlan("p-1");
        assertNotNull(PlanGate.denyReason(SID, "Glob", "c-3", false));
        assertNotNull(PlanGate.denyReason(SID, "Bash", "c-4", false));
    }

    @Test public void approveCardReleasesOnlyCurrentTaskAndNewPromptResets() throws Exception {
        PlanGate.beginTask(SID, "检查设备状态");
        assertNotNull(PlanGate.denyReason(SID, "Bash", "c-0", false));
        askPlan("c-1");
        answer("c-1", PlanGate.TOKEN_APPROVE);
        assertEquals(PlanGate.Phase.APPROVED, PlanGate.stateFor(SID).phase);
        assertNull(PlanGate.denyReason(SID, "Bash", "c-2", false));
        assertNull(PlanGate.denyReason(SID, "Write", "c-3", false));
        // 新任务（即使原请求包含“你看着办”）也必须重新看计划卡
        PlanGate.beginTask(SID, "你看着办，把结果写到文件");
        assertNotNull(PlanGate.denyReason(SID, "Write", "c-4", false));
        assertEquals(PlanGate.Phase.WAITING, PlanGate.stateFor(SID).phase);
    }

    @Test public void adjustTokenKeepsGateClosedWithGuidanceAndNeedsFreshCard() throws Exception {
        PlanGate.beginTask(SID, "清理临时文件");
        askPlan("c-1");
        answer("c-1", PlanGate.TOKEN_ADJUST + "\n只检查第一步");
        String r = PlanGate.denyReason(SID, "Bash", "c-2", false);
        assertNotNull(r);
        assertTrue(r.contains("只检查第一步"));
        assertTrue(r.contains("WB_PLAN"));
        // 旧调用编号不能再次批准
        answer("c-1", PlanGate.TOKEN_APPROVE);
        assertEquals(PlanGate.Phase.ADJUST, PlanGate.stateFor(SID).phase);
        askPlan("c-3");
        answer("c-3", PlanGate.TOKEN_APPROVE);
        assertNull(PlanGate.denyReason(SID, "Bash", "c-4", false));
    }

    @Test public void pauseAndDelegateOnlyFromFixedTokens() throws Exception {
        PlanGate.beginTask(SID, "改配置");
        askPlan("c-1");
        answer("c-1", PlanGate.TOKEN_PAUSE);
        String stop = PlanGate.denyReason(SID, "Edit", "c-2", false);
        assertNotNull(stop);
        assertEquals(PlanGate.Phase.PAUSED, PlanGate.stateFor(SID).phase);
        // 新任务重新开始
        PlanGate.beginTask(SID, "解释一下配置");
        askPlan("c-3");
        answer("c-3", PlanGate.TOKEN_DELEGATE);
        assertEquals(PlanGate.Phase.DELEGATED, PlanGate.stateFor(SID).phase);
        assertNull(PlanGate.denyReason(SID, "Read", "c-4", false));
        assertNull(PlanGate.denyReason(SID, "Bash", "c-5", false));
    }

    @Test public void freeTextNeverApprovesOrDelegatesAndStopWins() throws Exception {
        String[] neverApprove = {
                "按计划执行", "你来决定", "不要按计划执行，只解释", "按计划执行是什么意思？先解释",
                "批准计划前，先说明成本", "我刚才说的“你来决定”是什么意思？先别动", "do not approve"
        };
        for (int i = 0; i < neverApprove.length; i++) {
            PlanGate.beginTask(SID, "任务 " + i);
            askPlan("c-" + i);
            answer("c-" + i, neverApprove[i]);
            PlanGate.State st = PlanGate.stateFor(SID);
            assertEquals("自由输入不得批准/委托: " + neverApprove[i], PlanGate.Phase.ADJUST, st.phase);
            assertNotNull(PlanGate.denyReason(SID, "Read", "r-" + i, false));
        }
        // 停止优先于同一句里的委托语
        PlanGate.beginTask(SID, "查资料");
        askPlan("p");
        answer("p", "先不做，你来决定的部分以后再说");
        assertEquals(PlanGate.Phase.PAUSED, PlanGate.stateFor(SID).phase);
        assertNotNull(PlanGate.denyReason(SID, "Read", "r-stop", false));
    }

    @Test public void newPlanCardFreezesOldApprovalUntilDecided() throws Exception {
        approved();
        assertNull(PlanGate.denyReason(SID, "Read", "r1", false));
        // 模型发现需要扩大范围：提交新计划卡，旧批准立即冻结
        askPlan("scope-change");
        assertNotNull(PlanGate.denyReason(SID, "Read", "r2", false));
        assertEquals(PlanGate.Phase.WAITING, PlanGate.stateFor(SID).phase);
        answer("scope-change", PlanGate.TOKEN_PAUSE);
        assertEquals(PlanGate.Phase.PAUSED, PlanGate.stateFor(SID).phase);
        assertNotNull(PlanGate.denyReason(SID, "Read", "r3", false));
        // 暂停后模型不能在同一轮反复弹卡。用户重新发出指令后恢复。
        assertNotNull(PlanGate.denyReason(SID, "AskUserQuestion", "retry", true));
        PlanGate.beginTask(SID, "继续");
        askPlan("p2");
        answer("p2", PlanGate.TOKEN_APPROVE);
        assertNull(PlanGate.denyReason(SID, "Read", "r4", false));
    }

    @Test public void oldAnswerCannotApproveNewTaskAndMissingIdIsRejected() throws Exception {
        PlanGate.beginTask(SID, "旧任务：清理缓存");
        askPlan("old-1");
        PlanGate.beginTask(SID, "新任务：只读查看日志");
        assertNotNull(PlanGate.denyReason(SID, "Read", "r-1", false));
        // 携带旧编号
        answer("old-1", PlanGate.TOKEN_APPROVE);
        assertNotNull(PlanGate.denyReason(SID, "Read", "r-2", false));
        // 新任务唯一待回答提问，但回答不带编号 → 拒绝
        askPlan("new-1");
        answer(null, PlanGate.TOKEN_APPROVE);
        assertEquals(PlanGate.Phase.WAITING, PlanGate.stateFor(SID).phase);
        assertNotNull(PlanGate.denyReason(SID, "Read", "r-3", false));
        // 新任务自己带编号确认
        answer("new-1", PlanGate.TOKEN_APPROVE);
        assertNull(PlanGate.denyReason(SID, "Read", "r-4", false));
    }

    @Test public void wrongDuplicateAndStaleCallIdsIgnored() throws Exception {
        PlanGate.beginTask(SID, "任务");
        askPlan("c-1");
        answer("other", PlanGate.TOKEN_APPROVE);
        assertNotNull(PlanGate.denyReason(SID, "Bash", "c-2", false));
        answer("c-1", PlanGate.TOKEN_ADJUST);
        assertEquals(PlanGate.Phase.ADJUST, PlanGate.stateFor(SID).phase);
        answer("c-1", PlanGate.TOKEN_APPROVE);
        assertEquals(PlanGate.Phase.ADJUST, PlanGate.stateFor(SID).phase);
        askPlan("c-3");
        answer("c-3", PlanGate.TOKEN_APPROVE);
        assertNull(PlanGate.denyReason(SID, "Bash", "c-4", false));
    }

    @Test public void canceledPlanConsumesCallAndKeepsWaiting() throws Exception {
        PlanGate.beginTask(SID, "任务");
        askPlan("c-1");
        PlanGate.onQuestionResolved(SID, new JSONObject().put("sessionId", SID)
                .put("toolCallId", "c-1").put("answers", JSONObject.NULL));
        assertNotNull(PlanGate.denyReason(SID, "Read", "c-2", false));
        answer("c-1", PlanGate.TOKEN_APPROVE);
        assertNotNull(PlanGate.denyReason(SID, "Read", "c-3", false));
        askPlan("c-4");
        answer("c-4", PlanGate.TOKEN_APPROVE);
        assertNull(PlanGate.denyReason(SID, "Read", "c-5", false));
    }

    @Test public void continuationOnlyExactAndPausedNeedsNewPlan() throws Exception {
        approved();
        PlanGate.beginTask(SID, "继续");
        assertNull(PlanGate.denyReason(SID, "Edit", "c-2", false));
        // 带疑问和禁止的“继续”是新任务，不是继续
        PlanGate.beginTask(SID, "继续吗？先别动");
        assertNotNull(PlanGate.denyReason(SID, "Edit", "c-3", false));
        assertEquals(PlanGate.Phase.WAITING, PlanGate.stateFor(SID).phase);
        // 暂停后“继续”需重新计划
        PlanGate.beginTask(SID, "任务");
        askPlan("p1");
        answer("p1", PlanGate.TOKEN_PAUSE);
        PlanGate.beginTask(SID, "继续");
        assertEquals(PlanGate.Phase.WAITING, PlanGate.stateFor(SID).phase);
        assertNotNull(PlanGate.denyReason(SID, "Edit", "c-4", false));
    }

    @Test public void pathsAreTasksButControlCommandsAreExempt() throws Exception {
        PlanGate.beginTask(SID, "/sdcard/Download/a.txt 帮我读一下");
        assertNotNull(PlanGate.denyReason(SID, "Read", "r1", false));
        askPlan("p1");
        answer("p1", PlanGate.TOKEN_APPROVE);
        assertNull(PlanGate.denyReason(SID, "Read", "r2", false));
        // /compact 不重置已有批准
        PlanGate.beginTask(SID, "/compact");
        assertNull(PlanGate.denyReason(SID, "Read", "r3", false));
        // 另一个绝对路径开头的任务是新任务，旧批准作废
        PlanGate.beginTask(SID, "/sdcard/Download/b.txt 帮我读一下");
        assertEquals(PlanGate.Phase.WAITING, PlanGate.stateFor(SID).phase);
        assertNotNull(PlanGate.denyReason(SID, "Read", "r4", false));
    }

    @Test public void externalSessionsAllowedButLostMainStateAndUnreadyProtectionBlocked() throws Exception {
        assertNotNull(PlanGate.denyReason("unknown", "Bash", "x", false));
        assertNotNull(PlanGate.denyReason("", "Read", "x", false));
        PlanGate.registerExternal("v1-session");
        assertNull(PlanGate.denyReason("v1-session", "Bash", "c-0", false));
        // 主会话在用但状态丢失（如被淘汰）→ 拒绝
        PlanGate.closeExternal("v1-session");
        assertNotNull(PlanGate.denyReason("v1-session", "Read", "c-0", false));
        PlanGate.registerMain("main-lost");
        assertNotNull(PlanGate.denyReason("main-lost", "Read", "c-1", false));
        // 保护未就绪 → 主会话工具拒绝，普通 AskUserQuestion 仍可显示
        approved();
        PlanGate.setProtectionReady(false, "计划保护未就绪，请点击重试");
        String r = PlanGate.denyReason(SID, "Read", "c-2", false);
        assertNotNull(r);
        assertTrue(r.contains("未就绪"));
        assertNull(PlanGate.denyReason(SID, "AskUserQuestion", "q-ok", false));
        PlanGate.setProtectionReady(true, "");
        assertNull(PlanGate.denyReason(SID, "Read", "c-3", false));
    }

    @Test public void planQuestionWithoutCallIdCannotBindApproval() throws Exception {
        PlanGate.beginTask(SID, "任务");
        String r = PlanGate.denyReason(SID, "AskUserQuestion", "", true);
        assertNotNull(r);
        assertTrue(r.contains("编号"));
        assertNotNull(PlanGate.denyReason(SID, "Read", "c-1", false));
    }

    @Test public void twoConsecutiveToolFailuresPauseUntilNewPlanAndSuccessResets() throws Exception {
        approved();
        assertEquals("", PlanGate.onToolResult(SID, "Bash", true));
        // 一次成功算新进展，重置计数
        assertEquals("", PlanGate.onToolResult(SID, "Bash", false));
        assertEquals("", PlanGate.onToolResult(SID, "Bash", true));
        // 不同工具的首次失败不能误停，工具发现成功也不能掩盖重复失败。
        assertEquals("", PlanGate.onToolResult(SID, "Read", true));
        assertEquals("", PlanGate.onToolResult(SID, "ToolSearch", false));
        String paused = PlanGate.onToolResult(SID, "Read", true);
        assertTrue(paused.contains("暂停"));
        assertTrue(paused.contains("修改范围"));
        assertEquals(PlanGate.Phase.ADJUST, PlanGate.stateFor(SID).phase);
        String denied = PlanGate.denyReason(SID, "Bash", "c-next", false);
        assertNotNull(denied);
        // 需要重新提交计划卡并由用户决定
        assertNotNull(PlanGate.denyReason(SID, "AskUserQuestion", "premature", true));
        PlanGate.beginTask(SID, "继续");
        askPlan("p-new");
        answer("p-new", PlanGate.TOKEN_APPROVE);
        assertNull(PlanGate.denyReason(SID, "Bash", "c-ok", false));
    }

    @Test public void toolResultsBeforeApprovalAreIgnored() throws Exception {
        PlanGate.beginTask(SID, "任务");
        assertEquals("", PlanGate.onToolResult(SID, "Read", true));
        assertEquals("", PlanGate.onToolResult(SID, "Read", true));
        assertEquals(PlanGate.Phase.WAITING, PlanGate.stateFor(SID).phase);
    }

    @Test public void arrayAnswersFromCardStillRecognizeFixedToken() throws Exception {
        PlanGate.beginTask(SID, "整理文件");
        askPlan("c-1");
        JSONArray arr = new JSONArray().put(PlanGate.TOKEN_APPROVE);
        JSONObject p = new JSONObject().put("sessionId", SID).put("toolCallId", "c-1")
                .put("answers", new JSONObject().put("q", arr));
        PlanGate.onQuestionResolved(SID, p);
        assertNull(PlanGate.denyReason(SID, "Bash", "c-2", false));
    }

    @Test public void staleAndDuplicateResultsCannotPauseFreshPlan() throws Exception {
        approved();
        assertNull(PlanGate.denyReason(SID, "Bash", "old"));
        askPlan("new-plan");
        answer("new-plan", PlanGate.TOKEN_DELEGATE);
        assertEquals("", PlanGate.onToolResult(SID, "Bash", "old", true));
        assertNull(PlanGate.denyReason(SID, "Bash", "one"));
        assertEquals("", PlanGate.onToolResult(SID, "Bash", "one", true));
        assertEquals("", PlanGate.onToolResult(SID, "Bash", "one", true));
        assertNull(PlanGate.denyReason(SID, "PowerShell", "two"));
        assertFalse(PlanGate.onToolResult(SID, "PowerShell", "two", true).isEmpty());
        assertNotNull(PlanGate.denyReason(SID, "Bash", "blocked"));
        PlanGate.beginTask(SID, "重新规划");
        askPlan("renew");
        answer("renew", PlanGate.TOKEN_APPROVE);
        assertNull(PlanGate.denyReason(SID, "Bash", "three"));
        assertEquals("", PlanGate.onToolResult(SID, "Bash", "three", true));
    }

    private static void withLimits(JSONObject limits) throws Exception {
        PlanGate.beginTask(SID, "检查文件");
        askPlan("a");
        assertNotNull(PlanGate.denyReason(SID, "AskUserQuestion", "b", true));
        assertTrue(PlanGate.pending(SID, "a"));
        assertFalse(PlanGate.pending(SID, "b"));
        answer("a", PlanGate.TOKEN_APPROVE + "\n" + limits);
    }

    @Test public void approvalReceiptChecksCurrentCardAndUsageAlreadyReported() throws Exception {
        PlanGate.beginTask(SID, "查询");
        askPlan("a");
        PlanGate.usage(SID, 2);
        JSONObject approval = answers("a", PlanGate.TOKEN_APPROVE + "\n{\"maxCredits\":1}");
        PlanGate.acceptReply(SID, approval, false);
        assertTrue(PlanGate.pending(SID, "a"));
        PlanGate.acceptReply(SID, approval, true);
        assertEquals("credits", PlanGate.hold(SID));
        assertThrows(IllegalStateException.class, () -> PlanGate.acceptReply(SID, approval, true));
        PlanGate.beginTask(SID, "继续");
        assertNotNull(PlanGate.denyReason(SID, "Read"));
    }

    @Test public void scopedFileAccessAndNewApproval() throws Exception {
        withLimits(new JSONObject().put("dir", "/docs"));
        assertNull(PlanGate.denyReason(SID, "Read", "r", false, "/docs/in.txt"));
        assertNotNull(PlanGate.denyReason(SID, "LS", "x", false, "/docs/../docs2"));
        assertNotNull(PlanGate.denyReason(SID, "Read", "y", false, "/docs/in.txt"));
        askPlan("update");
        answer("update", PlanGate.TOKEN_DELEGATE + "\n{\"readOnly\":true}");
        assertNotNull(PlanGate.denyReason(SID, "Bash", "shell"));
    }

    @Test public void limitsApplyBeforeDispatchAndIdleOnlyReminds() throws Exception {
        withLimits(new JSONObject().put("maxTools", 1).put("idleSeconds", 10));
        assertNull(PlanGate.denyReason(SID, "Read", "ok"));
        long now = System.currentTimeMillis() + 12000;
        assertTrue(PlanGate.idle(SID, now));
        assertFalse(PlanGate.idle(SID, now+1));
        assertNotNull(PlanGate.denyReason(SID, "Read", "over"));
        assertEquals("tools", PlanGate.hold(SID));
        assertNotNull(PlanGate.denyReason(SID, "AskUserQuestion", "b", true));
    }

    @Test public void creditsUseHighWaterAndNeverCountDuplicateEvents() throws Exception {
        withLimits(new JSONObject().put("maxCredits", 2.5));
        PlanGate.usage(SID, 2);
        PlanGate.usage(SID, 2);
        assertEquals("", PlanGate.hold(SID));
        PlanGate.usage(SID, new JSONObject().put("a", 2).put("b", .5));
        assertEquals("credits", PlanGate.hold(SID));
        assertNotNull(PlanGate.denyReason(SID, "Read", "blocked"));
    }

    @Test public void failureCausesAreSeparated() throws Exception {
        approved();
        for (String cause : new String[]{"missing", "permission"}) {
            assertNull(PlanGate.denyReason(SID,"Read",cause,false,"/docs/a"));
            assertEquals("", PlanGate.onToolResult(SID,"Read",cause,true,cause));
        }
        assertEquals("", PlanGate.hold(SID));
    }

    @Test public void failedCallsAreGroupedByTarget() throws Exception {
        withLimits(new JSONObject().put("maxFailures", 2));
        for (String path : new String[]{"/a", "/b", "/b"}) {
            assertNull(PlanGate.denyReason(SID, "Read", "r", false, path));
            PlanGate.onToolResult(SID, "Read", "r", true);
        }
        assertEquals("failures", PlanGate.hold(SID));
    }

    @Test public void stopInvalidatesPendingAndApprovedDecisions() throws Exception {
        approved();
        PlanGate.pause(SID);
        assertNotNull(PlanGate.denyReason(SID, "Bash"));
        PlanGate.beginTask(SID, "new");
        askPlan("current");
        PlanGate.pause(SID);
        answer("current", PlanGate.TOKEN_APPROVE);
        assertNotNull(PlanGate.denyReason(SID, "Read"));
    }

    @Test public void rejectAmbiguousOrCrossSessionDecision() throws Exception {
        PlanGate.beginTask(SID, "new");
        askPlan("plan");
        PlanGate.onQuestionResolved(SID, answers("plan", PlanGate.TOKEN_APPROVE).put("sessionId", "other"));
        assertNotNull(PlanGate.denyReason(SID, "Read"));
        JSONObject conflicting = answers("plan", PlanGate.TOKEN_APPROVE);
        conflicting.getJSONObject("answers").put("second", PlanGate.TOKEN_PAUSE);
        PlanGate.onQuestionResolved(SID, conflicting);
        assertNotNull(PlanGate.denyReason(SID, "Read"));
        askPlan("next");
        PlanGate.onQuestionResolved(SID, answers("next", PlanGate.TOKEN_APPROVE).put("decision", "deny"));
        assertNotNull(PlanGate.denyReason(SID, "Read"));
    }

}
