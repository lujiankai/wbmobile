package com.ljk.wbmobile;

import static org.junit.Assert.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class PlanHooksTest {
    @Test public void mergesHookWithoutDroppingOtherSettingsAndIsIdempotent() throws Exception {
        JSONObject user = new JSONObject()
                .put("model", "deepseek")
                .put("hooks", new JSONObject().put("PreToolUse", new JSONArray()
                        .put(new JSONObject().put("matcher", "Bash").put("hooks", new JSONArray()
                                .put(new JSONObject().put("type", "command").put("command", "echo user-hook"))))
                        .put(new JSONObject().put("matcher", ".*").put("hooks", new JSONArray()
                                .put(new JSONObject().put("type", "command")
                                        .put("command", "'/old/node' '/old/wb-plan-gate.mjs'"))))));
        String cmd = PlanHooks.hookCommand("/data/app/libnode.so", "/data/home/.codebuddy/wb-plan-gate.mjs");
        JSONObject once = PlanHooks.mergeSettings(user, cmd);
        JSONObject twice = PlanHooks.mergeSettings(once, cmd);
        assertEquals("deepseek", twice.getString("model"));
        JSONArray pre = twice.getJSONObject("hooks").getJSONArray("PreToolUse");
        assertEquals(2, pre.length());
        assertTrue(pre.getJSONObject(0).toString().contains("echo user-hook"));
        String ours = pre.getJSONObject(1).toString();
        assertTrue(ours.contains("wb-plan-gate.mjs"));
        assertTrue(ours.contains(PlanHooks.SCRIPT_NAME));
        assertFalse(ours.contains("/old/"));
        assertEquals(once.toString(), twice.toString());
        // 用户原有的 PreToolUse 钩子完整保留
        assertEquals("echo user-hook", pre.getJSONObject(0).getJSONArray("hooks")
                .getJSONObject(0).getString("command"));
        // PostToolUse 钩子也已安装，带 --post 参数，幂等
        JSONArray post = twice.getJSONObject("hooks").getJSONArray("PostToolUse");
        assertEquals(1, post.length());
        assertTrue(post.getJSONObject(0).toString().contains("--post"));
        assertTrue(PlanHooks.hasOurHook(twice, cmd));
        JSONArray failure = twice.getJSONObject("hooks").getJSONArray("PostToolUseFailure");
        assertEquals(1, failure.length());
        assertTrue(failure.toString().contains("--post"));
        // 旧版只装了 PreToolUse 的 settings 会补齐 PostToolUse
        JSONObject onlyPre = new JSONObject().put("hooks", new JSONObject().put("PreToolUse", new JSONArray()
                .put(new JSONObject().put("matcher", ".*").put("hooks", new JSONArray()
                        .put(new JSONObject().put("type", "command")
                                .put("command", "'/old/node' '/old/wb-plan-gate.mjs'"))))));
        JSONObject repaired = PlanHooks.mergeSettings(onlyPre, cmd);
        assertTrue(PlanHooks.hasOurHook(repaired, cmd));
    }

    @Test public void hookScriptUsesDenyProtocolAndLocalToken() {
        String js = PlanHooks.HOOK_JS;
        assertTrue(js.contains("/_plan_gate"));
        assertTrue(js.contains("permissionDecision: 'deny'"));
        assertTrue(js.contains("permissionDecisionReason"));
        assertTrue(js.contains("WB_PRIV_TOKEN"));
        assertTrue(js.contains("WB_PRIV_PORT"));
        // 放行时只输出空对象，不伪造 allow 权限决定（避免绕过引擎自身的权限/授权流程）
        assertFalse(js.contains("permissionDecision: 'allow'"));
        assertTrue(js.contains("process.stdout.write('{}')"));
        // PostToolUse：只上报失败与否，并在网关提示时注入 additionalContext；失败不阻塞工具结果
        assertTrue(js.contains("PostToolUse"));
        assertTrue(js.contains("additionalContext"));
        assertTrue(js.contains("event: 'tool_result'"));
        assertTrue(js.contains("tool_response"));
    }

    @Test public void hookCommandQuotesPathsWithSpaces() {
        String cmd = PlanHooks.hookCommand("/a b/node", "/c'd/script.mjs");
        assertTrue(cmd.startsWith("'/a b/node' "));
        assertTrue(cmd.contains("'/c'\"'\"'d/script.mjs'"));
    }
}
