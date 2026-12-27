package com.ljk.wbmobile;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 组装 session/prompt 的 prompt 数组。
 *
 * 规则（和 WbAcpClient 原来的行为保持一致，额外多一个“本轮记忆”part）：
 *   1. 正文统一包 &lt;user_query&gt;…&lt;/user_query&gt;，引擎靠它识别用户真正说了什么；
 *   2. 斜杠命令必须原样发，不能包标签，也不能带记忆；
 *   3. 记忆块是单独的 text part：&lt;system-reminder data-role="memory"&gt;…&lt;/system-reminder&gt;。
 *      引擎的 extractVisiblePromptText / 回放都会把 system-reminder 剥掉，
 *      所以标题、可见文本、回放都不受污染；但它会随 user 消息进入会话历史（“随会话保留”）。
 */
final class PromptParts {
    private PromptParts() {
    }

    /** 只有已注册且不执行工具的控制命令按斜杠命令原样发送；/sdcard/... 等路径按普通消息处理。 */
    static boolean isCommand(String text) {
        return PlanGate.isControlCommand(text);
    }

    static String wrapUserQuery(String text) {
        String t = text == null ? "" : text.trim();
        if (PlanGate.isControlCommand(t)) return t;
        return "<user_query>" + t + "</user_query>";
    }

    /** 拼 prompt 数组：用户正文 → 本轮记忆（可选）→ 附件（可选）。 */
    static JSONArray build(String text, String extraPartsJson, String memoryBlock) throws Exception {
        return build(text, extraPartsJson, memoryBlock, null);
    }

    static JSONArray build(String text, String extraPartsJson, String memoryBlock, String reminder) throws Exception {
        JSONArray parts = new JSONArray();
        parts.put(new JSONObject().put("type", "text").put("text", wrapUserQuery(text)));
        if (!isCommand(text) && reminder != null && !reminder.isEmpty()) {
            parts.put(new JSONObject().put("type", "text")
                    .put("text", "<system-reminder data-role=\"wb-memory-mode\">" + reminder + "</system-reminder>"));
        }
        if (!isCommand(text) && memoryBlock != null && !memoryBlock.isEmpty()) {
            parts.put(new JSONObject().put("type", "text").put("text", memoryBlock));
        }
        if (extraPartsJson != null && !extraPartsJson.isEmpty()) {
            JSONArray extra = new JSONArray(extraPartsJson);
            for (int i = 0; i < extra.length(); i++) parts.put(extra.get(i));
        }
        return parts;
    }

    static String buildJson(String text, String extraPartsJson, String memoryBlock) throws Exception {
        return build(text, extraPartsJson, memoryBlock).toString();
    }
}
