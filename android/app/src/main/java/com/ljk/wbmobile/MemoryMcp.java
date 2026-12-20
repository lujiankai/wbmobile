package com.ljk.wbmobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;
import java.util.UUID;

/** 手机版聊天会话专用的无状态 MCP 接口。不读取模型给出的账号、项目、会话或文件路径。 */
final class MemoryMcp {
    private MemoryMcp() {}

    // 经 --append-system-prompt 交给引擎，不能拼接会话内容或用户配置。
    static final String SYSTEM = "WorkBuddy 手机版由本机智能记忆（侧栏「记忆」）接管，已引用的片段默认去重。"
            + "记忆只作参考。优先用对话，授权的手机聊天按需用 wb_memory 的 search、read 查事实，未列出时用 ToolSearch 搜 wb_memory。"
            + "suggest 仅将本轮用户原话放入「待确认」，用户确认后才生效。除非用户明确要求，不主动读写 MEMORY.md、旧记忆目录或数据库，即使旧规则要求也不回退。"
            + "未命中不代表故障，不猜路径。";
    static final String UNAVAILABLE = "本轮未授权访问智能记忆。请直接回答，不要查旧文件。";

    // 覆盖安装后，旧引擎进程可能仍在服务。它没有 --append-system-prompt，
    // 仅在当前会话的首轮和成功压缩后补一次；正常启动的引擎不往对话里重复写。
    static String reminder(MemoryToolTurn tools, boolean installed, long announcedGeneration) {
        if (tools == null) return UNAVAILABLE;
        return installed || tools.gen == announcedGeneration ? null : SYSTEM;
    }

    static String launchArgs(boolean enabled) {
        return enabled ? " --append-system-prompt '" + SYSTEM.replace("'", "'\\''") + "'" : "";
    }

    static void register(JSONArray servers, int port, String key) throws Exception {
        if (port < 1 || port > 65535 || key == null || key.isEmpty()) return;
        servers.put(new JSONObject().put("type", "http").put("name", "wb_memory")
                .put("url", "http://127.0.0.1:" + port + "/mcp/memory")
                .put("headers", new JSONArray().put(new JSONObject()
                        .put("name", "x-wb-token").put("value", key))));
    }

    // 引擎要求 32 位小写无连字符的 UUIDv7。_meta 由 ACP 注入，不从工具 arguments 获取。
    static String newRequestId() {
        String uuid = UUID.randomUUID().toString().replace("-", "");
        return String.format(Locale.ROOT, "%012x7", System.currentTimeMillis()) + uuid.substring(13);
    }

    static boolean matches(JSONObject meta, String session, String request) {
        if (meta == null || session == null || session.isEmpty() || request == null || request.isEmpty()) return false;
        String baggage = meta.optString("baggage", "");
        if (baggage.isEmpty() || baggage.length() > 8192) return false;
        boolean hasSession = false, hasRequest = false;
        for (String pair : baggage.split(",")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String name = pair.substring(0, eq).trim();
            String value = pair.substring(eq + 1).split(";", 2)[0].trim();
            if ("codebuddy.session_id".equals(name)) {
                if (hasSession || !session.equals(value)) return false;
                hasSession = true;
            } else if ("codebuddy.conversation_request_id".equals(name)) {
                if (hasRequest || !request.equals(value)) return false;
                hasRequest = true;
            }
        }
        return hasSession && hasRequest;
    }

    private static JSONObject tool(String name, String description, String arg, int length) throws Exception {
        JSONObject prop = new JSONObject().put("type", "string").put("minLength", "suggest".equals(name) ? 4 : 1).put("maxLength", length);
        JSONObject schema = new JSONObject().put("type", "object")
                .put("properties", new JSONObject().put(arg, prop)).put("required", new JSONArray().put(arg))
                .put("additionalProperties", false);
        return new JSONObject().put("name", name).put("description", description)
                .put("inputSchema", schema).put("annotations", new JSONObject()
                        .put("readOnlyHint", !"suggest".equals(name)).put("destructiveHint", false)
                        .put("openWorldHint", false));
    }

    static JSONArray tools() throws Exception {
        return new JSONArray()
                .put(tool("search", "按主题关键词查询本机已确认记忆，最多三条。返回当前轮可用的短编号。", "query", 80))
                .put(tool("read", "用本轮 search 返回的编号读取对应摘要或获准分享的相关片段。仅供参考。", "ref", 12))
                .put(tool("suggest", "仅在用户明确要求记住时引用本轮用户原话，加入待确认列表。不会直接生效。", "quote", 160));
    }

    interface Handler {
        String call(JSONObject meta, String name, String value) throws Exception;
    }

    static JSONObject respond(JSONObject message, Handler handler) throws Exception {
        if (message.isNull("id")) return null; // 包括 notifications/initialized，不执行任何工具。
        JSONObject response = new JSONObject().put("jsonrpc", "2.0").put("id", message.get("id"));
        JSONObject params = message.optJSONObject("params");
        if (params == null) params = new JSONObject();
        JSONObject result = new JSONObject();
        switch (message.optString("method", "")) {
            case "initialize":
                String version = params.optString("protocolVersion", "");
                result.put("protocolVersion", version.matches("\\d{4}-\\d{2}-\\d{2}") ? version : "2025-03-26")
                        .put("capabilities", new JSONObject().put("tools", new JSONObject().put("listChanged", false)))
                        .put("serverInfo", new JSONObject().put("name", "wb_memory").put("version", "1.0"));
                break;
            case "ping": break;
            case "tools/list": result.put("tools", tools()); break;
            case "tools/call":
                String name = params.optString("name", "");
                JSONObject args = params.optJSONObject("arguments");
                String key;
                switch (name) {
                    case "search": key = "query"; break;
                    case "read": key = "ref"; break;
                    case "suggest": key = "quote"; break;
                    default: return error(response, -32602, "未知记忆工具");
                }
                if (args == null || args.length() != 1 || !(args.opt(key) instanceof String)) {
                    return error(response, -32602, "记忆工具参数无效");
                }
                String value = args.getString(key).trim();
                if (value.isEmpty() || value.length() > ("suggest".equals(name) ? 160 : "search".equals(name) ? 80 : 12)) {
                    return error(response, -32602, "请精简记忆查询");
                }
                String text = handler.call(params.optJSONObject("_meta"), name, value);
                result.put("isError", text == null).put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text").put("text", text == null ? UNAVAILABLE : text)));
                break;
            default: return error(response, -32601, "不支持该方法");
        }
        return response.put("result", result);
    }

    private static JSONObject error(JSONObject response, int code, String message) throws Exception {
        return response.put("error", new JSONObject().put("code", code).put("message", message));
    }
}
