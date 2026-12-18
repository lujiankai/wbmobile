package com.ljk.wbmobile;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 飞书连接器的 MCP 服务端（HTTP 传输）。
 *
 * <h3>为什么是 HTTP 而不是 stdio</h3>
 * 引擎的 ACP 握手明确声明 {@code mcpCapabilities:{http:true, sse:true}}，
 * 且它内部的 {@code convertAcpMcpServersToDynamic()} 对 stdio 分支要求
 * {@code env} 是数组 {@code [{name,value}]}；实测即使按数组传，子进程也不会被拉起
 * （session/new 成功但 ps 里没有 feishu-mcp 进程，模型列出的工具里也没有任何
 * {@code feishu_*}）。改用 http 传输后由引擎主动 POST 过来，绕开了：
 *   · libnode.so 当可执行文件跑要处理 libz.so.1 之类的 linker 坑
 *   · 子进程被杀、PATH/环境不全
 *   · Android 上 spawn 子进程的 SELinux 限制
 *
 * <h3>协议</h3>
 * 实现 MCP Streamable HTTP 的无状态子集：POST /mcp，单条 JSON-RPC
 * （initialize / notifications/initialized / tools/list / tools/call / ping）。
 * 不返回 Mcp-Session-Id，客户端每次带完整请求即可。
 *
 * <h3>工具描述为什么写得这么啰嗦</h3>
 * 主人反馈「AI 不知道能用也不会用」。工具 description 是模型唯一能看到的说明书，
 * 所以每个都写清 **什么时候该用**，而不只是它能干什么。
 */
final class McpHttp {

    private static final String PROTOCOL = "2025-03-26";
    private static final String BASE = "https://open.feishu.cn";

    /** tenant_access_token 缓存 */
    private static String cachedToken = "";
    private static long cachedAt = 0L;
    private static String cachedKey = "";

    private static Context appCtx;

    /** 诊断：被请求了多少次、最后一次是什么方法。用来确认引擎到底连没连过来。 */
    private static volatile int hits = 0;
    private static volatile String lastMethod = "";
    private static volatile long lastAt = 0L;

    static String diagJson() {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            o.put("hits", hits);
            o.put("lastMethod", lastMethod);
            o.put("lastAt", lastAt);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    /** 引擎一共来请求过几次（>0 说明它已经认得这个 MCP server 了） */
    static int hitCount() {
        return hits;
    }

    private McpHttp() {
    }

    static void init(Context context) {
        appCtx = context.getApplicationContext();
    }

    /** MCP 端点是否对当前请求开放（连接器启用且有凭证） */
    static boolean available() {
        return Connector.enabled() && Connector.ready();
    }

    // ============================================================ HTTP 入口

    /**
     * 处理一次 MCP 请求。
     *
     * @param method HTTP 方法
     * @param body   请求体
     * @param out    输出流
     */
    static void handle(String method, byte[] body, OutputStream out) throws Exception {
        hits++;
        lastAt = System.currentTimeMillis();
        if (!available()) {
            writeJson(out, 200, err(null, -32000, "飞书连接器未启用或未配置凭证"));
            return;
        }
        if (!"POST".equals(method)) {
            // 规范里 GET 用于服务端主动推送的 SSE 流，本实现不提供；
            // 返回 405 客户端会退化为纯 POST 模式。
            writeRaw(out, 405, "application/json; charset=utf-8",
                    "{\"error\":\"method not allowed\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        JSONObject req;
        try {
            req = new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (Throwable th) {
            writeJson(out, 200, err(null, -32700, "请求体不是合法 JSON"));
            return;
        }
        Object id = req.opt("id");
        String m = req.optString("method", "");
        lastMethod = m;

        // 通知类（没有 id）不需要响应体，规范要求 202
        if (id == null || m.startsWith("notifications/")) {
            writeRaw(out, 202, "text/plain; charset=utf-8", new byte[0]);
            return;
        }

        JSONObject params = req.optJSONObject("params");
        try {
            switch (m) {
                case "initialize": {
                    JSONObject r = new JSONObject();
                    // 回显客户端想要的版本，它不支持才退到我们自己声明的
                    String want = params == null ? "" : params.optString("protocolVersion", "");
                    r.put("protocolVersion", want.isEmpty() ? PROTOCOL : want);
                    JSONObject caps = new JSONObject();
                    JSONObject tools = new JSONObject();
                    tools.put("listChanged", false);
                    caps.put("tools", tools);
                    r.put("capabilities", caps);
                    JSONObject info = new JSONObject();
                    info.put("name", "feishu");
                    info.put("version", "1.0.0");
                    r.put("serverInfo", info);
                    r.put("instructions", INSTRUCTIONS);
                    writeJson(out, 200, ok(id, r));
                    return;
                }
                case "ping":
                    writeJson(out, 200, ok(id, new JSONObject()));
                    return;
                case "tools/list": {
                    JSONObject r = new JSONObject();
                    r.put("tools", toolsJson());
                    writeJson(out, 200, ok(id, r));
                    return;
                }
                case "tools/call": {
                    String name = params == null ? "" : params.optString("name", "");
                    JSONObject args = params == null ? new JSONObject() : params.optJSONObject("arguments");
                    if (args == null) args = new JSONObject();
                    String text;
                    boolean isError = false;
                    try {
                        text = call(name, args);
                    } catch (Throwable th) {
                        text = "调用失败：" + brief(String.valueOf(th));
                        isError = true;
                    }
                    JSONObject r = new JSONObject();
                    JSONArray content = new JSONArray();
                    JSONObject one = new JSONObject();
                    one.put("type", "text");
                    one.put("text", text);
                    content.put(one);
                    r.put("content", content);
                    r.put("isError", isError);
                    writeJson(out, 200, ok(id, r));
                    return;
                }
                case "resources/list": {
                    JSONObject r = new JSONObject();
                    r.put("resources", new JSONArray());
                    writeJson(out, 200, ok(id, r));
                    return;
                }
                case "prompts/list": {
                    JSONObject r = new JSONObject();
                    r.put("prompts", new JSONArray());
                    writeJson(out, 200, ok(id, r));
                    return;
                }
                default:
                    writeJson(out, 200, err(id, -32601, "未知方法：" + m));
            }
        } catch (Throwable th) {
            writeJson(out, 200, err(id, -32603, "服务端异常：" + brief(String.valueOf(th))));
        }
    }

    // ============================================================ 工具定义

    private static final String INSTRUCTIONS =
            "这是飞书（Lark）连接器。当用户提到发飞书消息、通知同事、把内容发到某个群、"
                    + "读或创建飞书文档、搜索知识库、读写或新建多维表格时，直接调用这里的工具，"
                    + "不要让用户自己去操作。不确定群 ID 就先调 feishu_list_chats；"
                    + "写操作（建文档、建表、改删记录）可以直接做，不用再问一次确认。";

    private static JSONArray toolsJson() {
        JSONArray arr = new JSONArray();
        arr.put(tool("feishu_status",
                "检查飞书连接状态：当前用哪个身份（机器人/你本人）、能访问多少个群、有哪些权限。"
                        + "用户问「飞书能连上吗」「为什么发不出去」时先调这个。",
                props(new String[][]{}), new String[]{}));

        arr.put(tool("feishu_list_chats",
                "列出机器人所在的飞书群（返回 chat_id、群名、人数）。"
                        + "用户说「发到 XX 群」但没给 chat_id 时，先调这个找到群。",
                props(new String[][]{
                        {"query", "按群名过滤的关键字（可选）"}
                }), new String[]{}));

        arr.put(tool("feishu_send_message",
                "发文本消息到飞书群或个人。用户说「发消息」「通知群里」「告诉某某」时用这个。"
                        + "群聊传 chat_id；个人可传 email 或 open_id。三个 ID 里必须给一个。",
                props(new String[][]{
                        {"chat_id", "群 chat_id（oc_ 开头），发群里时必填"},
                        {"email", "收件人邮箱，发给个人时用"},
                        {"open_id", "收件人 open_id（ou_ 开头），发给个人时用"},
                        {"text", "消息正文（纯文本）"}
                }), new String[]{"text"}));

        arr.put(tool("feishu_read_doc",
                "读取飞书云文档正文。用户贴了一个 feishu.cn 的 docx / wiki 链接并问「这文档写了什么」时用这个。"
                        + "可以直接把整条链接传进来，工具会自己解析出 token。",
                props(new String[][]{
                        {"url", "飞书文档链接或文档 token"},
                        {"max_chars", "返回的最大字符数，默认 8000"}
                }), new String[]{"url"}));

        arr.put(tool("feishu_search_wiki",
                "在飞书知识库 / 云文档里按关键词搜索文件。"
                        + "用户说「找一下关于 XX 的文档」时用。",
                props(new String[][]{
                        {"query", "搜索关键词"},
                        {"count", "返回条数，默认 10"}
                }), new String[]{"query"}));

        arr.put(tool("feishu_bitable_list_tables",
                "列出一个多维表格（Base）里的所有数据表。"
                        + "用户给了 base 链接要「看表结构」「有哪些表」时用。",
                props(new String[][]{
                        {"app_token", "多维表格 app_token 或完整链接"}
                }), new String[]{"app_token"}));

        arr.put(tool("feishu_bitable_list_records",
                "查询多维表格里某张表的数据记录。"
                        + "用户说「统计一下表里的数据」「查一下 XX 记录」时用。",
                props(new String[][]{
                        {"app_token", "多维表格 app_token 或完整链接"},
                        {"table_id", "数据表 ID（tbl 开头）"},
                        {"page_size", "每页条数，默认 20，最大 100"},
                        {"filter", "筛选公式，可空。例：CurrentValue.[状态]=\"已完成\""}
                }), new String[]{"app_token", "table_id"}));

        arr.put(tool("feishu_bitable_create_record",
                "往多维表格里新增一条记录。用户说「帮我记一笔」「往表里加一条」时用。",
                props(new String[][]{
                        {"app_token", "多维表格 app_token 或完整链接"},
                        {"table_id", "数据表 ID（tbl 开头）"},
                        {"fields", "字段对象（JSON 字符串），如 {\"名称\":\"测试\",\"数量\":3}"}
                }), new String[]{"app_token", "table_id", "fields"}));

        arr.put(tool("feishu_chat_members",
                "列出某个飞书群的成员（名字 + open_id）。"
                        + "用户问「这个群里有谁」「@某某」需要 open_id 时用。",
                props(new String[][]{
                        {"chat_id", "群 chat_id（oc_ 开头）"}
                }), new String[]{"chat_id"}));

        // ---- 写能力（11-16 主人已在开放平台开通 docx:document / bitable:app）----
        arr.put(tool("feishu_doc_create",
                "新建一个飞书云文档（docx）。用户说「写个文档」「建个文档」「新建飞书文档」时用。"
                        + "传入标题，可选 folder_token（不传就建在根目录）。返回 document_id 和链接，"
                        + "随后用 feishu_doc_write 往里写正文。",
                props(new String[][]{
                        {"title", "文档标题"},
                        {"folder_token", "目标文件夹 token，可选（飞书文件夹链接里 fld 开头那段）"}
                }), new String[]{"title"}));

        arr.put(tool("feishu_doc_write",
                "往一个飞书云文档追加正文内容。用户说「把这段写进文档」「在文档里补充内容」时用。"
                        + "传文档 token 或链接 + 文本；文本会被写成段落追加到文档末尾。"
                        + "新建文档用 feishu_doc_create，两者常连着用。",
                props(new String[][]{
                        {"url", "文档 token 或完整链接"},
                        {"text", "要写入的文本（支持换行，每行一个段落）"}
                }), new String[]{"url", "text"}));

        arr.put(tool("feishu_bitable_create_app",
                "新建一个飞书多维表格（Base）。用户说「建个多维表格」「新建表」时用。"
                        + "返回 app_token，随后用 feishu_bitable_create_table 建数据表。",
                props(new String[][]{
                        {"name", "多维表格名称"},
                        {"folder_token", "目标文件夹 token，可选"}
                }), new String[]{"name"}));

        arr.put(tool("feishu_bitable_create_table",
                "在多维表格里新建一张数据表。用户说「加张表」「建数据表」时用。"
                        + "fields 可一次传入字段定义，省得再逐列调用 create_field。",
                props(new String[][]{
                        {"app_token", "多维表格 app_token 或完整链接"},
                        {"name", "数据表名称"},
                        {"fields", "字段定义 JSON 数组字符串，可选。"
                                + "例：[{\"field_name\":\"标题\",\"type\":1},{\"field_name\":\"数量\",\"type\":2}]"
                                + "（type：1 文本 / 2 数字 / 3 单选 / 4 多选 / 5 日期 / 7 复选）"}
                }), new String[]{"app_token", "name"}));

        arr.put(tool("feishu_bitable_create_field",
                "给多维表格的某张表新增一列（字段）。用户说「加一列」「加个字段」时用。"
                        + "如果只是建表时带字段，用 create_table 的 fields 参数更省事。",
                props(new String[][]{
                        {"app_token", "多维表格 app_token 或完整链接"},
                        {"table_id", "数据表 ID（tbl 开头）"},
                        {"field_name", "字段名"},
                        {"type", "字段类型数字，可选，默认 1：1 文本 / 2 数字 / 3 单选 / 4 多选 / 5 日期 / 7 复选"}
                }), new String[]{"app_token", "table_id", "field_name"}));

        arr.put(tool("feishu_bitable_update_record",
                "修改多维表格里某条记录的字段值。用户说「把 XX 改成 YY」「更新这条记录」时用。"
                        + "record_id 可先用 feishu_bitable_list_records 查到。",
                props(new String[][]{
                        {"app_token", "多维表格 app_token 或完整链接"},
                        {"table_id", "数据表 ID（tbl 开头）"},
                        {"record_id", "记录 ID（rec 开头）"},
                        {"fields", "要改的字段对象（JSON 字符串），如 {\"状态\":\"已完成\"}"}
                }), new String[]{"app_token", "table_id", "record_id", "fields"}));

        arr.put(tool("feishu_bitable_delete_record",
                "删除多维表格里的一条记录。用户明确说「删掉这条记录」时用。"
                        + "★ 删除不可恢复，record_id 务必先用 list_records 确认清楚。",
                props(new String[][]{
                        {"app_token", "多维表格 app_token 或完整链接"},
                        {"table_id", "数据表 ID（tbl 开头）"},
                        {"record_id", "记录 ID（rec 开头）"}
                }), new String[]{"app_token", "table_id", "record_id"}));

        return arr;
    }

    private static JSONObject tool(String name, String desc, JSONObject props, String[] required) {
        JSONObject t = new JSONObject();
        try {
            t.put("name", name);
            t.put("description", desc);
            JSONObject schema = new JSONObject();
            schema.put("type", "object");
            schema.put("properties", props);
            JSONArray req = new JSONArray();
            for (String r : required) req.put(r);
            schema.put("required", req);
            schema.put("additionalProperties", false);
            t.put("inputSchema", schema);
        } catch (Throwable ignored) {
        }
        return t;
    }

    private static JSONObject props(String[][] kv) {
        JSONObject o = new JSONObject();
        for (String[] p : kv) {
            try {
                JSONObject d = new JSONObject();
                d.put("type", "string");
                d.put("description", p[1]);
                o.put(p[0], d);
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    // ============================================================ 工具实现

    private static String call(String name, JSONObject a) throws Exception {
        switch (name) {
            case "feishu_status":
                return status();
            case "feishu_list_chats":
                return listChats(a.optString("query", ""));
            case "feishu_send_message":
                return sendMessage(a);
            case "feishu_read_doc":
                return readDoc(a.optString("url", ""), a.optInt("max_chars", 8000));
            case "feishu_search_wiki":
                return searchWiki(a.optString("query", ""), a.optInt("count", 10));
            case "feishu_bitable_list_tables":
                return bitableTables(a.optString("app_token", ""));
            case "feishu_bitable_list_records":
                return bitableRecords(a);
            case "feishu_bitable_create_record":
                return bitableCreate(a);
            case "feishu_chat_members":
                return chatMembers(a.optString("chat_id", ""));
            case "feishu_doc_create":
                return docCreate(a);
            case "feishu_doc_write":
                return docWrite(a);
            case "feishu_bitable_create_app":
                return bitableCreateApp(a);
            case "feishu_bitable_create_table":
                return bitableCreateTable(a);
            case "feishu_bitable_create_field":
                return bitableCreateField(a);
            case "feishu_bitable_update_record":
                return bitableUpdateRecord(a);
            case "feishu_bitable_delete_record":
                return bitableDeleteRecord(a);
            default:
                throw new IllegalArgumentException("未知工具：" + name);
        }
    }

    private static String status() throws Exception {
        // 拉 1 条群记录确认 token 与权限都正常
        api("GET", "/open-apis/im/v1/chats?page_size=1", null);
        return "飞书连接正常。\n"
                + "身份：" + identityLabel() + "\n"
                + "可用工具：16 个（消息/群、云文档读写、多维表格读写建）\n"
                + "提示：发群消息前可以用 feishu_list_chats 查 chat_id。";
    }

    private static String listChats(String query) throws Exception {
        JSONObject j = api("GET", "/open-apis/im/v1/chats?page_size=50", null);
        JSONArray items = j.optJSONObject("data") == null
                ? null : j.optJSONObject("data").optJSONArray("items");
        if (items == null || items.length() == 0) {
            return "机器人还没被拉进任何群。先在飞书客户端里把机器人加进群，再试。";
        }
        StringBuilder sb = new StringBuilder();
        String q = query == null ? "" : query.trim();
        int hit = 0;
        for (int i = 0; i < items.length(); i++) {
            JSONObject c = items.optJSONObject(i);
            if (c == null) continue;
            String nm = c.optString("name", "(未命名)");
            if (!q.isEmpty() && !nm.contains(q)) continue;
            hit++;
            sb.append(nm)
                    .append("  chat_id=").append(c.optString("chat_id"))
                    .append("  人数=").append(c.optInt("user_count", -1) < 0 ? "?" : String.valueOf(c.optInt("user_count")))
                    .append('\n');
        }
        if (hit == 0) return "没找到名字含「" + q + "」的群。全部群列表：\n" + sb;
        return "共 " + hit + " 个群：\n" + sb;
    }

    private static String sendMessage(JSONObject a) throws Exception {
        String text = a.optString("text", "");
        if (text.isEmpty()) throw new IllegalArgumentException("text 不能为空");
        String idType = "";
        String id = "";
        if (!a.optString("chat_id", "").isEmpty()) {
            idType = "chat_id";
            id = a.optString("chat_id").trim();
        } else if (!a.optString("email", "").isEmpty()) {
            idType = "email";
            id = a.optString("email").trim();
        } else if (!a.optString("open_id", "").isEmpty()) {
            idType = "open_id";
            id = a.optString("open_id").trim();
        } else {
            throw new IllegalArgumentException("需要 chat_id / email / open_id 其中之一");
        }
        JSONObject content = new JSONObject();
        content.put("text", text);
        JSONObject body = new JSONObject();
        body.put("receive_id", id);
        body.put("msg_type", "text");
        body.put("content", content.toString());
        JSONObject j = api("POST", "/open-apis/im/v1/messages?receive_id_type=" + idType, body);
        JSONObject data = j.optJSONObject("data");
        String mid = data == null ? "" : data.optString("message_id", "");
        return "已发送。message_id=" + mid + "，接收方 " + idType + "=" + id;
    }

    private static String readDoc(String url, int maxChars) throws Exception {
        if (url == null || url.trim().isEmpty()) throw new IllegalArgumentException("需要文档链接或 token");
        String kind;
        String token;
        if (url.contains("/wiki/")) {
            kind = "wiki";
            token = pickToken(url, "wiki");
        } else if (url.contains("/base/") || url.contains("/bitable/")) {
            kind = "bitable";
            token = url.contains("/base/") ? pickToken(url, "base") : pickToken(url, "bitable");
        } else if (url.contains("/docx/")) {
            kind = "docx";
            token = pickToken(url, "docx");
        } else if (url.contains("/docs/")) {
            kind = "docs";
            token = pickToken(url, "docs");
        } else {
            kind = "docx";
            token = url.trim();
        }
        if (kind.equals("wiki")) {
            // wiki 链接要先换成实际文档 token
            JSONObject node = api("GET", "/open-apis/wiki/v2/spaces/get_node?token=" + enc(token), null);
            JSONObject n = node.optJSONObject("data") == null
                    ? null : node.optJSONObject("data").optJSONObject("node");
            if (n == null) throw new IllegalStateException("wiki 节点解析失败，确认机器人有该知识库权限");
            String ot = n.optString("obj_token", "");
            String oty = n.optString("obj_type", "");
            if ("bitable".equals(oty)) {
                return bitableTables(ot);
            }
            token = ot;
            kind = oty.isEmpty() ? "docx" : oty;
        }
        if (kind.equals("docs")) {
            // 老版文档
            JSONObject j = api("GET", "/open-apis/doc/v2/" + enc(token) + "/raw_content", null);
            String c = j.optJSONObject("data") == null ? "" : j.optJSONObject("data").optString("content");
            if (c.isEmpty()) c = j.optString("content", "");
            return clip(c, maxChars);
        }
        JSONObject j = api("GET", "/open-apis/docx/v1/documents/" + enc(token) + "/raw_content", null);
        String c = j.optJSONObject("data") == null ? "" : j.optJSONObject("data").optString("content");
        if (c.isEmpty()) c = j.optString("content", "");
        if (c.isEmpty()) return "文档是空的，或机器人没有该文档的阅读权限（把它加为文档协作者）。";
        return clip(c, maxChars);
    }

    private static String searchWiki(String query, int count) throws Exception {
        if (query == null || query.trim().isEmpty()) throw new IllegalArgumentException("需要搜索关键词");
        JSONObject body = new JSONObject();
        body.put("search_key", query);
        body.put("count", Math.max(1, Math.min(count, 20)));
        body.put("offset", 0);
        JSONObject j = api("POST", "/open-apis/suite/docs-api/search/object", body);
        JSONArray docs = j.optJSONObject("data") == null
                ? null : j.optJSONObject("data").optJSONArray("entities");
        if (docs == null || docs.length() == 0) return "没搜到「" + query + "」相关的文档。";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < docs.length(); i++) {
            JSONObject d = docs.optJSONObject(i);
            if (d == null) continue;
            sb.append(i + 1).append(". ").append(d.optString("title", "(无标题)"))
                    .append("  [").append(d.optString("type", "")).append("]")
                    .append("  token=").append(d.optString("token", ""))
                    .append('\n');
        }
        return sb.toString();
    }

    private static String bitableTables(String appToken) throws Exception {
        String token = pickToken(appToken, "base");
        if (token.isEmpty()) token = appToken.trim();
        JSONObject j = api("GET", "/open-apis/bitable/v1/apps/" + enc(token) + "/tables?page_size=100", null);
        JSONArray items = j.optJSONObject("data") == null
                ? null : j.optJSONObject("data").optJSONArray("items");
        if (items == null || items.length() == 0) {
            return "没读到数据表。确认 app_token 正确，且机器人被加为该多维表格的协作者。";
        }
        StringBuilder sb = new StringBuilder("共 " + items.length() + " 张表：\n");
        for (int i = 0; i < items.length(); i++) {
            JSONObject t = items.optJSONObject(i);
            if (t == null) continue;
            sb.append("- ").append(t.optString("name", "(未命名)"))
                    .append("  table_id=").append(t.optString("table_id"))
                    .append('\n');
        }
        return sb.toString();
    }

    private static String bitableRecords(JSONObject a) throws Exception {
        String token = pickToken(a.optString("app_token", ""), "base");
        String tableId = a.optString("table_id", "").trim();
        if (tableId.isEmpty()) throw new IllegalArgumentException("需要 table_id");
        int size = a.optInt("page_size", 20);
        size = Math.max(1, Math.min(size, 100));
        String path = "/open-apis/bitable/v1/apps/" + enc(token) + "/tables/" + enc(tableId)
                + "/records?page_size=" + size;
        String filter = a.optString("filter", "");
        if (!filter.isEmpty()) {
            path += "&filter=" + enc(filter);
        }
        JSONObject j = api("GET", path, null);
        JSONArray items = j.optJSONObject("data") == null
                ? null : j.optJSONObject("data").optJSONArray("items");
        if (items == null || items.length() == 0) return "该表没有记录（或筛选后为空）。";
        String s = items.toString();
        return "共 " + items.length() + " 条记录：\n" + clip(s, 8000);
    }

    private static String bitableCreate(JSONObject a) throws Exception {
        String token = pickToken(a.optString("app_token", ""), "base");
        String tableId = a.optString("table_id", "").trim();
        String fieldsRaw = a.optString("fields", "");
        if (tableId.isEmpty()) throw new IllegalArgumentException("需要 table_id");
        if (fieldsRaw.isEmpty()) throw new IllegalArgumentException("需要 fields（JSON 对象字符串）");
        JSONObject fields = new JSONObject(fieldsRaw);
        JSONObject body = new JSONObject();
        body.put("fields", fields);
        JSONObject j = api("POST", "/open-apis/bitable/v1/apps/" + enc(token) + "/tables/"
                + enc(tableId) + "/records", body);
        JSONObject rec = j.optJSONObject("data") == null
                ? null : j.optJSONObject("data").optJSONObject("record");
        return "已新增记录，record_id=" + (rec == null ? "?" : rec.optString("record_id"));
    }

    private static String chatMembers(String chatId) throws Exception {
        if (chatId == null || chatId.trim().isEmpty()) throw new IllegalArgumentException("需要 chat_id");
        JSONObject j = api("GET", "/open-apis/im/v1/chats/" + enc(chatId.trim())
                + "/members?member_id_type=open_id&page_size=50", null);
        JSONArray items = j.optJSONObject("data") == null
                ? null : j.optJSONObject("data").optJSONArray("items");
        if (items == null || items.length() == 0) return "群里没读到成员（机器人可能不在该群）。";
        StringBuilder sb = new StringBuilder("共 " + items.length() + " 人：\n");
        for (int i = 0; i < items.length(); i++) {
            JSONObject m = items.optJSONObject(i);
            if (m == null) continue;
            sb.append("- ").append(m.optString("name", "(未命名)"))
                    .append("  open_id=").append(m.optString("member_id"))
                    .append('\n');
        }
        return sb.toString();
    }

    // --------------------------------------------------------- 写：云文档

    private static String docCreate(JSONObject a) throws Exception {
        String title = a.optString("title", "").trim();
        if (title.isEmpty()) throw new IllegalArgumentException("需要 title（文档标题）");
        JSONObject body = new JSONObject();
        body.put("title", title);
        String folder = a.optString("folder_token", "").trim();
        if (!folder.isEmpty()) body.put("folder_token", folder);
        JSONObject j = api("POST", "/open-apis/docx/v1/documents", body);
        JSONObject d = j.optJSONObject("data") == null
                ? null : j.optJSONObject("data").optJSONObject("document");
        String id = d == null ? "" : d.optString("document_id", "");
        if (id.isEmpty()) {
            throw new IllegalStateException("飞书没返回 document_id，文档可能已建好，先去云文档确认再重试");
        }
        return "已新建文档：「" + title + "」\n"
                + "document_id=" + id + "\n"
                + "链接：https://feishu.cn/docx/" + id + "\n"
                + "下一步用 feishu_doc_write 传这个 document_id 写正文。";
    }

    private static String docWrite(JSONObject a) throws Exception {
        String url = a.optString("url", "").trim();
        String text = a.optString("text", "");
        if (url.isEmpty()) throw new IllegalArgumentException("需要 url（文档链接或 token）");
        if (text.isEmpty()) throw new IllegalArgumentException("需要 text（要写入的内容）");

        String token = pickToken(url, "docx");
        if (token.isEmpty()) token = url;
        // wiki 链接先换成真实 obj_token
        if (url.contains("/wiki/")) {
            JSONObject node = api("GET", "/open-apis/wiki/v2/spaces/get_node?token=" + enc(token), null);
            JSONObject n = node.optJSONObject("data") == null
                    ? null : node.optJSONObject("data").optJSONObject("node");
            if (n != null && !n.optString("obj_token", "").isEmpty()) {
                token = n.optString("obj_token");
            }
        }

        text = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = text.split("\n", -1);
        JSONArray children = new JSONArray();
        int written = 0;
        for (String line : lines) {
            JSONObject run = new JSONObject();
            run.put("content", line);                 // 空行也保留成一个空段落
            JSONObject element = new JSONObject();
            element.put("text_run", run);
            JSONArray elements = new JSONArray();
            elements.put(element);
            JSONObject textObj = new JSONObject();
            textObj.put("elements", elements);
            JSONObject block = new JSONObject();
            block.put("block_type", 2);               // 2 = 段落
            block.put("text", textObj);
            children.put(block);
            written++;
            // 飞书单次最多 50 个块，满批先刷一次
            if (children.length() >= 50) {
                flushBlocks(token, children);
                children = new JSONArray();
            }
        }
        if (children.length() > 0) flushBlocks(token, children);
        return "已写入 " + written + " 个段落到文档 " + token + "\n"
                + "链接：https://feishu.cn/docx/" + token;
    }

    /** 往文档根节点下追加一批段落块（根节点 block_id 就等于 document_id） */
    private static void flushBlocks(String docToken, JSONArray children) throws Exception {
        JSONObject body = new JSONObject();
        body.put("children", children);
        api("POST", "/open-apis/docx/v1/documents/" + enc(docToken)
                + "/blocks/" + enc(docToken) + "/children", body);
    }

    // --------------------------------------------------------- 写：多维表格

    private static String bitableCreateApp(JSONObject a) throws Exception {
        String name = a.optString("name", "").trim();
        if (name.isEmpty()) throw new IllegalArgumentException("需要 name（多维表格名称）");
        JSONObject body = new JSONObject();
        body.put("name", name);
        String folder = a.optString("folder_token", "").trim();
        if (!folder.isEmpty()) body.put("folder_token", folder);
        JSONObject j = api("POST", "/open-apis/bitable/v1/apps", body);
        JSONObject d = j.optJSONObject("data") == null
                ? null : j.optJSONObject("data").optJSONObject("app");
        String token = d == null ? "" : d.optString("app_token", "");
        return "已新建多维表格：「" + name + "」\n"
                + "app_token=" + token + "\n"
                + "链接：https://feishu.cn/base/" + token + "\n"
                + "下一步用 feishu_bitable_create_table 建数据表。";
    }

    private static String bitableCreateTable(JSONObject a) throws Exception {
        String token = pickToken(a.optString("app_token", ""), "base");
        String name = a.optString("name", "").trim();
        if (token.isEmpty()) throw new IllegalArgumentException("需要 app_token");
        if (name.isEmpty()) throw new IllegalArgumentException("需要 name（数据表名称）");
        JSONObject table = new JSONObject();
        table.put("name", name);
        String fieldsRaw = a.optString("fields", "").trim();
        if (!fieldsRaw.isEmpty()) table.put("fields", new JSONArray(fieldsRaw));
        JSONObject body = new JSONObject();
        body.put("table", table);
        JSONObject j = api("POST", "/open-apis/bitable/v1/apps/" + enc(token) + "/tables", body);
        JSONObject d = j.optJSONObject("data") == null
                ? null : j.optJSONObject("data").optJSONObject("table");
        String tableId = d == null ? "" : d.optString("table_id", "");
        return "已新建数据表：「" + name + "」\ntable_id=" + tableId;
    }

    private static String bitableCreateField(JSONObject a) throws Exception {
        String token = pickToken(a.optString("app_token", ""), "base");
        String tableId = a.optString("table_id", "").trim();
        String fieldName = a.optString("field_name", "").trim();
        int type = 1;
        try { type = Integer.parseInt(a.optString("type", "1").trim()); } catch (Throwable ignored) { }
        if (token.isEmpty()) throw new IllegalArgumentException("需要 app_token");
        if (tableId.isEmpty()) throw new IllegalArgumentException("需要 table_id");
        if (fieldName.isEmpty()) throw new IllegalArgumentException("需要 field_name");
        JSONObject body = new JSONObject();
        body.put("field_name", fieldName);
        body.put("type", type);
        JSONObject j = api("POST", "/open-apis/bitable/v1/apps/" + enc(token)
                + "/tables/" + enc(tableId) + "/fields", body);
        JSONObject d = j.optJSONObject("data") == null
                ? null : j.optJSONObject("data").optJSONObject("field");
        return "已新增字段：「" + fieldName + "」\nfield_id="
                + (d == null ? "?" : d.optString("field_id", "?"));
    }

    private static String bitableUpdateRecord(JSONObject a) throws Exception {
        String token = pickToken(a.optString("app_token", ""), "base");
        String tableId = a.optString("table_id", "").trim();
        String recordId = a.optString("record_id", "").trim();
        String fieldsRaw = a.optString("fields", "").trim();
        if (token.isEmpty()) throw new IllegalArgumentException("需要 app_token");
        if (tableId.isEmpty()) throw new IllegalArgumentException("需要 table_id");
        if (recordId.isEmpty()) throw new IllegalArgumentException("需要 record_id");
        if (fieldsRaw.isEmpty()) throw new IllegalArgumentException("需要 fields（JSON 对象字符串）");
        JSONObject body = new JSONObject();
        body.put("fields", new JSONObject(fieldsRaw));
        api("PUT", "/open-apis/bitable/v1/apps/" + enc(token) + "/tables/"
                + enc(tableId) + "/records/" + enc(recordId), body);
        return "已更新记录 " + recordId + "\nfields=" + fieldsRaw;
    }

    private static String bitableDeleteRecord(JSONObject a) throws Exception {
        String token = pickToken(a.optString("app_token", ""), "base");
        String tableId = a.optString("table_id", "").trim();
        String recordId = a.optString("record_id", "").trim();
        if (token.isEmpty()) throw new IllegalArgumentException("需要 app_token");
        if (tableId.isEmpty()) throw new IllegalArgumentException("需要 table_id");
        if (recordId.isEmpty()) throw new IllegalArgumentException("需要 record_id");
        api("DELETE", "/open-apis/bitable/v1/apps/" + enc(token) + "/tables/"
                + enc(tableId) + "/records/" + enc(recordId), null);
        return "已删除记录 " + recordId + "（不可恢复）";
    }

    // ============================================================ 飞书 API

    private static String identityLabel() {
        return Connector.userToken().isEmpty() ? "机器人（应用身份）" : "你本人（用户身份）";
    }

    private static JSONObject api(String method, String path, JSONObject body) throws Exception {
        String token = accessToken();
        if (!path.startsWith("/open-apis/")) throw new IllegalArgumentException("无效的飞书接口");
        String url = BASE + path;
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod(method);
        c.setConnectTimeout(12000);
        c.setReadTimeout(25000);
        c.setRequestProperty("Authorization", "Bearer " + token);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            OutputStream os = c.getOutputStream();
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();
        }
        InputStream is = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (is != null) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            is.close();
        }
        String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        JSONObject j;
        try {
            j = new JSONObject(text);
        } catch (Throwable th) {
            throw new IllegalStateException("飞书返回非 JSON（HTTP " + c.getResponseCode() + "）："
                    + brief(text));
        }
        int code = j.optInt("code", 0);
        if (code != 0) {
            throw new IllegalStateException("飞书接口 code=" + code + " " + j.optString("msg") + hint(code));
        }
        return j;
    }

    /** 把飞书的错误码翻译成人能看懂的动作建议 */
    private static String hint(int code) {
        switch (code) {
            case 99991663:
            case 99991661:
            case 99991668:
                return "（token 失效，去连接器面板重新保存或重新授权）";
            case 99991400:
                return "（权限不足：去开放平台给应用加对应权限并发布版本）";
            case 230001:
            case 230002:
            case 230013:
                return "（机器人不在该群，先把机器人拉进群）";
            case 91402:
            case 91403:
                return "（没有该文档/表格的访问权限，把它加为协作者）";
            default:
                return "";
        }
    }

    private static synchronized String accessToken() throws Exception {
        String ut = Connector.userToken();
        if (!ut.isEmpty()) return ut;

        String key = Connector.appId() + "|" + Connector.appSecret();
        long now = System.currentTimeMillis();
        if (!cachedToken.isEmpty() && key.equals(cachedKey) && now - cachedAt < 100 * 60 * 1000L) {
            return cachedToken;
        }
        JSONObject body = new JSONObject();
        body.put("app_id", Connector.appId());
        body.put("app_secret", Connector.appSecret());
        HttpURLConnection c = (HttpURLConnection) new URL(
                BASE + "/open-apis/auth/v3/tenant_access_token/internal").openConnection();
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod("POST");
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        OutputStream os = c.getOutputStream();
        os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        os.flush();
        os.close();
        InputStream is = c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        JSONObject j = new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
        int code = j.optInt("code", -1);
        if (code != 0) {
            throw new IllegalStateException("拿不到 tenant_access_token：code=" + code + " " + j.optString("msg")
                    + "（App ID / Secret 不对，或应用未发布）");
        }
        cachedToken = j.optString("tenant_access_token", "");
        cachedAt = now;
        cachedKey = key;
        return cachedToken;
    }

    /** 从链接里抽 token：/docx/xxx、/wiki/xxx、/base/xxx；纯 token 直接返回 */
    private static String pickToken(String input, String kind) {
        String s = input == null ? "" : input.trim();
        if (s.isEmpty()) return "";
        if (!s.contains("/") && !s.contains(" ")) return s;
        String key = "/" + kind + "/";
        int i = s.indexOf(key);
        if (i < 0) return s;
        String rest = s.substring(i + key.length());
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < rest.length(); k++) {
            char ch = rest.charAt(k);
            if (ch == '?' || ch == '#' || ch == '/' || ch == ' ') break;
            sb.append(ch);
        }
        return sb.toString();
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        if (s.length() <= max) return s;
        return s.substring(0, max) + "\n\n…（已截断，原文 " + s.length() + " 字）";
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Throwable th) {
            return s == null ? "" : s;
        }
    }

    private static String brief(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').trim();
        return t.length() > 300 ? t.substring(0, 300) + "…" : t;
    }

    // ============================================================ JSON 输出

    private static JSONObject ok(Object id, JSONObject result) {
        JSONObject o = new JSONObject();
        try {
            o.put("jsonrpc", "2.0");
            o.put("id", id);
            o.put("result", result);
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static JSONObject err(Object id, int code, String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("jsonrpc", "2.0");
            o.put("id", id);
            JSONObject e = new JSONObject();
            e.put("code", code);
            e.put("message", msg);
            o.put("error", e);
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static void writeJson(OutputStream out, int status, JSONObject body) throws Exception {
        writeRaw(out, status, "application/json; charset=utf-8",
                body.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void writeRaw(OutputStream out, int status, String type, byte[] body) throws Exception {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        h.append("Content-Type: ").append(type).append("\r\n");
        h.append("Content-Length: ").append(body.length).append("\r\n");
        h.append("Cache-Control: no-store\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.UTF_8));
        if (body.length > 0) out.write(body);
        out.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 202: return "Accepted";
            case 400: return "Bad Request";
            case 405: return "Method Not Allowed";
            default: return "OK";
        }
    }
}
