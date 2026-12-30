package com.ljk.wbmobile;

import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.Test;

import static org.junit.Assert.*;

public class AcpTurnTest {
    private static JSONObject planEvent(String session, String id) throws Exception {
        JSONObject q = new JSONObject().put("header","WB_PLAN").put("question","仅只读查看积分，不修改设置");
        JSONObject ir = new JSONObject().put("toolName","AskUserQuestion").put("toolCallId",id)
                .put("interruptionId","ir-"+id).put("toolInput",new JSONObject().put("questions",new JSONArray().put(q)));
        return new JSONObject().put("method","session/update").put("params",new JSONObject()
                .put("sessionId",session).put("update",new JSONObject().put("sessionUpdate","session_info_update")
                .put("_meta",new JSONObject().put("codebuddy.ai/interruptionRequest",ir))));
    }

    private static JSONObject decision(String sid, String call, String token) throws Exception {
        return new JSONObject().put("sessionId",sid).put("toolCallId",call).put("decision","allow")
                .put("_wbPlan",true).put("answers",new JSONObject().put("q_0", token));
    }

    @Test public void livePlanCanBeAnsweredBeforeHookAndLateHookCannotUndoIt() throws Exception {
        for (String token : new String[]{PlanGate.TOKEN_APPROVE, PlanGate.TOKEN_DELEGATE}) {
            PlanGate.resetAll();
            PlanGate.setProtectionReady(true,"");
            String sid = "session", call = "call_1";
            PlanGate.beginTask(sid,"查询积分");
            WbAcpClient.Turn turn = new WbAcpClient.Turn("token",sid,1);
            JSONObject event = planEvent(sid,call);
            assertTrue(turn.accept(event));
            WbAcpClient.rememberQuestionCall(turn,event);
            assertNotNull(PlanGate.denyReason(sid,"Bash","early"));
            JSONObject reply = decision(sid,call,token);
            WbAcpClient.checkPlanReply(turn,call,reply);
            assertFalse(reply.has("_wbPlan"));
            assertNotNull(PlanGate.denyReason(sid,"Bash","beforeAck"));
            PlanGate.acceptReply(sid,reply,true);
            WbAcpClient.rememberQuestionCall(turn,event);
            assertNull(PlanGate.denyReason(sid,"AskUserQuestion",call,true));
            assertFalse(PlanGate.pending(sid,call));
            assertNull(PlanGate.denyReason(sid,"Bash","afterAck"));
            assertThrows(IllegalStateException.class, () ->
                    WbAcpClient.checkPlanReply(turn,call,decision(sid,call,token)));
        }
    }

    @Test public void otherSessionsOrdinaryQuestionsAndPausedTurnsCannotRegisterPlans() throws Exception {
        PlanGate.resetAll();
        PlanGate.setProtectionReady(true,"");
        PlanGate.beginTask("s","任务");
        WbAcpClient.Turn turn = new WbAcpClient.Turn("token","s",1);
        WbAcpClient.rememberQuestionCall(turn,planEvent("unrelated","other"));
        WbAcpClient.rememberQuestionCall(turn,new JSONObject(planEvent("s","plain").toString().replace("WB_PLAN","普通问题")));
        assertFalse(PlanGate.pending("s","other"));
        assertFalse(PlanGate.pending("s","plain"));
        assertNull(PlanGate.denyReason("s","AskUserQuestion","first",true));
        WbAcpClient.rememberQuestionCall(turn,planEvent("s","first"));
        WbAcpClient.rememberQuestionCall(turn,planEvent("s","second"));
        assertTrue(PlanGate.pending("s","first"));
        assertFalse(PlanGate.pending("s","second"));
        PlanGate.pause("s");
        WbAcpClient.rememberQuestionCall(turn,planEvent("s","late"));
        assertFalse(PlanGate.pending("s","late"));
        assertNotNull(PlanGate.denyReason("s","Bash"));
    }

    @Test public void gatewayOnlySelectsAnExplicitOnceOption() throws Exception {
        JSONArray options = new JSONArray()
                .put(new JSONObject().put("optionId", "allow_always"))
                .put(new JSONObject().put("optionId", "reject_once"));
        JSONObject params = new JSONObject().put("options", options);
        JSONObject outcome = WbAcpClient.gatewayPermission(params).getJSONObject("outcome");
        assertEquals("cancelled", outcome.getString("outcome"));
        assertFalse(outcome.has("optionId"));
        options.put(new JSONObject().put("optionId", "option-3").put("kind", "allow_once"));
        outcome = WbAcpClient.gatewayPermission(params).getJSONObject("outcome");
        assertEquals("selected", outcome.getString("outcome"));
        assertEquals("option-3", outcome.getString("optionId"));
        options.put(2, new JSONObject().put("optionId", "allow_once"));
        outcome = WbAcpClient.gatewayPermission(params).getJSONObject("outcome");
        assertEquals("allow_once", outcome.getString("optionId"));
        assertEquals("cancelled", WbAcpClient.gatewayPermission(null)
                .getJSONObject("outcome").getString("outcome"));
    }

    @Test public void streamErrorWithoutIdIsTerminal() throws Exception {
        WbAcpClient.Turn turn = new WbAcpClient.Turn("token", "session", 1);
        assertTrue(turn.accept(new JSONObject("{\"error\":{\"message\":\"已断开\"}}")));
        assertNull(turn.interrupt("重复断流"));
    }

    @Test public void onlyOwnSessionAndTerminalAreAccepted() throws Exception {
        WbAcpClient.Turn turn = new WbAcpClient.Turn("new", "session-a", 42);
        JSONObject otherSession = new JSONObject().put("method", "session/update")
                .put("params", new JSONObject().put("sessionId", "session-b")
                        .put("text", "正文刚好包含 session-a"));
        assertFalse(turn.accept(otherSession));
        assertFalse(turn.accept(new JSONObject("{\"id\":41,\"result\":{}}")));
        assertFalse(turn.accept(new JSONObject("{\"id\":41,\"error\":{}}")));
        assertTrue(turn.accept(new JSONObject("{\"method\":\"session/request_permission\",\"id\":99}")));
        assertFalse(turn.finished);
        assertTrue(turn.accept(new JSONObject("{\"id\":42,\"result\":{}}")));
        assertTrue(turn.finished);
        assertFalse(turn.accept(new JSONObject("{\"id\":42,\"error\":{}}")));
        assertNull(turn.interrupt("回复连接已中断"));
    }

    @Test public void missingTerminalIsReportedOnceAndLateDataIsIgnored() throws Exception {
        WbAcpClient.Turn turn = new WbAcpClient.Turn("token", "session", 5);
        assertTrue(turn.accept(new JSONObject("{\"method\":\"session/update\"}")));
        String message = "接收中断，保留 \"部分内容\"";
        JSONObject failure = new JSONObject(turn.interrupt(message));
        assertEquals(message, failure.getJSONObject("error").getString("message"));
        assertNull(turn.interrupt("重复断流"));
        assertFalse(turn.accept(new JSONObject("{\"id\":5,\"result\":{}}")));
    }

    @Test public void resumeRequiresCorrespondingRpcResult() throws Exception {
        String notification = "data: {\"method\":\"session/update\"}\r\n\r\n";
        String stale = "data: {\"id\":1,\"result\":{}}\r\n\r\n";
        String failure = "data: {\"id\":2,\"error\":{\"message\":\"会话不存在\"}}\r\n\r\n";
        assertThrows(IllegalStateException.class, () -> WbAcpClient.pickResult(stale, 2));
        assertThrows(IllegalStateException.class,
                () -> WbAcpClient.pickResult("{\"id\":2}", 2));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> WbAcpClient.pickResult(notification + stale + failure, 2));
        assertEquals("会话不存在", error.getMessage());
        String ok = "data: {\"id\":2,\"result\":{\"sessionId\":\"old\"}}\r\n\r\n";
        assertEquals("old", WbAcpClient.pickResult(notification + ok, 2).getString("sessionId"));
    }

    @Test public void onlyCurrentExperienceCanReportOnce() throws Exception {
        WbAcpClient.Turn t = new WbAcpClient.Turn("t", "s", 1);
        t.memoryOwner = "one";
        t.experiences.put("m", 4);
        t.experiences.put("left", 2);
        assertNull(t.claimExperience("unrelated", true));
        JSONObject a = t.claimExperience("m", true);
        assertEquals(4, a.getInt("revision"));
        assertEquals("one", a.getString("owner"));
        assertNull(t.claimExperience("m", false));
        t.interrupt("done");
        assertNull(t.claimExperience("left", false));
    }
}
