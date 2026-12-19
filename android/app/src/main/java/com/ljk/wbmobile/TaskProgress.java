package com.ljk.wbmobile;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 仅跟踪通过会话校验的当前轮次。给系统的快照不含正文、工具名称、路径或会话号。 */
final class TaskProgress {
    enum Stage {
        STARTING("正在准备"), THINKING("正在思考"), REPLYING("正在回复"), TOOL("正在调用工具"),
        PERMISSION("等待授权"), QUESTION("等待回答"), STOPPING("正在停止"),
        DONE("任务已完成"), FAILED("任务未完成"), STOPPED("任务已停止");

        final String label;
        Stage(String label) { this.label = label; }
        boolean waiting() { return this == PERMISSION || this == QUESTION; }
        boolean terminal() { return this == DONE || this == FAILED || this == STOPPED; }
        boolean remind(boolean chatVisible) {
            return !chatVisible && (waiting() || this == DONE || this == FAILED);
        }
    }

    static final class Snapshot {
        final Stage stage;
        final long started;
        final int steps;
        final int contextPercent;
        final String actionId;

        Snapshot(TaskProgress task) {
            stage = task.stage();
            started = task.started;
            steps = task.steps;
            contextPercent = task.contextPercent;
            actionId = task.actionId;
        }
    }

    // PendingIntent 的标识独立于 Flutter 的 token，即使进程重启或 token 重用也不能停错。
    final String actionId = UUID.randomUUID().toString();
    final long started = System.currentTimeMillis();
    private final Set<String> tools = new HashSet<>();
    private final Map<String, Request> pending = new HashMap<>();
    private final Set<String> answered = new HashSet<>();
    private String lastToolId = "";
    private int lastToolSeq;
    private Stage current = Stage.STARTING;
    private int steps;
    private int contextPercent;
    private String replyKey = "";

    String replyKey() { return replyKey; }

    // 历史回放有时把 ID 放进 _meta。优先匹配回答本身，缺少消息 ID 时才匹配请求。
    private static String id(JSONObject update, JSONObject meta, String name) {
        if (!update.isNull(name)) return update.optString(name);
        if (meta == null) return "";
        String key = "codebuddy.ai/" + name;
        if (!meta.isNull(key)) return meta.optString(key);
        key = "codebuddy.ai." + name;
        return meta.isNull(key) ? "" : meta.optString(key);
    }

    private void rememberReply(JSONObject update) {
        JSONObject meta = update.optJSONObject("_meta");
        if (meta != null && meta.optBoolean("codebuddy.ai/isCompactInternal")) return;
        String message = id(update, meta, "messageId");
        String request = id(update, meta, "requestId");
        if (!message.isEmpty()) replyKey = "m:" + message;
        else if (!request.isEmpty() && replyKey.isEmpty()) replyKey = "r:" + request;
    }

    private boolean updateUsage(JSONObject update) {
        Object used = update.opt("used"), size = update.opt("size");
        if (!(used instanceof Number) || !(size instanceof Number)) return false;
        double count = ((Number) used).doubleValue(), limit = ((Number) size).doubleValue();
        if (limit < 1 || count < 0 || !Double.isFinite(count) || !Double.isFinite(limit)) return false;
        int percent = (int) Math.min(100, count * 100 / limit);
        // 只随进度显示，不为用量变化重复弹出待授权通知。
        int visible = percent >= 70 ? percent : 0;
        if (visible == contextPercent) return false;
        contextPercent = visible;
        return pending.isEmpty();
    }

    // 只保留请求序号。原事件仍由 ACP 的有界重放缓存持有，避免复制问题、工具参数等。
    private static final class Request {
        final Stage stage;
        final int seq, fallbackToolSeq;

        Request(Stage stage, int seq, int fallbackToolSeq) {
            this.stage = stage;
            this.seq = seq;
            this.fallbackToolSeq = fallbackToolSeq;
        }
    }

    boolean neededForReplay(int seq) {
        for (Request r : pending.values()) {
            if (r.seq == seq || r.fallbackToolSeq == seq) return true;
        }
        return false;
    }

    List<String> answeredKeys() { return new ArrayList<>(answered); }
    String lastToolId() { return lastToolId; }

    Stage stage() {
        if (pending.isEmpty()) return current;
        for (Request r : pending.values()) if (r.stage == Stage.PERMISSION) return Stage.PERMISSION;
        return Stage.QUESTION;
    }

    boolean move(Stage next) {
        if (current.terminal() || (current == Stage.STOPPING && !next.terminal())) return false;
        Stage old = stage();
        if (next.terminal() || next == Stage.STOPPING) pending.clear();
        current = next;
        return old != stage();
    }

    private String interruptionKey(JSONObject p) {
        String id = p.isNull("interruptionId") ? "" : p.optString("interruptionId");
        String tool = p.isNull("toolCallId") ? (id.isEmpty() ? lastToolId : id) : p.optString("toolCallId");
        return "interrupt:" + tool + ":" + id;
    }

    private boolean waiting(String key, Stage stage, int seq, int fallbackToolSeq) {
        if (answered.contains(key) || pending.containsKey(key)) return false;
        Stage old = stage();
        pending.put(key, new Request(stage, seq, fallbackToolSeq));
        return old != stage();
    }

    boolean resolved(Object requestId, JSONObject interruption) {
        Stage old = stage();
        String key = interruption == null ? "acp:" + requestId : interruptionKey(interruption);
        if (pending.remove(key) != null) answered.add(key);
        return old != stage();
    }

    /** 返回值表示可见状态改变。流式内容不会逐字刷新通知。 */
    boolean accept(JSONObject event, int seq) {
        if (current.terminal() || current == Stage.STOPPING) return false;
        if (!event.isNull("error")) return move(Stage.FAILED);
        if (event.has("result")) {
            JSONObject result = event.optJSONObject("result");
            String reason = result == null ? "" : result.optString("stopReason");
            if ("cancelled".equals(reason) || "canceled".equals(reason)) return move(Stage.STOPPED);
            if ("refusal".equals(reason) || "max_tokens".equals(reason)
                    || "max_turn_requests".equals(reason)) return move(Stage.FAILED);
            return move(Stage.DONE);
        }
        String method = event.optString("method");
        if (!event.isNull("id")) {
            if ("session/request_permission".equals(method)) {
                return waiting("acp:" + event.opt("id"), Stage.PERMISSION, seq, 0);
            }
            if ("_codebuddy.ai/question".equals(method)) {
                return waiting("acp:" + event.opt("id"), Stage.QUESTION, seq, 0);
            }
        }
        if (!"session/update".equals(method)) return false;
        JSONObject params = event.optJSONObject("params");
        JSONObject u = params == null ? null : params.optJSONObject("update");
        if (u == null) return false;
        switch (u.optString("sessionUpdate")) {
            case "usage_update": return updateUsage(u);
            case "agent_message_chunk":
                rememberReply(u);
                return move(Stage.REPLYING);
            case "agent_thought_chunk": return move(Stage.THINKING);
            case "tool_call":
                String id = u.isNull("toolCallId") ? "" : u.optString("toolCallId");
                if (!id.isEmpty()) {
                    lastToolId = id;
                    lastToolSeq = seq;
                }
                boolean added = id.isEmpty() || tools.add(id);
                if (added) steps++;
                return move(Stage.TOOL) || (added && pending.isEmpty());
            case "tool_call_update": return move(Stage.TOOL);
            case "session_info_update":
                JSONObject meta = u.optJSONObject("_meta");
                u = meta == null ? null : meta.optJSONObject("codebuddy.ai/interruptionRequest");
                if (u == null) return false;
                // fall through
            case "interruption_request":
                int fallback = u.isNull("toolCallId") && (u.isNull("interruptionId") || u.optString("interruptionId").isEmpty())
                        ? lastToolSeq : 0;
                return waiting(interruptionKey(u), "AskUserQuestion".equals(u.optString("toolName"))
                        ? Stage.QUESTION : Stage.PERMISSION, seq, fallback);
            default: return false;
        }
    }
}
