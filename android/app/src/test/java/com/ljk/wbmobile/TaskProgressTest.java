package com.ljk.wbmobile;

import com.ljk.wbmobile.TaskProgress.Snapshot;
import com.ljk.wbmobile.TaskProgress.Stage;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class TaskProgressTest {
    private static JSONObject update(String type, JSONObject fields) throws Exception {
        return new JSONObject().put("method", "session/update").put("params",
                new JSONObject().put("sessionId", "s").put("update", fields.put("sessionUpdate", type)));
    }

    @Test public void stagesAreCoalescedAndSnapshotsAreImmutable() throws Exception {
        TaskProgress p = new TaskProgress();
        Snapshot initial = new Snapshot(p);
        JSONObject chunk = update("agent_thought_chunk", new JSONObject().put("content", "私人内容"));
        assertTrue(p.accept(chunk, 1));
        for (int i = 0; i < 100; i++) assertFalse(p.accept(chunk, 2));
        assertEquals(Stage.THINKING, p.stage());
        JSONObject tool = update("tool_call", new JSONObject().put("toolCallId", "a").put("title", "/sdcard/私人文件"));
        assertTrue(p.accept(tool, 3));
        assertFalse(p.accept(tool, 4));
        assertTrue(p.accept(update("tool_call", new JSONObject().put("toolCallId", "b")), 5));
        Snapshot running = new Snapshot(p);
        assertEquals(2, running.steps);
        assertEquals(initial.started, running.started);
        assertEquals(Stage.TOOL, running.stage);
        assertEquals(Stage.STARTING, initial.stage);
        assertEquals(0, initial.steps);
        assertTrue(p.accept(update("agent_message_chunk", new JSONObject()), 6));
        assertEquals(Stage.REPLYING, p.stage());
        assertFalse(p.accept(update("usage_update", new JSONObject()), 7));
    }

    @Test public void contextIsShownFromSeventyWithoutRetriggeringPermissionAlerts() throws Exception {
        TaskProgress p = new TaskProgress();
        JSONObject data = new JSONObject().put("size", 1000).put("used", 699);
        assertFalse(p.accept(update("usage_update", data), 1));
        assertEquals(0, new Snapshot(p).contextPercent);
        assertTrue(p.accept(update("usage_update", data.put("used", 700)), 2));
        assertEquals(70, new Snapshot(p).contextPercent);
        assertFalse(p.accept(update("usage_update", data), 3));
        assertTrue(p.accept(update("usage_update", data.put("used", 899)), 4));
        assertEquals(89, new Snapshot(p).contextPercent);
        assertTrue(p.accept(new JSONObject().put("method", "session/request_permission").put("id", 25), 5));
        assertFalse(p.accept(update("usage_update", data.put("used", 900)), 6));
        assertFalse(p.accept(update("usage_update", new JSONObject().put("used", 0).put("size", 0)), 7));
        assertEquals(Stage.PERMISSION, p.stage());
        assertTrue(p.resolved(25, null));
        assertEquals(90, new Snapshot(p).contextPercent);
        assertTrue(p.accept(update("usage_update", data.put("used", 200)), 8));
        assertEquals(0, new Snapshot(p).contextPercent);
    }

    @Test public void stoppedReplyIdsAreSessionScopedAndBounded() throws Exception {
        WbAcpClient.StoppedReplies history = new WbAcpClient.StoppedReplies();
        TaskProgress p = new TaskProgress();
        p.accept(update("agent_message_chunk", new JSONObject().put("content", "不保存正文")), 1);
        history.record("s", p.replyKey());
        assertTrue(history.forSession("s").isEmpty());
        p.accept(update("agent_message_chunk", new JSONObject().put("_meta",
                new JSONObject().put("codebuddy.ai/requestId", "r1"))), 2);
        assertEquals("r:r1", p.replyKey());
        p.accept(update("agent_message_chunk", new JSONObject().put("_meta",
                new JSONObject().put("codebuddy.ai/messageId", "a"))), 3);
        p.accept(update("agent_message_chunk", new JSONObject().put("messageId", "compact")
                .put("_meta", new JSONObject().put("codebuddy.ai/isCompactInternal", true))), 4);
        history.record("s", p.replyKey());
        assertEquals(Collections.singletonList("m:a"), history.forSession("s"));
        assertTrue(history.forSession("other").isEmpty());
        for (int i = 0; i < 128; ++i) history.record("other", "m:" + i);
        assertTrue(history.forSession("s").isEmpty());
        assertEquals(128, history.forSession("other").size());
    }

    @Test public void directQuestionsWaitUntilAnsweredAndReplayOnlyOnce() throws Exception {
        TaskProgress p = new TaskProgress();
        JSONObject q = new JSONObject().put("method", "_codebuddy.ai/question");
        assertFalse(p.accept(q, 1));
        q.put("id", "qa-1");
        assertTrue(p.accept(q, 2));
        assertEquals(Stage.QUESTION, new Snapshot(p).stage);
        assertTrue(p.neededForReplay(2));
        assertFalse(p.accept(q, 3));
        assertFalse(p.resolved("other", null));
        assertTrue(p.resolved("qa-1", null));
        assertFalse(p.neededForReplay(2));
        assertEquals(Collections.singletonList("acp:qa-1"), p.answeredKeys());
        assertFalse(p.accept(q, 4));
        assertFalse(p.stage().waiting());
    }

    @Test public void permissionAndQuestionSurviveProgressUntilEachReplySucceeds() throws Exception {
        TaskProgress p = new TaskProgress();
        JSONObject question = new JSONObject().put("toolName", "AskUserQuestion").put("interruptionId", "q");
        JSONObject wrapped = update("session_info_update", new JSONObject().put("_meta",
                new JSONObject().put("codebuddy.ai/interruptionRequest", question)));
        assertTrue(p.accept(wrapped, 1));
        assertEquals(Stage.QUESTION, p.stage());
        JSONObject permission = new JSONObject().put("method", "session/request_permission").put("id", 7);
        assertTrue(p.accept(permission, 2));
        assertFalse(p.accept(permission, 3));
        assertFalse(p.accept(update("agent_message_chunk", new JSONObject()), 4));
        assertFalse(p.resolved(8, null));
        assertEquals(Stage.PERMISSION, p.stage());
        assertTrue(p.resolved(7, null));
        assertEquals(Stage.QUESTION, p.stage());
        assertTrue(p.resolved(null, new JSONObject().put("interruptionId", "q").put("toolCallId", "q")));
        assertEquals(Stage.REPLYING, p.stage());
        assertFalse(p.accept(wrapped, 5));
        assertFalse(p.accept(permission, 6));
    }

    @Test public void interruptionWithoutIdUsesLastToolAsInFlutter() throws Exception {
        TaskProgress p = new TaskProgress();
        p.accept(update("tool_call", new JSONObject().put("toolCallId", "t")), 1);
        assertTrue(p.accept(update("interruption_request", new JSONObject().put("reason", "不要展示")), 2));
        assertEquals(Stage.PERMISSION, p.stage());
        assertTrue(p.resolved(null, new JSONObject().put("toolCallId", "t")));
        assertEquals(Stage.TOOL, p.stage());
    }

    @Test public void completionFailureAndStopAreFinalAndOnlyBackgroundNeedsAlerts() throws Exception {
        for (Stage stage : Stage.values()) {
            assertFalse(stage.remind(true));
            assertEquals(stage.waiting() || stage == Stage.DONE || stage == Stage.FAILED || stage == Stage.AUTO_PAUSED, stage.remind(false));
        }
        TaskProgress p = new TaskProgress();
        p.accept(update("interruption_request", new JSONObject().put("toolCallId", "t")), 1);
        assertTrue(p.move(Stage.STOPPING));
        assertFalse(p.accept(new JSONObject().put("result", new JSONObject()), 2));
        assertTrue(p.move(Stage.STOPPED));
        assertFalse(p.move(Stage.DONE));
        assertFalse(p.resolved(null, new JSONObject().put("toolCallId", "t")));
        assertEquals(Stage.STOPPED, p.stage());
        TaskProgress done = new TaskProgress();
        assertTrue(done.accept(new JSONObject().put("result", new JSONObject().put("stopReason", "end_turn")), 3));
        assertEquals(Stage.DONE, done.stage());
        TaskProgress failed = new TaskProgress();
        assertTrue(failed.accept(new JSONObject().put("result", new JSONObject().put("stopReason", "refusal")), 4));
        assertEquals(Stage.FAILED, failed.stage());
        TaskProgress broken = new TaskProgress();
        assertTrue(broken.accept(new JSONObject().put("error", new JSONObject()), 5));
        assertEquals(Stage.FAILED, broken.stage());
    }

    @Test public void stopIsBoundToSingleTurnAndReplaysOneRecognizableTerminal() throws Exception {
        WbAcpClient.Turn old = new WbAcpClient.Turn("shared", "s", 4);
        WbAcpClient.Turn next = new WbAcpClient.Turn("shared", "s", 5);
        String actionId = old.progress.actionId;
        assertTrue(old.matchesStop(actionId, true));
        assertFalse(next.matchesStop(actionId, true));
        assertFalse(old.matchesStop("shared", true));
        assertTrue(old.matchesStop("shared", false));
        JSONObject cancelled = new JSONObject(old.stopEvent(true));
        assertEquals("cancelled", cancelled.getJSONObject("result").getString("stopReason"));
        assertFalse(next.accept(cancelled));
        assertTrue(old.accept(cancelled));
        assertFalse(old.accept(cancelled));
        assertNull(old.interrupt("断流"));
        JSONObject failed = new JSONObject(next.stopEvent(false));
        assertTrue(failed.has("error"));
        assertTrue(failed.isNull("id"));
        assertTrue(next.accept(failed));
        assertFalse(next.accept(failed));
    }

    @Test public void standaloneUsageMustBeIdleAndExplicitlyMatchCurrentSession() throws Exception {
        JSONObject params = update("usage_update", new JSONObject()).getJSONObject("params");
        assertTrue(WbAcpClient.idleUsage(params, "s", true));
        assertFalse(WbAcpClient.idleUsage(params, "s", false));
        assertFalse(WbAcpClient.idleUsage(params, "other", true));
        assertFalse(WbAcpClient.idleUsage(params, null, true));
        params.remove("sessionId");
        assertFalse(WbAcpClient.idleUsage(params, "s", true));
        JSONObject tool = update("tool_call", new JSONObject()).getJSONObject("params");
        assertFalse(WbAcpClient.idleUsage(tool, "s", true));
    }

    @Test public void activityRecoveryUsesOnlyTurnMetadataAndSuccessfulAnswers() throws Exception {
        Map<String, Object> env = new HashMap<>();
        WbAcpClient.writeTurnState(env, null, null, false);
        assertNull(env.get("acpTurn"));
        assertEquals(false, env.get("acpLastCompleted"));
        WbAcpClient.Turn t = new WbAcpClient.Turn("token", "s", 4);
        TaskProgress p = t.progress;
        p.accept(update("tool_call", new JSONObject().put("toolCallId", "tool").put("title", "私人文件")), 1);
        p.accept(new JSONObject().put("method", "session/request_permission").put("id", 9), 2);
        JSONObject request = new JSONObject().put("interruptionId", "q").put("toolCallId", "tool")
                .put("toolName", "AskUserQuestion").put("reason", "私人内容");
        p.accept(update("interruption_request", request), 3);
        p.resolved(9, null);
        WbAcpClient.writeTurnState(env, t, null, true);
        assertEquals("token", env.get("acpTurn"));
        assertEquals("tool", env.get("acpLastToolId"));
        assertEquals(p.started, env.get("acpStartedAt"));
        assertEquals(false, env.get("acpLastCompleted"));
        assertEquals(false, env.get("acpStopping"));
        assertFalse(env.toString().contains("私人"));
        p.resolved(null, request);
        assertEquals(Collections.singletonList("acp:9"), env.get("acpAnswered"));

        t.finished = true;
        p.move(Stage.STOPPING);
        WbAcpClient.writeTurnState(env, t, t, true);
        assertEquals(true, env.get("acpStopping"));
        assertEquals("token", env.get("acpTurn"));
        assertTrue(((List<?>) env.get("acpAnswered")).contains("interrupt:tool:q"));
        WbAcpClient.writeTurnState(env, t, null, true);
        assertNull(env.get("acpTurn"));
        assertEquals(true, env.get("acpLastCompleted"));
        assertEquals(Collections.emptyList(), env.get("acpAnswered"));
        assertEquals("", env.get("acpLastToolId"));
        assertEquals(0L, env.get("acpStartedAt"));
    }

    @Test public void replayPreservesUnansweredRequestsAndOriginalNumbersWithinBound() throws Exception {
        WbAcpClient.ReplayBuffer buffer = new WbAcpClient.ReplayBuffer();
        WbAcpClient.Turn t = new WbAcpClient.Turn("token", "s", 4);
        t.progress.accept(update("tool_call", new JSONObject().put("toolCallId", "tool")), 1);
        t.progress.accept(update("interruption_request", new JSONObject()
                .put("toolCallId", JSONObject.NULL).put("interruptionId", JSONObject.NULL)), 2);
        t.progress.accept(new JSONObject().put("method", "session/request_permission").put("id", 7), 3);
        for (int i = 1; i <= 3500; i++) buffer.append(i, "event" + i, t.token, t);
        List<Integer> replay = new ArrayList<>();
        WbAcpClient.Sink sink = (seq, raw, token) -> {
            assertEquals("event" + seq, raw);
            assertEquals(t.token, token);
            replay.add(seq);
        };
        assertEquals(3000, buffer.replayFrom(0, sink));
        assertTrue(replay.contains(1));
        assertTrue(replay.contains(2));
        assertTrue(replay.contains(3));
        assertFalse(replay.contains(4));
        assertEquals(2, buffer.replayFrom(3498, null));
        t.progress.resolved(null, new JSONObject().put("toolCallId", "tool"));
        buffer.append(3501, "event3501", t.token, t);
        buffer.append(3502, "event3502", t.token, t);
        replay.clear();
        assertEquals(3000, buffer.replayFrom(0, sink));
        assertEquals(Integer.valueOf(3), replay.get(0));
        t.progress.resolved(7, null);
        buffer.append(3503, "event3503", t.token, t);
        replay.clear();
        buffer.replayFrom(0, sink);
        assertFalse(replay.contains(3));
        buffer.clear();
        assertEquals(0, buffer.replayFrom(0, sink));
    }
}
