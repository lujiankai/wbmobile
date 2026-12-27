package com.ljk.wbmobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

/**
 * 给 WorkBuddy 引擎拼提示词的部件。
 *
 * 背景：twoyi（Mobilerun）把「大脑」当成 OpenAI Chat Completions 来调。
 * 但我们的引擎是个完整 agent —— 它自己执行工具，不会照着 twoyi 的格式回 tool_calls。
 * 所以网关要扮演「翻译官」：
 *   1. 把 twoyi 的 system 提示 + 工具清单 + 任务 + 上一步工具结果，
 *      重新拼成一段带硬约束的文字（要求引擎只吐 <function_calls> 块）；
 *   2. 引擎吐完 XML，网关再翻译回 twoyi 认的形式。
 *
 * 之所以让引擎吐 XML 而不是原生 tool_calls：引擎根本没有「回传 tool_calls」这个能力，
 * 它只认提示词里的格式。实测 hy3 + 硬约束提示，XML 吐出率最高。
 */
public final class WbBrain {

    /**
     * 提示策略。实测（每种跑 4 次，只看是否吐出可解析的 &lt;function_calls&gt;）：
     *   0 中文角色替换 + hy3   → 4/4
     *   1 英文硬约束 + hy4free → 3/4
     *   2 few-shot 示例 + hy4free → 3/4
     *   1 英文硬约束 + hy3   → 1/4（还会自己发起 Bash 工具调用）
     * 单个策略不稳，所以网关按顺序试多个策略 + 模型降级，取第一个成功的。
     */
    public static final int STRATEGY_PLAIN = 4;
    public static final int STRATEGY_OPTIONAL = 3;
    public static final int STRATEGY_CN = 0;
    public static final int STRATEGY_EN = 1;
    public static final int STRATEGY_FEWSHOT = 2;

    /** 策略 0：中文「角色替换」版 —— 实测最稳 */
    private static final String RULES_CN =
            "你是一个纯粹的「工具调用生成器」，不是执行者，也不是编程助手。\n\n"
                    + "你的唯一职责：读懂用户任务，输出**一个** XML 工具调用块。"
                    + "你的回复里除了这个块，不能有任何别的文字。\n\n"
                    + "输出格式（严格照抄）：\n\n"
                    + "<function_calls>\n"
                    + "<invoke name=\"工具名\">\n"
                    + "<parameter name=\"参数名\">参数值</parameter>\n"
                    + "</invoke>\n"
                    + "</function_calls>\n\n"
                    + "硬性要求：\n"
                    + "1. 你没有任何工具，不要执行命令、不要读写文件、不要用终端、不要打开任何 App。\n"
                    + "2. 回复只能是那一个 <function_calls> 块，前面后面一个字都不能多。\n"
                    + "3. 不要写「我将要……」这类说明，不要解释，直接给块。\n"
                    + "4. 工具名和参数名必须严格取自上面的工具清单。\n"
                    + "5. 任务完成时调用 complete(success=true, message=\"...\")。\n";

    /** 策略 1：英文硬约束版 */
    private static final String RULES_EN =
            "## HARD RULES (must follow)\n"
                    + "1. You are a tool-call generator, NOT an agent that acts on the device.\n"
                    + "2. You have NO tools of your own. Never run a command, never read or write a file, never use a terminal.\n"
                    + "3. Your ENTIRE reply must be exactly one <function_calls> block. No explanation before or after it.\n"
                    + "4. Never describe what you will do. Never say \"I will ...\". Just emit the block.\n"
                    + "5. If the task is done, call complete(success=true, message=\"...\").\n";

    /** 策略 2：few-shot 示例版 */
    private static final String RULES_FEWSHOT =
            "## Example\n"
                    + "User: Open the Settings app\n"
                    + "Assistant:\n"
                    + "<function_calls>\n"
                    + "<invoke name=\"open_app\">\n"
                    + "<parameter name=\"text\">Settings</parameter>\n"
                    + "</invoke>\n"
                    + "</function_calls>\n\n"
                    + "User: Tap the button labeled WiFi\n"
                    + "Assistant:\n"
                    + "<function_calls>\n"
                    + "<invoke name=\"click\">\n"
                    + "<parameter name=\"index\">3</parameter>\n"
                    + "</invoke>\n"
                    + "</function_calls>\n\n"
                    + "Now answer in exactly the same way. Output ONLY the <function_calls> block, no explanation.\n";

    /** XML 格式说明 */
    private static final String XML_EXAMPLE =
            "## Tool Call Format\n"
                    + "To call a tool, wrap it in <function_calls> tags:\n\n"
                    + "<function_calls>\n"
                    + "<invoke name=\"TOOL_NAME\">\n"
                    + "<parameter name=\"PARAM_NAME\">value</parameter>\n"
                    + "</invoke>\n"
                    + "</function_calls>\n\n";
    private static final String XML_FORMAT = XML_EXAMPLE
                    + "Emit exactly one <function_calls> block per response. Write tool-call tags only inside the call.\n";

    /**
     * 组装给引擎的提示词。
     *
     * @param msgs     OpenAI 的 messages 数组
     * @param tools    OpenAI 的 tools 数组（twoyi native 模式会带；非 native 模式没有，
     *                 此时工具清单靠 system 提示里已有的内容）
     * @param strategy 提示策略，见 STRATEGY_* 常量
     * @return 拼好的提示词
     */
    public static String buildPrompt(JSONArray msgs, JSONArray tools, int strategy) {
        StringBuilder system = new StringBuilder();
        StringBuilder task = new StringBuilder();
        StringBuilder history = new StringBuilder();
        StringBuilder results = new StringBuilder();

        if (msgs != null) {
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "user");
                String text = contentToText(m.opt("content"));
                if (text.isEmpty()) continue;
                if ("system".equals(role)) {
                    system.append(text).append("\n\n");
                } else if ("tool".equals(role)) {
                    String name = m.optString("name", "");
                    if (name.isEmpty()) name = m.optString("tool_call_id", "");
                    results.append(WbToolCalls.formatToolResults(name, text)).append("\n");
                } else if ("assistant".equals(role)) {
                    // 上一轮模型输出：如果是工具调用就原样留着，引擎要知道上一步做了什么
                    history.append(text).append("\n\n");
                } else {
                    task.append(text).append("\n\n");
                }
            }
        }

        boolean hasTool = hasToolInfo(msgs, tools);
        if (strategy == STRATEGY_PLAIN || !hasTool) {
            // ★ 没有工具信息 = 客户端只是想聊天。朴素透传即可，
            //   套上「## Task / XML 格式」那套结构反而会让引擎产出空回复。
            StringBuilder plain = new StringBuilder();
            if (system.length() > 0) plain.append(system);
            plain.append(task.length() > 0 ? task.toString().trim() : "（无内容）");
            if (results.length() > 0) plain.append("\n\n").append(results);
            if (history.length() > 0) plain.append("\n\n").append(history);
            return plain.toString().trim();
        }

        StringBuilder sb = new StringBuilder(2048);
        if (system.length() > 0) sb.append(system);
        // 工具清单：请求带了 tools 就以它为准（native 模式）；没带就用 system 里原有的
        String rendered = renderTools(tools);
        if (!rendered.isEmpty()) {
            sb.append("## Available Tools\n").append(rendered).append("\n\n");
        }

        // ★ 关键：只有「请求里确实有工具信息」时才注入 XML 格式与硬约束。
        //   否则（既没 tools、system 里也没工具清单）引擎会陷入纠结：
        //   一边被要求「只输出 <function_calls> 块」，一边无工具可调，
        //   结果只吐思考不出最终回复，网关这边一直读到超时 —— 这是 alpha44 起的回归根因。
        boolean injectXmlRules = !rendered.isEmpty() || mentionsTools(system.toString());
        if (injectXmlRules) {
            sb.append(strategy == STRATEGY_OPTIONAL ? XML_EXAMPLE : XML_FORMAT);
            if (strategy == STRATEGY_OPTIONAL) {
                sb.append("Use this format only for requested tool calls. Otherwise respond in plain text.\n");
            } else if (strategy == STRATEGY_EN) {
                sb.append(RULES_EN);
            } else if (strategy == STRATEGY_FEWSHOT) {
                sb.append(RULES_FEWSHOT);
            } else {
                sb.append(RULES_CN);
            }
        }
        if (history.length() > 0) {
            sb.append("\n## Your Previous Output\n").append(history);
        }
        sb.append("\n## Task\n").append(task.length() > 0 ? task.toString().trim() : "(继续上一步)");
        if (results.length() > 0) {
            sb.append("\n\n## Tool Results (what actually happened)\n").append(results);
        }
        return sb.toString().trim();
    }

    /** 请求里是否含工具信息（tools 非空，或 system 提示里自带工具说明） */
    public static boolean hasToolInfo(JSONArray msgs, JSONArray tools) {
        if (tools != null && tools.length() > 0) return true;
        if (msgs == null) return false;
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            if (!"system".equals(m.optString("role", ""))) continue;
            if (mentionsTools(contentToText(m.opt("content")))) return true;
        }
        return false;
    }

    /** system 提示里是否自带工具说明（twoyi 渲染好的提示词会带） */
    static boolean mentionsTools(String system) {
        if (system == null) return false;
        String s = system.toLowerCase(Locale.ROOT);
        return s.contains("<function_calls>") || s.contains("<invoke ")
                || s.contains("## available tools") || s.contains("<tools>");
    }

    /** 把 OpenAI 的 tools 数组渲染成人类可读的清单 */
    static String renderTools(JSONArray tools) {
        if (tools == null || tools.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            if (fn == null) fn = t;
            String name = fn.optString("name", "");
            if (name.isEmpty()) continue;
            String desc = fn.optString("description", "");
            StringBuilder params = new StringBuilder();
            JSONObject ps = fn.optJSONObject("parameters");
            if (ps != null) {
                JSONObject props = ps.optJSONObject("properties");
                if (props != null) {
                    java.util.Iterator<String> it = props.keys();
                    boolean first = true;
                    while (it.hasNext()) {
                        String pk = it.next();
                        if (!first) params.append(", ");
                        first = false;
                        JSONObject pv = props.optJSONObject(pk);
                        String type = pv == null ? "string" : pv.optString("type", "string");
                        params.append(pk).append(": ").append(type);
                        if (pv != null && pv.has("default")) {
                            params.append(" = ").append(pv.opt("default").toString());
                        }
                    }
                }
            }
            sb.append("- ").append(name).append("(").append(params).append(")");
            if (!desc.isEmpty()) sb.append(": ").append(desc.replace('\n', ' '));
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * 把引擎的回复变成给 twoyi 的结果。
     *
     * @param nativeMode 请求里带 tools → twoyi 期望原生 tool_calls；
     *                   否则 twoyi 自己从文本里解析 XML，内容原样返回即可。
     * @return [toolCallsJsonArray 或 null, 要返回给客户端的文本]
     */
    public static Object[] translate(String engineReply, boolean nativeMode) {
        List<WbToolCalls.Call> calls = WbToolCalls.parse(engineReply);
        if (calls.isEmpty()) {
            // 没有工具调用 → 普通文本回复
            return new Object[]{null, engineReply == null ? "" : engineReply};
        }
        if (!nativeMode) {
            // twoyi 非 native 模式：它自己会从文本里找 <function_calls>，
            // 所以只把 XML 块还回去，顺手把引擎的废话剔掉（twoyi 只执行第一个块）。
            String block = extractBlock(engineReply);
            return new Object[]{null, block.isEmpty() ? engineReply : block};
        }
        // native 模式：翻译成 OpenAI 的 tool_calls
        return new Object[]{WbToolCalls.toOpenAiToolCalls(calls, ""), null};
    }

    /** 抽出原文里的第一个 <function_calls> 块 */
    static String extractBlock(String text) {
        if (text == null) return "";
        int a = text.indexOf("<function_calls>");
        if (a < 0) return "";
        int b = text.indexOf("</function_calls>", a);
        if (b < 0) return "";
        return text.substring(a, b + "</function_calls>".length());
    }

    private static String contentToText(Object c) {
        if (c == null) return "";
        if (c instanceof String) return (String) c;
        if (c instanceof JSONArray) {
            JSONArray a = (JSONArray) c;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                JSONObject part = a.optJSONObject(i);
                if (part == null) continue;
                if (part.has("text")) sb.append(part.optString("text", ""));
            }
            return sb.toString();
        }
        return c.toString();
    }
}
