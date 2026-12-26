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
    }

    @Test public void hookCommandQuotesPathsWithSpaces() {
        String cmd = PlanHooks.hookCommand("/a b/node", "/c'd/script.mjs");
        assertTrue(cmd.startsWith("'/a b/node' "));
        assertTrue(cmd.contains("'/c'\"'\"'d/script.mjs'"));
    }
}
