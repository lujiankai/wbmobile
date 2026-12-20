package com.ljk.wbmobile;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class MemoryMcpTest {
    private static Map<String, Object> scope() {
        Map<String, Object> s = new HashMap<>();
        s.put("owner", "user-A");
        s.put("projectId", "project-A");
        s.put("turnId", "turn-A");
        s.put("gen", 3);
        s.put("excluded", Collections.singletonList("removed"));
        return s;
    }

    private static MemoryToolTurn turn() {
        return MemoryToolTurn.open("session-A", "你这工具记忆在哪里", scope());
    }

    private static MemoryRanking.Item note(String id, String summary) {
        MemoryRanking.Item item = new MemoryRanking.Item();
        item.id = id;
        item.revision = 4;
        item.type = "pref";
        item.scope = "user";
        item.ownerId = "user-A";
        item.summary = summary;
        return item;
    }

    private static JSONObject meta(MemoryToolTurn t) throws Exception {
        return new JSONObject().put("baggage", "codebuddy.session_id=" + t.session
                + ",codebuddy.conversation_request_id=" + t.requestId);
    }

    @Test public void receiptsAssociateQueriesWithTheirParentTurnOnly() {
        MemoryToolTurn first = turn();
        String a = first.chargeId(), b = first.chargeId();
        assertTrue(a.startsWith(first.turnId + ":tool:"));
        assertTrue(b.startsWith(first.turnId + ":tool:"));
        assertNotEquals(a, b);
        assertNotEquals(a, turn().chargeId());
    }

    @Test public void launchInstructionsFollowSwitchEvenWithoutPicks() throws Exception {
        assertEquals("", MemoryMcp.launchArgs(false));
        assertTrue(MemoryMcp.launchArgs(true).contains("--append-system-prompt"));
        assertTrue(MemoryMcp.SYSTEM.contains("wb_memory"));
        assertTrue(MemoryMcp.SYSTEM.contains("MEMORY.md"));
        assertTrue(MemoryMcp.SYSTEM.contains("待确认"));
        assertFalse(MemoryMcp.SYSTEM.contains("user-A"));
        JSONArray empty = PromptParts.build("你这工具记忆在哪里", null, "", MemoryMcp.SYSTEM);
        assertEquals(2, empty.length());
        assertTrue(empty.getJSONObject(1).getString("text").startsWith("<system-reminder data-role=\"wb-memory-mode\">"));
        assertEquals(1, PromptParts.build("/compact", null, "x", MemoryMcp.SYSTEM).length());
        assertEquals(1, PromptParts.build("hello", null, "", null).length());
    }

    @Test public void survivingOldEngineGetsOneFallbackPerContext() {
        MemoryToolTurn current = turn();
        assertNull(MemoryMcp.reminder(current, true, -1));
        assertEquals(MemoryMcp.SYSTEM, MemoryMcp.reminder(current, false, -1));
        assertNull(MemoryMcp.reminder(current, false, current.gen));
        assertEquals(MemoryMcp.SYSTEM, MemoryMcp.reminder(current, false, current.gen - 1));
        assertEquals(MemoryMcp.UNAVAILABLE, MemoryMcp.reminder(null, true, -1));
    }

    @Test public void dedicatedRouteDoesNotAcceptOtherCredentials() throws Exception {
        GatewayPolicy policy = new GatewayPolicy("exec", "feishu", "openai");
        assertEquals(GatewayPolicy.Route.MEMORY_MCP, GatewayPolicy.route("/mcp/memory"));
        JSONArray servers = new JSONArray().put(new JSONObject().put("name", "feishu"));
        MemoryMcp.register(servers, 3847, policy.memoryMcp);
        assertEquals("feishu", servers.getJSONObject(0).getString("name"));
        assertEquals("wb_memory", servers.getJSONObject(1).getString("name"));
        assertEquals("http://127.0.0.1:3847/mcp/memory", servers.getJSONObject(1).getString("url"));
        for (String key : Arrays.asList("exec", "feishu", "openai", policy.app, policy.issueWebKey(), policy.memoryMcp)) {
            String head = "POST /mcp/memory HTTP/1.1\r\nHost: 127.0.0.1:3847\r\nx-wb-token: " + key + "\r\n\r\n";
            GatewayRequest req = GatewayRequest.readHead(new ByteArrayInputStream(head.getBytes(StandardCharsets.UTF_8)));
            assertEquals(key.equals(policy.memoryMcp) ? 0 : 401, policy.authorize(req, GatewayPolicy.route(req.path), 3847));
        }
    }

    @Test public void sameSessionDifferentTurnDoesNotAuthorize() throws Exception {
        MemoryToolTurn t = turn();
        assertTrue(t.requestId.matches("^[0-9a-f]{12}7[0-9a-f]{3}[89ab][0-9a-f]{15}$"));
        assertEquals(t.requestId, t.tracking().getString("codebuddy.ai/conversationRequestId"));
        assertTrue(t.matches(meta(t)));
        assertFalse(t.matches(meta(turn())));
        assertFalse(t.matches(null));
        assertFalse(t.matches(new JSONObject().put("baggage", "codebuddy.session_id=session-A")));
        String ok = meta(t).getString("baggage");
        assertFalse(t.matches(new JSONObject().put("baggage", ok.replace("session-A", "session-B"))));
        assertFalse(t.matches(new JSONObject().put("baggage", ok + ",codebuddy.session_id=session-A")));
        assertFalse(t.matches(new JSONObject().put("baggage", ok + ",codebuddy.conversation_request_id=old")));
    }

    @Test public void noCapabilityForOptOutPrivateOrMalformedSnapshot() {
        assertNull(MemoryToolTurn.open("session-A", "hello", null));
        for (String prompt : Arrays.asList("  /compact", "", "本次无痕", "不要记住这条",
                "本轮别用智能记忆", "不要查我的记忆", "don't use memory", "登录 password: demoValue")) {
            assertNull(MemoryToolTurn.open("session-A", prompt, scope()));
        }
        for (String field : scope().keySet()) {
            Map<String, Object> incomplete = scope();
            incomplete.remove(field);
            assertNull(MemoryToolTurn.open("session-A", "工具链", incomplete));
        }
    }

    @Test public void rpcOnlyHasThreeNarrowToolsAndNoNotificationSideEffects() throws Exception {
        JSONObject rpc = new JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "initialize");
        JSONObject hello = MemoryMcp.respond(rpc, null).getJSONObject("result");
        assertTrue(hello.getJSONObject("capabilities").has("tools"));
        rpc.put("method", "tools/list");
        JSONArray tools = MemoryMcp.respond(rpc, null).getJSONObject("result").getJSONArray("tools");
        assertEquals(3, tools.length());
        assertEquals("search", tools.getJSONObject(0).getString("name"));
        assertEquals("read", tools.getJSONObject(1).getString("name"));
        assertEquals("suggest", tools.getJSONObject(2).getString("name"));
        MemoryToolTurn t = turn();
        JSONObject arguments = new JSONObject().put("query", "工具链");
        JSONObject params = new JSONObject().put("name", "search").put("arguments", arguments);
        rpc.put("method", "tools/call").put("params", params);
        MemoryMcp.Handler handler = (metadata, name, value) -> t.matches(metadata) ? value : null;
        assertTrue(MemoryMcp.respond(rpc, handler).getJSONObject("result").getBoolean("isError"));
        params.put("_meta", meta(t));
        assertFalse(MemoryMcp.respond(rpc, handler).getJSONObject("result").getBoolean("isError"));
        arguments.put("owner", "user-B");
        assertTrue(MemoryMcp.respond(rpc, null).has("error"));
        arguments.remove("owner");
        params.put("name", "approve");
        assertTrue(MemoryMcp.respond(rpc, null).has("error"));
        rpc.remove("id");
        assertNull(MemoryMcp.respond(rpc, null));
    }

    @Test public void searchAndReadEnforceScopeExcludedStateAndFreshness() {
        MemoryToolTurn t = turn();
        MemoryRanking.Item one = note("real-id", "本机工具链构建配置");
        one.shareBody = true;
        one.body = "本机工具链配置支持 Termux。\n发票颜色为蓝色。";
        MemoryRanking.Item other = note("other", "工具链其他账号");
        other.ownerId = "user-B";
        MemoryRanking.Item project = note("project", "工具链另一个项目");
        project.scope = "project";
        project.projectId = "project-B";
        MemoryRanking.Item removed = note("removed", "工具链已移除");
        MemoryRanking.Item pending = note("draft", "工具链未确认");
        pending.state = "pending";
        MemoryRanking.Item expired = note("expired", "工具链已过期");
        expired.expiresAt = 1L;
        java.util.List<MemoryRanking.Item> all = Arrays.asList(one, other, project, removed, pending, expired);
        assertEquals(0, t.query("read", "real-id", all, Collections.emptyMap(), 1000).tokens);
        MemoryToolTurn.Result r = t.query("search", "工具链", all, Collections.emptyMap(), 1000);
        assertEquals(1, r.hits.size());
        assertTrue(r.text.contains("m1 "));
        assertFalse(r.text.contains("real-id"));
        assertEquals(MemoryRanking.estimateTokens(r.text), r.tokens);
        assertEquals(0, turn().query("read", "m1", all, Collections.emptyMap(), 900).tokens);
        r = t.query("read", "m1", all, Collections.emptyMap(), 900);
        assertTrue(r.text.contains("Termux"));
        assertFalse(r.text.contains("蓝色"));
        assertTrue(r.tokens <= 900);
        assertEquals(0, t.query("read", "m1", all, Collections.emptyMap(), 900).tokens);
        t = turn();
        assertEquals(1, t.query("search", "工具链", all, Collections.emptyMap(), 900).hits.size());
        one.revision++;
        assertEquals(0, t.query("read", "m1", all, Collections.emptyMap(), 900).tokens);
    }

    @Test public void toolResultsRespectConsentBudgetAndDedup() {
        MemoryRanking.Item it = note("m", "手机工具配置");
        it.body = "工具只存本机的私有备注大熊猫";
        java.util.List<MemoryRanking.Item> all = Collections.singletonList(it);
        MemoryToolTurn t = turn();
        assertEquals(0, t.query("search", "大熊猫", all, Collections.emptyMap(), 1000).tokens);
        assertTrue(t.query("search", "手机工具", all, Collections.emptyMap(), 1000).text.contains("m1 "));
        assertFalse(t.query("read", "m1", all, Collections.emptyMap(), 1000).text.contains("熊猫"));
        assertEquals(0, turn().query("search", "手机工具", all, Collections.emptyMap(), 5).tokens);
        assertEquals(0, turn().query("search", "手机工具", all, Collections.singletonMap("m", 4), 900).tokens);
    }

    @Test public void suggestionsAreNeverModelGeneratedContent() {
        MemoryToolTurn t = MemoryToolTurn.open("s", "记住以后打包只用 ARM64", scope());
        assertNull(t.suggest("以后打包只用 x86"));
        MemoryLearn.Candidate c = t.suggest("以后打包只用 ARM64");
        assertNotNull(c);
        assertEquals("project", c.scope);
        assertTrue(c.reason.contains("待确认"));
        assertNull(t.suggest("以后打包只用 ARM64"));
        assertNull(MemoryToolTurn.open("s", "我不喜欢红色", scope()).suggest("喜欢红色"));
        assertNull(MemoryToolTurn.open("s", "点击(123,456)再操作", scope()).suggest("点击(123,456)再操作"));
    }
}
