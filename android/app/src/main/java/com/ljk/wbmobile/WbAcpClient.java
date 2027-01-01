package com.ljk.wbmobile;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ACP 长连接的持有者。
 *
 * 为什么放在 Java 而不是 Dart：Android 会冻结后台 App 的 UI 进程，
 * Flutter 的 Dart isolate 一样被冻。连接只要由 UI 持有，切后台就必然断，
 * 断了就只能重连、重放，还会丢事件。放到这里之后：
 *   · 连接活在前台服务（KeepAlive）里，UI 只是订阅者；
 *   · 事件进环形缓冲（带序号），UI 重连时从上次序号补齐，不丢步。
 *
 * 把 SSE 的原始 data 行转发给 Dart。通知栏只接收阶段与次数，不提取正文。
 */
public final class WbAcpClient {

    private static final String TAG = "WbAcp";
    private static final int BUFFER_MAX = 3000;

    public interface Sink {
        /** 在主线程回调；raw 是 SSE 里 data: 后面的整行 JSON */
        void onEvent(int seq, String raw, String turn);
    }

    private static final class Event {
        final int seq;
        final String raw, turn;

        Event(int seq, String raw, String turn) {
            this.seq = seq;
            this.raw = raw;
            this.turn = turn;
        }
    }

    /** 未答请求及其依赖的工具事件留在原缓存内。允许中间有缺口，重放时保留原序号。 */
    static final class ReplayBuffer {
        private final List<Event> events = new ArrayList<>();

        void append(int seq, String raw, String token, Turn active) {
            events.add(new Event(seq, raw, token));
            if (events.size() <= BUFFER_MAX) return;
            int index = 0;
            if (active != null && !active.finished) {
                while (index < BUFFER_MAX && active.progress.neededForReplay(events.get(index).seq)) index++;
            }
            events.remove(index == BUFFER_MAX ? 0 : index);
        }

        int replayFrom(int fromSeq, Sink sink) {
            int count = 0;
            for (Event event : events) {
                if (event.seq <= fromSeq) continue;
                if (sink != null) sink.onEvent(event.seq, event.raw, event.turn);
                count++;
            }
            return count;
        }

        void clear() { events.clear(); }
    }

    // 请求 id 用于校验引擎回包。turn 标识还要穿过主线程消息队列和历史重放，
    // 以便 Flutter 在停止、重发后也能认出排队中的旧消息。
    static final class Turn {
        final String token, session;
        final Map<String, String> questionCallIds = new java.util.HashMap<>();
        final int requestId;
        final TaskProgress progress = new TaskProgress();
        final java.util.concurrent.CompletableFuture<Void> cancellation = new java.util.concurrent.CompletableFuture<>();
        boolean finished;
        boolean budgetStopping;
        JSONObject pauseReport;
        final java.util.Set<String> refusedRequests = new java.util.HashSet<>();

        boolean analyzing() {
            return !budgetStopping && pauseReport != null && "failures".equals(pauseReport.optString("reason"));
        }

        boolean needsApproval(JSONObject message) {
            String method = message.optString("method");
            if ("session/request_permission".equals(method) || "_codebuddy.ai/question".equals(method)) return true;
            JSONObject params = message.optJSONObject("params");
            JSONObject u = params == null ? null : params.optJSONObject("update");
            if (u == null) return false;
            JSONObject meta = u.optJSONObject("_meta");
            return "interruption_request".equals(u.optString("sessionUpdate"))
                    || (meta != null && meta.optJSONObject("codebuddy.ai/interruptionRequest") != null);
        }

        // Return only the denial payload. ACP requests use a reply, interruptions use a separate RPC.
        JSONObject refusal(JSONObject message) throws org.json.JSONException {
            if (finished || !analyzing() || !forSession(message, session)) return null;
            String method = message.optString("method");
            if ("session/request_permission".equals(method) || "_codebuddy.ai/question".equals(method)) {
                if (message.isNull("id") || !refusedRequests.add("request:" + message.opt("id"))) return null;
                JSONObject denied = new JSONObject().put("outcome", "cancelled");
                return "session/request_permission".equals(method) ? new JSONObject().put("outcome", denied) : denied;
            }
            JSONObject params = message.optJSONObject("params");
            JSONObject u = params == null ? null : params.optJSONObject("update");
            if (u == null) return null;
            JSONObject meta = u.optJSONObject("_meta");
            JSONObject ir = "interruption_request".equals(u.optString("sessionUpdate")) ? u
                    : meta == null ? null : meta.optJSONObject("codebuddy.ai/interruptionRequest");
            if (ir == null) return null;
            String iid = ir.optString("interruptionId", "");
            String call = ir.optString("toolCallId", iid);
            if (call.isEmpty() || !refusedRequests.add("interrupt:" + call + ":" + iid)) return null;
            return new JSONObject().put("sessionId", session).put("toolCallId", call)
                    .put("interruptionId", iid).put("decision", "deny");
        }

        String withReport(String raw) {
            if (pauseReport == null) return raw;
            try { return new JSONObject(raw).put("wbPlanStop", pauseReport).toString(); }
            catch (org.json.JSONException invalid) { return raw; }
        }
        String memoryOwner;
        MemoryToolTurn memoryTools;
        String memoryReminder;
        final java.util.Map<String,Integer> experiences = new java.util.HashMap<>();

        JSONObject claimExperience(String id, boolean success) throws org.json.JSONException {
            if (finished || memoryOwner == null || memoryOwner.isEmpty()) return null;
            Integer revision = experiences.remove(id);
            if (revision == null) return null;
            return new JSONObject().put("owner", memoryOwner).put("id", id)
                    .put("revision", revision).put("ok", success);
        }

        Turn(String token, String session, int requestId) {
            this.token = token;
            this.session = session;
            this.requestId = requestId;
        }

        boolean accept(JSONObject event) {
            if (finished || !forSession(event, session)) return false;
            if (event.has("result") || event.has("error")) {
                boolean streamError = event.isNull("id") && !event.isNull("error");
                if (!streamError && event.optInt("id", -1) != requestId) return false;
                finished = true;
            }
            return true;
        }

        String interrupt(String message) {
            if (finished) return null;
            finished = true;
            return "{\"error\":{\"message\":" + JSONObject.quote(message) + "}}";
        }

        boolean matchesStop(String id, boolean notification) {
            return (notification ? progress.actionId : token).equals(id);
        }

        String stopEvent(boolean confirmed) {
            String report = pauseReport == null ? "" : "\"wbPlanStop\":" + pauseReport + ",";
            if (!confirmed) return "{" + report + "\"error\":{\"message\":\"无法确认引擎已停止，请检查执行结果\"}}";
            return "{" + report + "\"jsonrpc\":\"2.0\",\"id\":" + requestId + ",\"result\":{\"stopReason\":\"cancelled\"}}";
        }
    }

    private static boolean forSession(JSONObject event, String session) {
        JSONObject params = event.optJSONObject("params");
        String target = params == null ? "" : params.optString("sessionId", "");
        return target.isEmpty() || target.equals(session);
    }

    /**
     * 增量文本回调（给 OpenAI 兼容网关的 SSE 流式输出用）。
     * 引擎本身就是一个字一个字吐 agent_message_chunk 的，
     * 这里把增量原样透出去，客户端就能像正常流式接口那样逐字显示。
     */
    public interface ChunkSink {
        void onChunk(String text);
    }

    private static WbAcpClient instance;
    private static WbAcpClient externalInstance;
    private final Object externalConnectLock = new Object();

    public static synchronized WbAcpClient get() {
        if (instance == null) instance = new WbAcpClient(false);
        return instance;
    }

    /** /v1 兼容接口专用客户端：经本机网关的 external 通道连到独立中性提示词引擎。 */
    public static synchronized WbAcpClient external() {
        if (externalInstance == null) externalInstance = new WbAcpClient(true);
        return externalInstance;
    }

    private final boolean externalLane;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ReplayBuffer buffer = new ReplayBuffer();
    private final StoppedReplies stoppedReplies = new StoppedReplies();

    // 引擎回放的部分回答可能没有停止原因。只在进程内记录稳定 ID，不缓存消息正文。
    static final class StoppedReplies {
        private final ArrayDeque<Map.Entry<String, String>> replies = new ArrayDeque<>();

        void record(String session, String key) {
            if (key.isEmpty()) return;
            if (replies.size() == 128) replies.removeFirst();
            replies.addLast(new java.util.AbstractMap.SimpleImmutableEntry<>(session, key));
        }

        List<String> forSession(String session) {
            List<String> result = new ArrayList<>();
            for (Map.Entry<String, String> reply : replies) {
                if (reply.getKey().equals(session)) result.add(reply.getValue());
            }
            return result;
        }
    }

    synchronized List<String> stoppedReplyKeys(String session) {
        return stoppedReplies.forSession(session);
    }

    private int seq = 0;

    private volatile String baseUrl = "";
    private volatile String connectionId;
    private String sessionId;
    private boolean ready;
    private boolean sessionPrompted;
    private long memoryAnnouncedGen = -1;
    private Turn active;
    private Turn stopping;
    /** session/new 返回的 models 原文（{availableModels, currentModelId}），供 UI 拉一次就够 */
    private String modelsJson;
    /**
     * session/new 返回的 configOptions 原文。
     * 里面是引擎给的全部可配置项：
     *   mode（权限模式，8 种）、model、thought_level（思考深度）、sandbox、multitask。
     * 设置走 session/set_config_option。
     */
    private String configOptionsJson;
    private volatile HttpURLConnection stream;
    private volatile Thread reader;
    /** 常驻的独立通知流（引擎的 standalone SSE） */
    private volatile Thread notifyReader;
    private volatile HttpURLConnection notifyConn;
    private Sink sink;

    private WbAcpClient(boolean externalLane) {
        this.externalLane = externalLane;
    }

    public synchronized void setSink(Sink s) {
        this.sink = s;
    }

    synchronized void clearSink(Sink old) {
        if (sink == old) sink = null; // 新 Activity 可能已经挂上自己的监听器
    }

    public synchronized boolean isReady() {
        return ready;
    }

    public synchronized String getSessionId() {
        return sessionId;
    }

    public synchronized int lastSeq() {
        return seq;
    }

    /** Activity 重建时需在同一把锁内取得会话、轮次和答题状态，避免跨轮拼接。 */
    synchronized void writeEnvironment(Map<String, Object> out) {
        out.put("acpSession", sessionId);
        out.put("acpReady", ready);
        out.put("acpSeq", seq);
        writeTurnState(out, active, stopping, sessionPrompted);
    }

    static void writeTurnState(Map<String, Object> out, Turn active, Turn stopping, boolean sessionPrompted) {
        boolean cancelling = active != null && active == stopping;
        boolean live = active != null && (!active.finished || cancelling);
        out.put("acpTurn", live ? active.token : null);
        out.put("acpStartedAt", live ? active.progress.started : 0L);
        MemoryToolTurn scope = live ? active.memoryTools : null;
        out.put("acpMemoryTurn", scope == null ? "" : scope.turnId);
        out.put("acpMemoryProject", scope == null ? "" : scope.project);
        out.put("acpStopping", cancelling);
        out.put("acpAnswered", live ? active.progress.answeredKeys() : new ArrayList<String>());
        out.put("acpLastToolId", live ? active.progress.lastToolId() : "");
        out.put("acpLastCompleted", sessionPrompted && !live);
    }

    /** 重连时补历史事件；返回补发了多少条 */
    public synchronized int replayFrom(int fromSeq, Sink s) {
        return buffer.replayFrom(fromSeq, s);
    }

    private synchronized void emit(String raw, String turn) {
        int number = ++seq;
        buffer.append(number, raw, turn, active);
        Sink target = sink;
        if (target != null) main.post(() -> target.onEvent(number, raw, turn));
    }

    // 调用点均持有客户端锁。只在状态变化时投递不可变快照，通知 I/O 留在主线程。
    private void publish(Turn turn) {
        TaskProgress.Snapshot state = new TaskProgress.Snapshot(turn.progress);
        if (state.stage == TaskProgress.Stage.STOPPED || state.stage == TaskProgress.Stage.AUTO_PAUSED) {
            stoppedReplies.record(turn.session, turn.progress.replyKey());
        }
        main.post(() -> KeepAlive.onProgress(state));
    }

    static void rememberQuestionCall(Turn turn, JSONObject message) {
        if (message == null || turn.finished || !forSession(message, turn.session)) return;
        if ("session/update".equals(message.optString("method"))) {
            JSONObject params = message.optJSONObject("params");
            JSONObject u = params == null ? null : params.optJSONObject("update");
            if (u == null || !"session_info_update".equals(u.optString("sessionUpdate"))) return;
            JSONObject meta = u.optJSONObject("_meta");
            if (meta == null || meta.has("codebuddy.ai/historyReplay")) return;
            JSONObject ir = meta.optJSONObject("codebuddy.ai/interruptionRequest");
            if (ir == null || !"AskUserQuestion".equals(ir.optString("toolName"))
                    || ir.isNull("toolCallId") || ir.optBoolean("isSubAgent", false)) return;
            JSONObject input = ir.optJSONObject("toolInput");
            if (input != null) PlanGate.observeCard(turn.session, ir.optString("toolCallId"),
                    input.optJSONArray("questions"));
            return;
        }
        if (!"_codebuddy.ai/question".equals(message.optString("method"))) return;
        Object id = message.opt("id");
        if (id == null || id == JSONObject.NULL) return;
        JSONObject p = message.optJSONObject("params");
        if (p == null) return;
        String callId = p.optString("toolCallId", "");
        if (callId.isEmpty()) {
            JSONObject meta = p.optJSONObject("_meta");
            if (meta != null) {
                callId = meta.optString("toolCallId", "");
                if (callId.isEmpty()) callId = meta.optString("codebuddy.ai/toolCallId", "");
            }
        }
        if (!callId.isEmpty()) {
            turn.questionCallIds.put(String.valueOf(id), callId);
            JSONObject schema = p.optJSONObject("schema");
            PlanGate.observeCard(turn.session, callId, (schema == null ? p : schema).optJSONArray("questions"));
        }
    }

    private void emitAccepted(Turn turn, JSONObject message, String raw) {
        if (turn.analyzing() && !turn.finished && turn.needsApproval(message)) {
            refuseDuringReport(turn, message);
            return;
        }
        rememberQuestionCall(turn, message);
        if (turn.memoryTools != null && MemoryMcp.SYSTEM.equals(turn.memoryReminder)
                && message.has("result") && message.isNull("error") && stopping != turn) {
            memoryAnnouncedGen = turn.memoryTools.gen;
        }
        if (turn.finished && turn.analyzing() && message.isNull("error")) {
            if (turn.progress.move(TaskProgress.Stage.AUTO_PAUSED)) publish(turn);
        } else if (turn.progress.accept(message, seq + 1)) publish(turn);
        emit(turn.finished ? turn.withReport(raw) : raw, turn.token);
        JSONObject pp = message.optJSONObject("params");
        JSONObject u = pp == null ? null : pp.optJSONObject("update");
        if (u != null) {
            String kind = u.optString("sessionUpdate");
            if ("usage_update".equals(kind)) {
                JSONObject meta = u.optJSONObject("_meta");
                if (meta != null) {
                    PlanGate.usage(turn.session, meta.opt("codebuddy.ai/requestCredits"));
                    checkBudget(turn.session);
                }
            } else if ("agent_message_chunk".equals(kind)) PlanGate.progress(turn.session);
        }
    }

    private void planEvent(Turn turn, String kind) {
        emit("{\"method\":\"wb/planStatus\",\"params\":{\"reason\":" + JSONObject.quote(kind) + "}}", turn.token);
    }

    // Reject only the attempted tool. Keep the same prompt alive for its text response.
    private void refuseDuringReport(Turn turn, JSONObject message) {
        final JSONObject denial;
        try { denial = turn.refusal(message); }
        catch (org.json.JSONException invalid) { return; }
        if (denial == null) return;
        final String cid = connectionId;
        final Object id = message.opt("id");
        new Thread(() -> {
            synchronized (this) {
                if (active != turn || turn.finished || stopping == turn || !turn.analyzing()) return;
            }
            try {
                if (denial.has("decision")) rpc("_codebuddy.ai/resolveInterruption", denial, cid);
                else reply(cid, id, denial);
            } catch (Exception e) { Log.w(TAG, "Tool refusal not confirmed during progress report"); }
        }, "wb-report-refuse").start();
    }

    // Do not start another prompt or cancel this one on repeated failures.
    synchronized void checkBudget(String sid) {
        Turn turn = active;
        if (externalLane || turn == null || turn.finished || turn.budgetStopping || !turn.session.equals(sid)) return;
        if (turn.analyzing()) {
            if (!PlanGate.canAnalyze(sid)) stopBudgetTurn(turn);
            return;
        }
        JSONObject report = PlanGate.pauseReport(sid);
        if (report == null) return;
        turn.pauseReport = report;
        PlanGate.pause(sid);
        boolean analyze = PlanGate.canAnalyze(sid);
        emit("{\"method\":\"wb/planStatus\",\"params\":" + report +
                ",\"wbAnalyzing\":" + analyze + "}", turn.token);
        if (!analyze) stopBudgetTurn(turn);
    }

    private void stopBudgetTurn(Turn turn) {
        if (turn.budgetStopping || turn.finished || active != turn) return;
        turn.budgetStopping = true;
        new Thread(() -> {
            try { cancel(turn.token); }
            catch (Exception e) { Log.w(TAG, "Budget stop not confirmed"); }
        }, "wb-budget-stop").start();
    }

    private void watchIdle(Turn turn) {
        main.postDelayed(() -> {
            synchronized (this) {
                if (active != turn || turn.finished || turn.pauseReport != null) return;
                if (!turn.progress.stage().waiting() && PlanGate.idle(turn.session, System.currentTimeMillis()))
                    planEvent(turn, "idle");
                watchIdle(turn);
            }
        }, 5000L);
    }

    static void checkPlanReply(Turn turn, String id, JSONObject payload) {
        if (payload == null) return;
        Object answers = payload.opt("answers");
        boolean card = payload.optBoolean("_wbPlan", false);
        payload.remove("_wbPlan");
        boolean pending = PlanGate.pending(turn.session, id);
        if (card && !PlanGate.isProtectionReady()) throw new IllegalStateException("WB_PLAN_NOT_READY");
        if (pending != card || (card && !PlanGate.isDecision(answers)))
            throw new IllegalStateException("WB_PLAN_STALE");
    }

    static boolean idleUsage(JSONObject params, String session, boolean idle) {
        if (!idle || session == null || session.isEmpty() || params == null ||
                !session.equals(params.optString("sessionId"))) return false;
        JSONObject update = params.optJSONObject("update");
        return update != null && "usage_update".equals(update.optString("sessionUpdate"));
    }

    public synchronized String getBaseUrl() {
        return baseUrl;
    }

    public synchronized void setBaseUrl(String url) {
        this.baseUrl = url;
    }

    // ---------------------------------------------------------------- 连接

    public void connect(String localBase) throws Exception {
        // 重新握手时保留原会话号，只有 resume 或 new 成功后才恢复发送。
        synchronized (this) {
            ready = false;
        }
        stopNotifyStream();
        abort();
        setBaseUrl(localBase);
        String text = postJson(localBase + "/api/v1/acp/connect", new JSONObject(), null, false);
        JSONObject j = new JSONObject(text);
        String id = j.optString("connectionId", "");
        if (id.isEmpty()) throw new IllegalStateException("ACP 连接缺少 connectionId");
        JSONObject params = new JSONObject();
        params.put("protocolVersion", 1);
        params.put("clientInfo", new JSONObject().put("name", "WBMobile").put("version", "2.0"));
        JSONObject cap = new JSONObject();
        cap.put("elicitation", new JSONObject().put("form", true));
        cap.put("_meta", new JSONObject().put("codebuddy.ai", new JSONObject().put("question", true)));
        params.put("clientCapabilities", cap);
        rpc("initialize", params, id);
        connectionId = id;
        // ★ 引擎的主动推送（available_commands_update / config_option_update 等）
        //   只写给"订阅中的流"。prompt 的 POST 流只在发消息期间存在，
        //   空闲时推送无处可去 —— 所以必须另开一条常驻的 standalone SSE。
        if (!externalLane) startNotifyStream();
    }

    void ensureExternalConnection(String localBase) throws Exception {
        if (!externalLane) throw new IllegalStateException("需要外部接口客户端");
        synchronized (externalConnectLock) {
            if (connectionId == null || !localBase.equals(baseUrl)) connect(localBase);
        }
    }

    /**
     * 常驻的独立通知流。
     *
     * 引擎的 GET /api/v1/acp 会建立一条 text/event-stream（standalone SSE）：
     * 首行是 ":ok"，之后每条通知都是一行 "data: {...}"，空闲时发心跳 ": heartbeat"。
     * 引擎在有 prompt 在跑时优先把通知写到 prompt 的 POST 流上，
     * 所以两条流不会重复收到同一条通知。
     */
    private void startNotifyStream() {
        stopNotifyStream();
        final String cid;
        synchronized (this) {
            cid = connectionId;
        }
        if (cid == null || cid.isEmpty()) return;
        Thread t = new Thread(() -> {
            while (Thread.currentThread() == notifyReader && !Thread.currentThread().isInterrupted()) {
                HttpURLConnection c = null;
                try {
                    c = open("/api/v1/acp", "GET", "text/event-stream", false);
                    synchronized (WbAcpClient.this) {
                        if (Thread.currentThread() != notifyReader) return;
                        notifyConn = c;
                    }
                    int code = c.getResponseCode();
                    if (code != 200) {
                        try {
                            Thread.sleep(1500L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        continue;
                    }
                    BufferedReader br = new BufferedReader(
                            new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (!line.startsWith("data:")) continue; // 心跳是 ": heartbeat"，自动跳过
                        String raw = line.substring(5).trim();
                        if (raw.isEmpty()) continue;
                        JSONObject message = parse(raw);
                        if (message == null) continue;
                        synchronized (WbAcpClient.this) {
                            if (Thread.currentThread() != notifyReader) return;
                            if (sessionId != null && !forSession(message, sessionId)) continue;
                            // 常驻流没有轮次信息。用量限空闲时同步当前会话的上下文，不重复结算。
                            if (message.has("result") || message.has("error")) {
                                if (!message.isNull("id") && active != null && active.accept(message)) {
                                    emitAccepted(active, message, raw);
                                }
                            } else {
                                JSONObject params = message.optJSONObject("params");
                                JSONObject update = params == null ? null : params.optJSONObject("update");
                                String type = update == null ? "" : update.optString("sessionUpdate");
                                if ("_codebuddy.ai/question".equals(message.optString("method"))
                                        && !message.isNull("id") && params != null && active != null
                                        && active.session.equals(params.optString("sessionId"))
                                        && active.accept(message)) {
                                    emitAccepted(active, message, raw);
                                } else if ("available_commands_update".equals(type)
                                        || "config_option_update".equals(type)
                                        || idleUsage(params, sessionId, active == null && stopping == null)) emit(raw, null);
                            }
                        }
                    }
                } catch (Throwable th) {
                    if (!Thread.currentThread().isInterrupted()) {
                        Log.i(TAG, "通知流断开，重连：" + th);
                    }
                } finally {
                    if (c != null) {
                        try {
                            c.disconnect();
                        } catch (Throwable ignored) {
                        }
                    }
                    synchronized (WbAcpClient.this) {
                        if (notifyConn == c) notifyConn = null;
                    }
                }
                try {
                    Thread.sleep(1500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }, "wb-acp-notify");
        t.setDaemon(true);
        notifyReader = t;
        t.start();
    }

    private void stopNotifyStream() {
        Thread r = notifyReader;
        notifyReader = null;
        if (r != null) {
            try {
                r.interrupt();
            } catch (Throwable ignored) {
            }
        }
        HttpURLConnection c = notifyConn;
        notifyConn = null;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    private static JSONArray chatServers() throws Exception {
        JSONArray servers = Connector.mcpServersJson();
        if (LocalServer.memoryActive()) {
            MemoryMcp.register(servers, LocalServer.currentPort(), LocalServer.keys().memoryMcp);
        }
        return servers;
    }

    public String newSession(String cwd) throws Exception {
        JSONObject p = new JSONObject();
        p.put("cwd", cwd);
        p.put("mcpServers", chatServers());
        JSONObject r = rpc("session/new", p);
        String sid = r.optString("sessionId", "");
        if (sid.isEmpty()) throw new IllegalStateException("无法创建会话");
        activateSession(sid, r);
        return sid;
    }

    private synchronized void activateSession(String sid, JSONObject response) {
        if (!sid.equals(sessionId)) {
            abort();
            buffer.clear();
            sessionPrompted = false;
            memoryAnnouncedGen = -1;
        }
        sessionId = sid;
        ready = true;
        PlanGate.registerMain(sid);
        JSONObject models = response.optJSONObject("models");
        if (models != null) {
            modelsJson = models.toString();
        } else if (modelsJson == null) {
            modelsJson = "{\"availableModels\":[],\"currentModelId\":\"\"}";
        }
        JSONArray options = response.optJSONArray("configOptions");
        if (options != null) configOptionsJson = options.toString();
    }

    /**
     * 新建一个**独立**会话，不动当前会话状态。
     *
     * 给 OpenAI 兼容网关用：网关每次请求都开一个自己的会话，
     * 不能把 App 正在聊天的会话顶掉（那会把界面上的对话弄乱）。
     */
    public String newSessionIsolated(String cwd) throws Exception {
        JSONObject p = new JSONObject();
        p.put("cwd", cwd);
        p.put("mcpServers", Connector.mcpServersJson());
        JSONObject r = rpc("session/new", p);
        String sid = r.optString("sessionId", "");
        if (sid.isEmpty()) throw new IllegalStateException("无法创建会话");
        if (externalLane) PlanGate.registerExternal(sid);
        return sid;
    }

    /** 给指定会话切模型（不动全局当前模型） */
    public void setModelFor(String sessionId, String modelId) throws Exception {
        if (modelId == null || modelId.isEmpty()) return;
        JSONObject p = new JSONObject();
        p.put("sessionId", sessionId);
        p.put("modelId", modelId);
        rpc("session/set_model", p);
    }

    /**
     * 给**指定会话**设置配置项（不动 App 主会话）。
     *
     * 网关的独立会话要用它把权限模式设成自动放行：
     * 网关跑在后台，没有界面来点「允许」，一旦卡在权限提问上就等于超时。
     */
    public void setConfigOptionFor(String sessionId, String configId, Object value) throws Exception {
        if (sessionId == null || sessionId.isEmpty()) return;
        if (configId == null || configId.isEmpty()) return;
        JSONObject p = new JSONObject();
        p.put("sessionId", sessionId);
        p.put("configId", configId);
        p.put("value", value);
        rpc("session/set_config_option", p);
    }

    /** 当前会话可用的模型清单（JSON 字符串，可能为 null 表示还没建会话） */
    public synchronized String modelsJson() {
        return modelsJson;
    }

    public synchronized String currentModelId() {
        String m = modelsJson;
        if (m == null) return "";
        try {
            return new JSONObject(m).optString("currentModelId", "");
        } catch (Throwable th) {
            return "";
        }
    }

    /** 可配置项原文（JSON 数组），没建会话时返回空数组 */
    public synchronized String configOptionsJson() {
        String c = configOptionsJson;
        return c == null ? "[]" : c;
    }

    /**
     * 设置一个配置项。
     *
     * ACP 方法名：session/set_config_option
     * 参数：{sessionId, configId, value}
     * configId 取值：mode / model / thought_level / sandbox / multitask
     *
     * mode 就是「agent 操作权限」：
     *   default(每次询问) / acceptEdits(自动接受改文件) / plan(只读规划) / auto(智能判断)
     *   / dontAsk(不再询问) / bypassPermissions(全部放行) / fullAccess(完全控制) / delegate
     */
    public void setConfigOption(String configId, Object value) throws Exception {
        final String sid;
        synchronized (this) {
            sid = sessionId;
        }
        if (sid == null || sid.isEmpty()) throw new IllegalStateException("还没有会话，先建会话再改设置");
        JSONObject p = new JSONObject();
        p.put("sessionId", sid);
        p.put("configId", configId);
        p.put("value", value);
        rpc("session/set_config_option", p);
        // 本地缓存里的 currentValue 跟着改，否则下次打开面板还显示旧值
        synchronized (this) {
            String c = configOptionsJson;
            if (c == null) return;
            try {
                JSONArray arr = new JSONArray(c);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    if (configId.equals(o.optString("id", ""))) {
                        o.put("currentValue", value);
                        configOptionsJson = arr.toString();
                        return;
                    }
                }
            } catch (Throwable th) {
                configOptionsJson = null; // 缓存坏了就丢掉，下次建会话重新灌
            }
        }
    }

    /**
     * 切模型。ACP 的方法名就叫 session/set_model（不是 setModel），
     * 参数 {sessionId, modelId}，返回 {modelId}。
     */
    public void setModel(String modelId) throws Exception {
        final String sid;
        synchronized (this) {
            sid = sessionId;
        }
        if (sid == null || sid.isEmpty()) throw new IllegalStateException("还没有会话，先建会话再切模型");
        JSONObject p = new JSONObject();
        p.put("sessionId", sid);
        p.put("modelId", modelId);
        rpc("session/set_model", p);
        // 缓存里的 currentModelId 跟着改，否则下次打开选择器还显示旧模型
        synchronized (this) {
            String m = modelsJson;
            if (m == null) return;
            try {
                JSONObject j = new JSONObject(m);
                j.put("currentModelId", modelId);
                modelsJson = j.toString();
            } catch (Throwable th) {
                // 缓存坏了就丢掉，下次建会话会重新灌
                modelsJson = null;
            }
        }
    }

    // ---------------------------------------------------------------- 发一轮

    /** 后台线程发一轮，SSE 的每条 data 都通过 sink 推给 UI */
    /**
     * 把用户输入包成引擎认识的格式。
     *
     * ★ 命令（以 "/" 开头）必须**原样发**，不能包 &lt;user_query&gt;。
     *   引擎识别 slash 命令用的是严格正则
     *   /^([\s\S]*?)&lt;user_query&gt;([\s\S]*?)&lt;\/user_query&gt;$/，
     *   包上标签后命令名对不上，命令会被当成普通聊天内容丢给模型
     *   （表现就是"点了命令，模型回一句『我没有这个命令』"）。
     *   实测（直接打引擎 ACP）：
     *     裸 "/skills"            → usage_update + end_turn，本地执行，无模型输出
     *     "&lt;user_query&gt;/skills&lt;/user_query&gt;" → agent_thought_chunk，走模型对话
     *   普通聊天文本照旧包标签，引擎靠它取"用户真正说了什么"（会话命名/摘要）。
     */
    private static String wrapUserQuery(String text) {
        String t = text == null ? "" : text.trim();
        if (PlanGate.isControlCommand(t)) {
            return t;
        }
        return "<user_query>" + t + "</user_query>";
    }

    /** extraParts 是 Dart 侧拼好的 ACP part 数组 JSON（图片 / resource_link）。 */
    public synchronized void prompt(String text, String extraPartsJson, String token) {
        prompt(text, extraPartsJson, null, token, null, null, null, null);
    }

    /**
     * memoryBlock 非空时作为单独的 text part 跟着这一轮走（&lt;system-reminder data-role="memory"&gt;…），
     * 和引擎原生记忆注入同一形态。它随 user 消息进入会话历史 —— 属于“随会话保留”，不是每轮移除。
     */
    public synchronized void prompt(String text, String extraPartsJson, String memoryBlock, String token,
                                    String expectedSession, String owner, java.util.Map<String,Integer> experiences,
                                    Map<String, Object> memoryScope) {
        if (expectedSession != null && !expectedSession.equals(sessionId)) {
            throw new IllegalStateException("当前会话已改变，请重新发送");
        }
        if (!ready || sessionId == null) throw new IllegalStateException("会话尚未就绪，请重新连接");
        if (token == null || token.isEmpty()) throw new IllegalStateException("缺少消息编号");
        if (stopping != null || (active != null && !active.finished)) throw new IllegalStateException("上一条消息还在处理中");
        Turn turn = new Turn(token, sessionId, nextId());
        if (LocalServer.memoryActive() && !PromptParts.isCommand(text)) {
            turn.memoryTools = MemoryToolTurn.open(sessionId, text, memoryScope);
            turn.memoryReminder = MemoryMcp.reminder(turn.memoryTools, LocalServer.hasMemoryPrompt(), memoryAnnouncedGen);
        }
        if (memoryBlock != null && !memoryBlock.isEmpty()
                && (turn.memoryTools == null || !turn.memoryTools.owner.equals(owner))) {
            throw new IllegalStateException("记忆授权已变化，请核对后重新发送");
        }
        if (memoryBlock != null && !memoryBlock.isEmpty() && !PromptParts.isCommand(text) && experiences != null) {
            turn.memoryOwner = owner;
            turn.experiences.putAll(experiences);
        }
        // 每个新的用户任务先进入「待确认计划」状态；由 PreToolUse 钩子强制先计划后执行。
        PlanGate.beginTask(sessionId, text);
        active = turn;
        watchIdle(turn);
        publish(turn);
        reader = new Thread(() -> runPrompt(turn, text, extraPartsJson, memoryBlock), "wb-acp-prompt");
        reader.start();
    }

    synchronized MemoryToolTurn memoryTurn(JSONObject meta) {
        return active != null && active != stopping && !active.finished && ready && active.session.equals(sessionId)
                && active.memoryTools != null && active.memoryTools.matches(meta) ? active.memoryTools : null;
    }

    synchronized JSONObject claimExperience(String id, boolean success) throws org.json.JSONException {
        return active == null ? null : active.claimExperience(id, success);
    }

    private void runPrompt(Turn turn, String text, String extraPartsJson, String memoryBlock) {
        boolean unsent = true;
        HttpURLConnection c = null;
        String failure = "回复连接已中断，请重新连接后重试";
        try {
            JSONArray parts = PromptParts.build(text, extraPartsJson, memoryBlock, turn.memoryReminder);
            JSONObject params = new JSONObject().put("sessionId", turn.session).put("prompt", parts);
            if (turn.memoryTools != null) params.put("_meta", turn.memoryTools.tracking());
            JSONObject body = new JSONObject().put("jsonrpc", "2.0").put("id", turn.requestId)
                    .put("method", "session/prompt").put("params", params);
            c = open("/api/v1/acp", "POST", "application/json, text/event-stream", true);
            // 只限制连续无数据的时间，收到心跳或正文就重新计时。
            c.setReadTimeout(180000);
            synchronized (this) {
                if (active != turn || turn.finished) return;
                stream = c;
            }
            try (OutputStream os = c.getOutputStream()) {
                synchronized (this) {
                    if (active != turn || turn.finished) return;
                    sessionPrompted = true;
                }
                unsent = false;
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            if (code != 200) {
                unsent = code >= 400 && code < 500;
                failure = code == 413 ? "消息或图片过大，请压缩后重试" : "请求失败（HTTP " + code + "），请重新连接后重试";
                return;
            }
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String raw = line.startsWith("data:") ? line.substring(5).trim() : line.trim();
                    if (!raw.startsWith("{")) continue;
                    JSONObject message = parse(raw);
                    if (message == null) continue;
                    synchronized (this) {
                        if (active != turn || turn.finished) return;
                        if (!turn.accept(message)) continue;
                        emitAccepted(turn, message, raw);
                        if (turn.finished) return;
                    }
                }
            }
        } catch (java.net.SocketTimeoutException timeout) {
            failure = "长时间未收到回复，请重新连接后重试";
        } catch (Exception failureCause) {
            if (!Thread.currentThread().isInterrupted()) {
                Log.w(TAG, "回复流中断：" + failureCause.getClass().getSimpleName());
            }
        } finally {
            synchronized (this) {
                if (active == turn && stopping != turn) {
                    String interrupted = turn.interrupt(failure);
                    if (interrupted != null) {
                        if (turn.progress.move(TaskProgress.Stage.FAILED)) publish(turn);
                        if (unsent) interrupted = "{\"wbUnsent\":true," + interrupted.substring(1);
                        emit(turn.withReport(interrupted), turn.token);
                    }
                    active = null;
                    reader = null;
                    stream = null;
                }
            }
            if (c != null) c.disconnect();
        }
    }

    /** session/cancel 只有会话号。必须等网关收到取消请求后，才能在同一会话发下一轮。 */
    public void cancel(String token) throws Exception {
        cancel(token, false);
    }

    void cancelFromNotification(String actionId) {
        try {
            cancel(actionId, true);
        } catch (Exception e) {
            // 失败也通过原事件流送达界面，通知里不显示上游错误详情。
            Log.w(TAG, "通知停止未确认：" + e.getClass().getSimpleName());
        }
    }

    private void cancel(String key, boolean notification) throws Exception {
        final Turn turn;
        final boolean alreadyStopping;
        synchronized (this) {
            alreadyStopping = stopping != null;
            turn = alreadyStopping ? stopping : active;
            if (turn == null || !turn.matchesStop(key, notification)) return;
            if (!alreadyStopping) {
                if (turn.finished) return;
                PlanGate.pause(turn.session);
                stopping = turn;
                turn.finished = true;
                turn.progress.move(TaskProgress.Stage.STOPPING);
                publish(turn);
            }
        }
        if (alreadyStopping) {
            // 通知栏和应用内同时按下停止，只有首个请求访问网关。
            if (!notification) turn.cancellation.get();
            return;
        }
        HttpURLConnection c = null;
        boolean confirmed = false;
        try {
            JSONObject body = new JSONObject().put("jsonrpc", "2.0").put("method", "session/cancel")
                    .put("params", new JSONObject().put("sessionId", turn.session));
            c = open("/api/v1/acp", "POST", "application/json, text/event-stream", true);
            c.setConnectTimeout(4000);
            c.setReadTimeout(5000);
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int status = c.getResponseCode();
            if (status < 200 || status >= 300) throw new IllegalStateException("停止未确认（HTTP " + status + "）");
            confirmed = true;
        } finally {
            synchronized (this) {
                stopping = null;
                if (confirmed) turn.cancellation.complete(null);
                else turn.cancellation.completeExceptionally(new IllegalStateException("停止未确认"));
                if (active == turn) {
                    turn.progress.move(!confirmed ? TaskProgress.Stage.FAILED :
                            turn.budgetStopping ? TaskProgress.Stage.AUTO_PAUSED : TaskProgress.Stage.STOPPED);
                    publish(turn);
                    // 原界面已清空本地 turn，会忽略终态；停止期间重建的界面仍需收到。
                    emit(turn.stopEvent(confirmed), turn.token);
                    abort();
                }
            }
            if (c != null) c.disconnect();
        }
    }

    private synchronized void abort() {
        if (active != null && !active.progress.stage().terminal()) main.post(() -> KeepAlive.onProgress(null));
        if (active != null && !active.finished) PlanGate.pause(active.session);
        active = null;
        Thread r = reader;
        reader = null;
        if (r != null) r.interrupt();
        HttpURLConnection c = stream;
        stream = null;
        if (c != null) c.disconnect();
    }

    /** 在桥接工作线程等待上游 HTTP 确认，失败交给界面处理。 */
    public void replyToTurn(String token, Object id, JSONObject result) throws Exception {
        final String cid;
        final Turn turn;
        final boolean card = result != null && result.optBoolean("_wbPlan", false);
        synchronized (this) {
            if (active == null || active.finished || !active.token.equals(token)) {
                throw new IllegalStateException("这条授权请求已结束");
            }
            cid = connectionId;
            turn = active;
            checkPlanReply(turn, turn.questionCallIds.get(String.valueOf(id)), result);
        }
        reply(cid, id, result);
        synchronized (this) {
            if (active != turn || turn.finished || stopping == turn) return;
            if (result != null && result.has("outcome")) {
                String callId = turn.questionCallIds.remove(String.valueOf(id));
                if (callId != null && !callId.isEmpty()) {
                    PlanGate.acceptReply(turn.session, new JSONObject()
                            .put("sessionId", turn.session)
                            .put("toolCallId", callId)
                            .put("decision", "submitted".equals(result.optString("outcome")) ? "allow" : "deny")
                            .put("answers", result.opt("answers")), card);
                    if (card) checkBudget(turn.session);
                }
            }
            if (turn.progress.resolved(id, null)) publish(turn);
        }
    }

    private void reply(String cid, Object id, JSONObject result) throws Exception {
        if (id == null || id == JSONObject.NULL) throw new IllegalArgumentException("缺少授权请求编号");
        JSONObject body = new JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result);
        postJson(baseUrl + "/api/v1/acp", body, cid, false);
    }

    // ---------------------------------------------------------------- 工具

    private int _id = 0;

    private synchronized int nextId() {
        return ++_id;
    }

    /** 给提问 / interruption 答题用的通用调用 */
    public JSONObject call(String method, JSONObject params) throws Exception {
        if ("_codebuddy.ai/resolveInterruption".equals(method)) {
            final Turn turn;
            final String cid;
            final boolean card = params.optBoolean("_wbPlan", false);
            synchronized (this) {
                turn = active;
                String sid = params.optString("sessionId", "");
                if (turn == null || turn.finished || (!sid.isEmpty() && !turn.session.equals(sid))) {
                    throw new IllegalStateException("这条请求已结束");
                }
                if (params.has("answers") || params.has("_wbPlan"))
                    checkPlanReply(turn, params.optString("toolCallId", ""), params);
                cid = connectionId;
            }
            JSONObject response = rpc(method, params, cid);
            if (response.has("resolved") && !response.optBoolean("resolved")
                    && !response.optBoolean("queued")) {
                throw new IllegalStateException("引擎尚未接收本次回复");
            }
            String resolvedSession = params.optString("sessionId", "");
            if (resolvedSession.isEmpty()) resolvedSession = turn.session;
            synchronized (this) {
                if (active != turn || turn.finished || stopping == turn) return response;
                if (card) {
                    PlanGate.acceptReply(resolvedSession, params, true);
                    checkBudget(resolvedSession);
                }
                if (turn.progress.resolved(null, params)) publish(turn);
            }
            return response;
        }
        if (!"session/resume".equals(method)) return rpc(method, params);
        String sid = params.optString("sessionId", "");
        if (sid.isEmpty()) throw new IllegalArgumentException("缺少会话编号");
        params.put("mcpServers", chatServers());
        JSONObject response = rpc(method, params);
        if (!sid.equals(response.optString("sessionId", sid))) {
            throw new IllegalStateException("恢复的会话与所选会话不一致");
        }
        activateSession(sid, response);
        return response;
    }

    private JSONObject rpc(String method, JSONObject params) throws Exception {
        return rpc(method, params, connectionId);
    }

    private JSONObject rpc(String method, JSONObject params, String cid) throws Exception {
        final int id = nextId();
        JSONObject body = new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("method", method)
                .put("params", params);
        String text = postJson(baseUrl + "/api/v1/acp", body, cid, false);
        return pickResult(text, id);
    }

    /**
     * 从一个 POST 的响应体里挑出「属于本次请求」的那一条。
     *
     * 同一个 POST 的响应流里可能先推 session_info_update / workspace_info 之类的通知，
     * 最后才是 {"id":N,"result":{...}}。只取第一条 data: 会拿到通知，
     * 表现的典型症状就是 session/new 明明成功、客户端却说"无法创建会话"。
     */
    static JSONObject pickResult(String text, int wantId) {
        String t = text == null ? "" : text.trim().replace("\r\n", "\n");
        if (t.isEmpty()) throw new IllegalStateException("引擎返回空响应");

        // 纯 JSON 的情况
        if (t.startsWith("{")) {
            JSONObject j = parse(t);
            if (j != null) {
                int got = j.optInt("id", -1);
                if (got == wantId || (j.isNull("id") && !j.isNull("error"))) {
                    return unwrap(j);
                }
            }
        }

        // SSE：按空行切块，每块里的 data: 行拼起来
        for (String block : t.split("\n\n")) {
            StringBuilder data = new StringBuilder();
            for (String line : block.split("\n")) {
                String l = line.trim();
                if (l.startsWith("data:")) data.append(l.substring(5).trim());
            }
            if (data.length() == 0) continue;
            JSONObject j = parse(data.toString());
            if (j == null) continue;
            if (j.optInt("id", -1) == wantId) return unwrap(j);
        }
        throw new IllegalStateException("引擎响应里没有对应请求 " + wantId + " 的结果");
    }

    private static JSONObject parse(String s) {
        try {
            return new JSONObject(s);
        } catch (Throwable th) {
            return null;
        }
    }

    private static JSONObject unwrap(JSONObject j) {
        if (j.has("error") && !j.isNull("error")) {
            Object e = j.opt("error");
            String msg = e instanceof JSONObject
                    ? ((JSONObject) e).optString("message", e.toString())
                    : String.valueOf(e);
            throw new IllegalStateException(msg);
        }
        if (!j.has("result")) throw new IllegalStateException("引擎未返回请求结果");
        JSONObject r = j.optJSONObject("result");
        return r == null ? new JSONObject() : r;
    }

    private HttpURLConnection gateway(String address) throws Exception {
        URL url = new URL(address);
        if (!"http".equals(url.getProtocol()) || !"127.0.0.1".equals(url.getHost())
                || url.getPort() <= 0 || url.getPort() != LocalServer.currentPort()) {
            throw new IllegalStateException("本地网关地址无效");
        }
        HttpURLConnection c = (HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("x-wb-token", LocalServer.keys().app);
        if (externalLane) c.setRequestProperty("x-wb-lane", "external");
        return c;
    }

    private HttpURLConnection open(String path, String method, String accept, boolean doOutput) throws Exception {
        HttpURLConnection c = gateway(baseUrl + path);
        c.setRequestMethod(method);
        c.setConnectTimeout(8000);
        c.setReadTimeout(0);
        c.setDoOutput(doOutput);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", accept);
        String cid;
        synchronized (this) {
            cid = connectionId;
        }
        if (cid != null) c.setRequestProperty("acp-connection-id", cid);
        return c;
    }

    private String postJson(String url, JSONObject body, String connId, boolean stream) throws Exception {
        HttpURLConnection c = gateway(url);
        c.setRequestMethod("POST");
        c.setConnectTimeout(8000);
        // 一问一答的 rpc 要快速失败：15 秒太慢，
        // 网关一次请求要串行调好几个 rpc，一个慢就能把整体拖成分钟级。
        c.setReadTimeout(stream ? 0 : 12000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        // ★ 引擎对 /api/v1/acp 的要求：Accept 必须同时包含 application/json
        //   与 text/event-stream，只给其中一个会回 406 Not Acceptable。
        c.setRequestProperty("Accept", "application/json, text/event-stream");
        if (connId != null) c.setRequestProperty("acp-connection-id", connId);
        try {
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            return readReply(c);
        } finally {
            c.disconnect();
        }
    }

    private String readReply(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    // ★ 必须补回换行：SSE 里一个 POST 的响应可能有多条 data 事件，
                    //   压成一行后 "data:" 只会命中第一条，结果把通知当成结果返回。
                    sb.append(line).append('\n');
                }
            }
        }
        if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code + " " + sb);

        // 原样返回：ACP 的响应是 SSE（event:/data: 多段），由 rpc() 按请求 id 挑选。
        return sb.toString();
    }

    /** 后台兼容网关仅接受引擎明确提供的一次性选项，不持久化用户授权。 */
    static JSONObject gatewayPermission(JSONObject params) throws Exception {
        JSONArray options = params == null ? null : params.optJSONArray("options");
        JSONObject outcome = new JSONObject().put("outcome", "cancelled");
        for (int i = 0; options != null && i < options.length(); i++) {
            JSONObject option = options.optJSONObject(i);
            if (option == null || !(option.opt("optionId") instanceof String)) continue;
            String id = option.getString("optionId");
            String kind = option.optString("kind", id);
            if (id.isEmpty() || !kind.equals("allow_once") || id.equals("allow_always")) continue;
            outcome.put("outcome", "selected").put("optionId", id);
            break;
        }
        return new JSONObject().put("outcome", outcome);
    }

    /**
     * 同步发一轮，把 AI 的回复文本收集起来。
     *
     * 给「OpenAI 兼容网关」用：twoyi 之类的客户端发来一次 /v1/chat/completions，
     * 这里新建会话、跑一轮、把 agent_message_chunk 拼成完整回复返回。
     *
     * @param sessionId 会话 id
     * @param text     用户文本
     * @param timeoutMs 超时
     * @return AI 回复全文
     */
    public String promptCollect(String sessionId, String text, long timeoutMs) throws Exception {
        return promptCollectStream(sessionId, text, timeoutMs, null);
    }

    /**
     * 同步发一轮，把 AI 的回复文本收集起来；sink 不为空时逐段回调（流式网关用）。
     */
    public String promptCollectStream(String sessionId, String text, long timeoutMs,
                                      final ChunkSink sink) throws Exception {
        if (sessionId == null || sessionId.isEmpty()) {
            throw new IllegalStateException("还没有会话");
        }
        HttpURLConnection c = null;
        try {
            JSONArray parts = new JSONArray();
            parts.put(new JSONObject().put("type", "text").put("text", wrapUserQuery(text)));
            JSONObject params = new JSONObject().put("sessionId", sessionId).put("prompt", parts);
            JSONObject body = new JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", nextId())
                    .put("method", "session/prompt")
                    .put("params", params);

            c = open("/api/v1/acp", "POST", "application/json, text/event-stream", true);
            c.setReadTimeout((int) timeoutMs);
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            if (code != 200) {
                throw new IllegalStateException("引擎返回 HTTP " + code);
            }
            boolean complete = false;
            StringBuilder out = new StringBuilder();
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String raw = line.substring(5).trim();
                if (raw.isEmpty()) continue;
                JSONObject j;
                try {
                    j = new JSONObject(raw);
                } catch (Throwable th) {
                    GwLog.i("SSE 非 JSON: " + raw.length());
                    continue;
                }
                // 本轮的结束标记
                if (j.has("id") && (j.has("result") || j.has("error"))) {
                    if (j.has("error")) {
                        Object e = j.opt("error");
                        String msg = e instanceof JSONObject
                                ? ((JSONObject) e).optString("message", e.toString())
                                : String.valueOf(e);
                        throw new IllegalStateException(msg);
                    }
                    complete = true;
                    break;
                }
                // 这里只处理后台网关的独立会话。手机聊天的请求交给 Dart 弹窗确认。
                if ("session/request_permission".equals(j.optString("method", ""))) {
                    try {
                        JSONObject outcome = gatewayPermission(j.optJSONObject("params"));
                        reply(connectionId, j.opt("id"), outcome);
                        GwLog.i("gateway permission answered");
                    } catch (Throwable th) {
                        GwLog.i("gateway permission reply failed");
                    }
                    continue;
                }
                if (!"session/update".equals(j.optString("method", ""))) continue;
                JSONObject pr = j.optJSONObject("params");
                if (pr == null) continue;
                JSONObject up = pr.optJSONObject("update");
                if (up == null) continue;
                if (!"agent_message_chunk".equals(up.optString("sessionUpdate", ""))) continue;
                Object content = up.opt("content");
                String t = content instanceof JSONObject
                        ? ((JSONObject) content).optString("text", "")
                        : (content == null ? "" : content.toString());
                if (!t.isEmpty()) {
                    out.append(t);
                    if (sink != null) sink.onChunk(t);
                }
            }
            if (!complete) throw new java.io.IOException("Incomplete ACP response");
            return out.toString();
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 关闭（删除）一个会话。
     *
     * 引擎的 REST 接口：DELETE /api/v1/sessions/{id}?cwd={cwd}
     * ACP 本身没有 session/close，网关每次请求新建的会话靠这个回收。
     * 删不掉不报错（引擎侧本来也会回收过期会话）。
     */
    public void closeSession(String sessionId, String cwd) {
        if (externalLane) PlanGate.closeExternal(sessionId);
        try {
            String url = baseUrl + "/api/v1/sessions/"
                    + java.net.URLEncoder.encode(sessionId, "UTF-8")
                    + "?cwd=" + java.net.URLEncoder.encode(cwd == null ? "" : cwd, "UTF-8");
            HttpURLConnection c = gateway(url);
            c.setRequestMethod("DELETE");
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.getResponseCode();
            c.disconnect();
        } catch (Throwable th) {
            // 回收失败不影响主流程
        }
    }

    public synchronized void reset() {
        stopNotifyStream();
        abort();
        if (!externalLane) PlanGate.resetAll();
        connectionId = null;
        sessionId = null;
        sessionPrompted = false;
        memoryAnnouncedGen = -1;
        ready = false;
        modelsJson = null;
        configOptionsJson = null;
        buffer.clear();
        seq = 0;
    }
}
