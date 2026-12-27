package com.ljk.wbmobile;

import android.content.Context;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import static com.ljk.wbmobile.LocalServer.json;
import static com.ljk.wbmobile.LocalServer.object;
import static com.ljk.wbmobile.LocalServer.writeAll;

final class OpenAiHandler {
    private final Context app;

    OpenAiHandler(Context app) { this.app = app; }

    // ---------------------------------------------------------------- OpenAI 兼容网关

    /**
     * OpenAI 兼容端点。
     *
     * 目的：让 twoyi（Mobilerun）这类把「大脑」当成 OpenAI Chat Completions 的客户端，
     * 可以直接用 WorkBuddy 的账号和模型 —— twoyi 那边只需在「自定义 OpenAI」里填
     * base_url = http://127.0.0.1:&lt;本机端口&gt;/v1、api_key = 下面的口令。
     *
     * 接入密钥单独加密保存，每次请求都使用独立会话。
     */
    void handle(String method, String path, byte[] body, OutputStream outputStream) throws IOException {
        GwLog.i("REQ " + method + " " + path + " bytes=" + body.length);
        try {
            if (path.endsWith("/models")) {
                if (!"GET".equals(method)) {
                    writeAll(outputStream, 405, "application/json; charset=utf-8",
                            ("{\"error\":{\"message\":\"method not allowed\"}}")
                                    .getBytes(StandardCharsets.UTF_8));
                    return;
                }
                json(outputStream, openaiModelsJson());
                return;
            }
            if (path.endsWith("/chat/completions")) {
                if (!"POST".equals(method)) {
                    writeAll(outputStream, 405, "application/json; charset=utf-8",
                            ("{\"error\":{\"message\":\"method not allowed\"}}")
                                    .getBytes(StandardCharsets.UTF_8));
                    return;
                }
                handleChatCompletion(body, outputStream);
                return;
            }
            writeAll(outputStream, 404, "application/json; charset=utf-8",
                    ("{\"error\":{\"message\":\"unknown route\"}}")
                            .getBytes(StandardCharsets.UTF_8));
        } catch (Throwable th) {
            writeAll(outputStream, 500, "application/json; charset=utf-8",
                    object("error", object("message", "Request failed", "type", "server_error"))
                            .toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** OpenAI 风格的模型列表 */
    private String openaiModelsJson() {
        JSONArray data = new JSONArray();
        try {
            String raw = WbAcpClient.get().modelsJson().trim();
            JSONArray models = raw.startsWith("[") ? new JSONArray(raw) :
                    new JSONObject(raw).optJSONArray("availableModels");
            for (int i = 0; models != null && i < models.length(); i++) {
                JSONObject m = models.optJSONObject(i);
                if (m == null) continue;
                String id = m.optString("modelId", m.optString("id", ""));
                if (!id.isEmpty()) data.put(object("id", id, "object", "model",
                        "created", 0, "owned_by", "workbuddy"));
            }
        } catch (Exception ignored) {
            // 模型列表暂不可用，仍返回有效的列表响应。
        }
        return object("object", "list", "data", data).toString();
    }

    static JSONObject completion(String id, long created, String model, boolean stream,
                                 JSONObject message, String finish) {
        JSONObject choice = object("index", 0, stream ? "delta" : "message", message,
                "finish_reason", finish == null ? JSONObject.NULL : finish);
        return object("id", id, "object", stream ? "chat.completion.chunk" : "chat.completion",
                "created", created, "model", model, "choices", new JSONArray().put(choice));
    }

    private static void frame(OutputStream out, JSONObject data) throws IOException {
        writeChunk(out, ("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
    }

    /** 处理一次 /v1/chat/completions */
    private void handleChatCompletion(byte[] body, OutputStream outputStream) throws Exception {
        String rawBody = body == null ? "{}" : new String(body, StandardCharsets.UTF_8);
        JSONObject req;
        try {
            req = new JSONObject(rawBody.isEmpty() ? "{}" : rawBody);
        } catch (JSONException je) {
            writeAll(outputStream, 400, "application/json; charset=utf-8",
                    ("{\"error\":{\"message\":\"invalid json body\",\"type\":\"invalid_request_error\"}}")
                            .getBytes(StandardCharsets.UTF_8));
            return;
        }
        String model = req.optString("model", "");
        boolean stream = req.optBoolean("stream", false);
        JSONArray messages = req.optJSONArray("messages");
        boolean noTools = "none".equals(req.optString("tool_choice"));
        JSONArray tools = noTools ? null : req.optJSONArray("tools");
        // twoyi 的 native 模式会带 tools（期望原生 tool_calls）；非 native 模式不带，
        // 它自己从文本里解析 <function_calls>。
        boolean nativeMode = tools != null && tools.length() > 0;

        // /v1 外部接口走独立中性引擎（端口 8892、独立中性提示词文件），
        // 不读取本机账号预设、记忆或手机端计划卡，也不与主会话互相改写提示词。
        if (!Engine.ensureExternal(this.app)) {
            writeAll(outputStream, 503, "application/json; charset=utf-8",
                    ("{\"error\":{\"message\":\"external engine unavailable\",\"type\":\"server_error\"}}")
                            .getBytes(StandardCharsets.UTF_8));
            return;
        }
        WbAcpClient acp = WbAcpClient.external();
        try {
            acp.ensureExternalConnection("http://127.0.0.1:" + LocalServer.currentPort());
        } catch (Throwable th) {
            writeAll(outputStream, 503, "application/json; charset=utf-8",
                    ("{\"error\":{\"message\":\"external engine connect failed\",\"type\":\"server_error\"}}")
                            .getBytes(StandardCharsets.UTF_8));
            return;
        }
        String cwd = Engine.homeDir(this.app, Priv.levelNoProbe(this.app)).getAbsolutePath();

        final boolean hasTool = !noTools && WbBrain.hasToolInfo(messages, tools);
        final boolean requireTool = (hasTool && !nativeMode) || "required".equals(req.optString("tool_choice"))
                || req.optJSONObject("tool_choice") != null;
        if (model.isEmpty()) model = "hy3";
        String id = "chatcmpl-" + System.currentTimeMillis();
        long created = System.currentTimeMillis() / 1000L;
        JSONArray toolCalls = null;
        String text;
        String sid = acp.newSessionIsolated(cwd);
        try {
            acp.setModelFor(sid, model);
            setCfgQuietly(acp, sid, "mode", hasTool ? "dontAsk" : "bypassPermissions");
            setCfgQuietly(acp, sid, "thought_level", "low");
            String prompt = WbBrain.buildPrompt(messages, tools,
                    noTools ? WbBrain.STRATEGY_PLAIN : nativeMode && !requireTool ? WbBrain.STRATEGY_OPTIONAL : WbBrain.STRATEGY_CN);
            if (stream && !hasTool && !requireTool) {
                streamText(acp, sid, prompt, outputStream, id, created, model);
                return;
            }
            String reply = acp.promptCollect(sid, prompt, 25000L);
            if (reply == null || reply.trim().isEmpty()) {
                upstreamFailure(outputStream, "empty_response");
                return;
            }
            if (nativeMode) toolCalls = (JSONArray) WbBrain.translate(reply, true)[0];
            boolean valid = nativeMode ? toolCalls != null && toolCalls.length() > 0
                    : hasTool && !WbToolCalls.parse(reply).isEmpty() && !WbBrain.extractBlock(reply).isEmpty();
            if (requireTool && !valid) {
                upstreamFailure(outputStream, "missing_tool_call");
                return;
            }
            text = hasTool && !nativeMode ? WbBrain.extractBlock(reply) : reply;
        } catch (Exception ex) {
            GwLog.i("external request failed: " + ex.getClass().getSimpleName());
            upstreamFailure(outputStream, "upstream_failed");
            return;
        } finally {
            acp.closeSession(sid, cwd);
        }

        boolean calls = toolCalls != null && toolCalls.length() > 0;
        String finish = calls ? "tool_calls" : "stop";
        if (stream) {
            // ★ SSE 不能走 writeAll：它固定写 Content-Length: 0 + Connection: close，
            //   客户端读满 0 字节就认为响应结束 → 拿到的 body 是空的。
            //   这里自己写 header，用 chunked 编码逐帧发。
            beginStream(outputStream);
            try {
                frame(outputStream, completion(id, created, model, true, object("role", "assistant"), null));
                if (calls) {
                    frame(outputStream, completion(id, created, model, true, object("tool_calls", toolCalls), null));
                } else {
                    for (int at = 0; at < text.length();) {
                        int end = Math.min(at + 48, text.length());
                        if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
                        frame(outputStream, completion(id, created, model, true,
                                object("content", text.substring(at, end)), null));
                        at = end;
                    }
                }
                frame(outputStream, completion(id, created, model, true, object(), finish));
                writeChunk(outputStream, "data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            } finally {
                endChunks(outputStream);
            }
            return;
        }

        JSONObject message = object("role", "assistant", "content", calls ? JSONObject.NULL : text);
        if (calls) message.put("tool_calls", toolCalls);
        JSONObject result = completion(id, created, model, false, message, finish);
        json(outputStream, result.toString());
    }

    private static void upstreamFailure(OutputStream out, String reason) throws IOException {
        writeAll(out, 502, "application/json; charset=utf-8",
                object("error", object("type", "server_error", "message", reason))
                        .toString().getBytes(StandardCharsets.UTF_8));
    }

    // Plain chat has no XML tool envelope. Forward the original deltas as they arrive.
    private static void streamText(WbAcpClient acp, String sid, String prompt, OutputStream out,
                                   String id, long created, String model) throws IOException {
        boolean[] started = {false};
        try {
            acp.promptCollectStream(sid, prompt, 25000L, delta -> {
                if (delta.isEmpty()) return;
                try {
                    if (!started[0]) {
                        started[0] = true;
                        beginStream(out);
                        frame(out, completion(id, created, model, true, object("role","assistant"), null));
                    }
                    frame(out, completion(id, created, model, true, object("content",delta), null));
                } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            });
            if (!started[0]) {
                upstreamFailure(out, "empty_response");
                return;
            }
            frame(out, completion(id, created, model, true, object(), "stop"));
        } catch (Exception ex) {
            if (!started[0]) {
                upstreamFailure(out, "upstream_failed");
                return;
            }
            frame(out, object("error", object("type","server_error","message","upstream_interrupted")));
        }
        writeChunk(out, "data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        endChunks(out);
    }

    private static void beginStream(OutputStream out) throws IOException {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\n"
                + "Cache-Control: no-store\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void setCfgQuietly(WbAcpClient acp, String sid, String id, String value) {
        try {
            acp.setConfigOptionFor(sid, id, value);
        } catch (Throwable ignored) {
        }
    }

    /** chunked 编码写一帧 */
    private static void writeChunk(OutputStream os, byte[] data) throws IOException {
        os.write((Integer.toHexString(data.length) + "\r\n").getBytes(StandardCharsets.UTF_8));
        os.write(data);
        os.write("\r\n".getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    /** chunked 结束标记 */
    private static void endChunks(OutputStream os) {
        try {
            os.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (Throwable ignored) {
        }
    }
}
