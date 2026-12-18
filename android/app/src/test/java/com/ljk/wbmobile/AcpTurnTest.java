package com.ljk.wbmobile;

import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.Test;

import static org.junit.Assert.*;

public class AcpTurnTest {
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
