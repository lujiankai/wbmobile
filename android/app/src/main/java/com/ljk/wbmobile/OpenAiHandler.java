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
        JSONArray tools = req.optJSONArray("tools");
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

        // ★ 多策略重试：单个提示策略的成功率约 75%~100%（实测），
        //   换措辞 + 换模型再试，把成功率拉满。顺序按实测成功率排。
        int[][] plan = {
                {WbBrain.STRATEGY_CN, 0},        // 0 = 用请求里的模型
                {WbBrain.STRATEGY_EN, 1},        // 1 = hy4free
                {WbBrain.STRATEGY_FEWSHOT, 1},
                {WbBrain.STRATEGY_CN, 1},
        };
        String[] fallbacks = {model, "hy4free", "hy4free", "hy4free"};

        final boolean hasTool = WbBrain.hasToolInfo(messages, tools);
        String reply = null;
        String usedModel = model;
        JSONArray toolCalls = null;
        long t0 = System.currentTimeMillis();
        for (int attempt = 0; attempt < plan.length; attempt++) {
            int strategy = plan[attempt][0];
            String m = fallbacks[attempt];
            if (m == null || m.isEmpty()) m = "hy3";
            String sid = acp.newSessionIsolated(cwd);
            long ta = System.currentTimeMillis();
            try {
                GwLog.i("session ok " + (System.currentTimeMillis() - ta) + "ms");
                ta = System.currentTimeMillis();
                acp.setModelFor(sid, m);
                GwLog.i("model ok " + (System.currentTimeMillis() - ta) + "ms");
                // ★ 网关跑在后台没有界面，权限提问没人点「允许」→ 必然卡到超时。
                //   有工具信息时（twoyi 场景）用 dontAsk：引擎照常走完这一轮并给出最终回复，
                //   但不会弹权限询问。
                //   没有工具信息时（普通聊天）用 bypassPermissions —— 引擎在 plan/dontAsk 下
                //   对简单请求经常只吐思考、不出最终回复（实测），那会让网关读到超时。
                ta = System.currentTimeMillis();
                setCfgQuietly(acp, sid, "mode", hasTool ? "dontAsk" : "bypassPermissions");
                GwLog.i("cfg mode " + (System.currentTimeMillis() - ta) + "ms hasTool=" + hasTool);
                ta = System.currentTimeMillis();
                setCfgQuietly(acp, sid, "thought_level", "low");
                GwLog.i("cfg thought " + (System.currentTimeMillis() - ta) + "ms");
                ta = System.currentTimeMillis();
                String p = WbBrain.buildPrompt(messages, tools, strategy);
                String r = acp.promptCollect(sid, p, 25000L);
                boolean hasXml = r != null && !WbBrain.extractBlock(r).isEmpty();
                GwLog.i("attempt=" + attempt + " strategy=" + strategy
                        + " ms=" + (System.currentTimeMillis() - ta)
                        + " len=" + (r == null ? -1 : r.length())
                        + " xml=" + hasXml);
                if (r != null && !r.trim().isEmpty()) {
                    Object[] tr = WbBrain.translate(r, nativeMode);
                    JSONArray tc = (JSONArray) tr[0];
                    boolean hasCall = tc != null && tc.length() > 0;
                    if (hasCall || hasXml) {
                        reply = r;
                        usedModel = m;
                        toolCalls = tc;
                        break;
                    }
                }
            } catch (Throwable th) {
                GwLog.i("attempt=" + attempt + " strategy=" + strategy
                        + " failed: " + th.getClass().getSimpleName());
            } finally {
                acp.closeSession(sid, cwd);
            }
        }
        GwLog.i("total ms=" + (System.currentTimeMillis() - t0)
                + " ok=" + (reply != null) + " native=" + nativeMode);

        String id = "chatcmpl-" + System.currentTimeMillis();
        long created = System.currentTimeMillis() / 1000L;
        if (reply == null) {
            // 全军覆没：降级成普通文本回复，别让 twoyi 卡死
            reply = "";
        }
        String text;
        if (toolCalls != null && toolCalls.length() > 0) {
            text = null;
        } else {
            text = nativeMode ? reply : WbBrain.extractBlock(reply);
            if (text == null || text.isEmpty()) text = reply;
        }
        if (model == null || model.isEmpty()) model = usedModel;

        boolean calls = toolCalls != null && toolCalls.length() > 0;
        String finish = calls ? "tool_calls" : "stop";
        if (stream) {
            // ★ SSE 不能走 writeAll：它固定写 Content-Length: 0 + Connection: close，
            //   客户端读满 0 字节就认为响应结束 → 拿到的 body 是空的。
            //   这里自己写 header，用 chunked 编码逐帧发。
            outputStream.write(("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream; charset=utf-8\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Transfer-Encoding: chunked\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            outputStream.flush();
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
        if (!calls) result.put("usage", object("prompt_tokens", 0, "completion_tokens", 0, "total_tokens", 0));
        json(outputStream, result.toString());
    }

    /** 设配置项，失败不抛（网关不该因为配置问题整个请求挂掉） */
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
