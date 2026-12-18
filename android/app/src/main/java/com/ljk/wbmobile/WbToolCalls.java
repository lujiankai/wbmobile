package com.ljk.wbmobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把 twoyi（Mobilerun）那套 XML 工具调用格式翻译成 OpenAI 的 tool_calls。
 *
 * 背景：twoyi 的「大脑」用的是 OpenAI Chat Completions 协议。它的 agent 有两种模式：
 *   · native_tools=true  → 模型要回 OpenAI 原生 tool_calls
 *   · native_tools=false → 模型要回 XML：
 *       <function_calls>
 *       <invoke name="open_app">
 *       <parameter name="text">Settings</parameter>
 *       </invoke>
 *       </function_calls>
 * 而我们的 WorkBuddy 引擎是个完整 agent，它自己执行工具、不对外回传 tool_calls。
 * 所以网关的做法是：把 twoyi 渲染好的提示词原样喂给引擎，
 * 引擎照着提示里的格式吐出 XML，网关再把 XML 翻译成 tool_calls 回给 twoyi，
 * 由 twoyi 自己执行（它才有 guest 的控制权）。
 */
public final class WbToolCalls {

    /** 一个被解析出来的工具调用 */
    public static final class Call {
        public final String name;
        public final String id;
        /** 参数按出现顺序保留（XML 的参数是无序的，顺序即模型给的顺序） */
        public final List<String[]> params; // [name, value]

        Call(String name, String id, List<String[]> params) {
            this.name = name;
            this.id = id;
            this.params = params;
        }

        /** OpenAI 的 arguments 是 JSON 字符串 */
        public String argumentsJson() {
            try {
                JSONObject o = new JSONObject();
                for (String[] p : params) {
                    o.put(p[0], coerce(p[1]));
                }
                return o.toString();
            } catch (Throwable th) {
                return "{}";
            }
        }
    }

    /** 值看起来像数字/布尔就转成对应类型，否则当字符串 */
    private static Object coerce(String v) {
        if (v == null) return "";
        String s = v.trim();
        if (s.equals("true")) return Boolean.TRUE;
        if (s.equals("false")) return Boolean.FALSE;
        if (s.matches("-?\\d+")) {
            try {
                long l = Long.parseLong(s);
                if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) return (int) l;
                return l;
            } catch (Throwable ignored) {
            }
        }
        if (s.matches("-?\\d+\\.\\d+")) {
            try {
                return Double.parseDouble(s);
            } catch (Throwable ignored) {
            }
        }
        return v;
    }

    private static final Pattern BLOCK =
            Pattern.compile("<function_calls>(.*?)</function_calls>", Pattern.DOTALL);
    private static final Pattern INVOKE =
            Pattern.compile("<invoke\\s+name=\"([^\"]+)\"\\s*>(.*?)</invoke>", Pattern.DOTALL);
    private static final Pattern PARAM =
            Pattern.compile("<parameter\\s+name=\"([^\"]+)\"\\s*>(.*?)</parameter>", Pattern.DOTALL);
    private static final Pattern ID =
            Pattern.compile("<id>\\s*([A-Za-z0-9_\\-]{1,64})\\s*</id>");

    /**
     * 从模型输出里解析工具调用。
     *
     * 兼容几种写法：
     *   1. <function_calls>…<invoke name="X"><parameter name="P">v</parameter></invoke>…</function_calls>
     *   2. 多个 <invoke> 块（顺序执行）
     *   3. <invoke> 里带 <id>…</id> 时用它当 tool_call id
     *
     * @return 解析出的调用列表；没有则返回空列表（表示这是普通文本回复）
     */
    public static List<Call> parse(String text) {
        List<Call> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        Matcher bm = BLOCK.matcher(text);
        String block = null;
        // 只取第一个 <function_calls> 块（twoyi 的解析器也只执行第一个）
        if (bm.find()) {
            block = bm.group(1);
        } else {
            // 有些模型会把标签写错或漏掉 closing，兜底：直接找 invoke
            block = text;
        }
        Matcher im = INVOKE.matcher(block);
        while (im.find()) {
            String name = im.group(1).trim();
            String inner = im.group(2);
            if (name.isEmpty()) continue;
            List<String[]> params = new ArrayList<>();
            Matcher pm = PARAM.matcher(inner);
            while (pm.find()) {
                params.add(new String[]{pm.group(1).trim(), unescape(pm.group(2))});
            }
            String id = null;
            Matcher idm = ID.matcher(inner);
            if (idm.find()) id = idm.group(1);
            out.add(new Call(name, id, params));
        }
        return out;
    }

    /** 把 OpenAI 的 tool_calls 数组拼出来 */
    public static JSONArray toOpenAiToolCalls(List<Call> calls, String model) {
        JSONArray arr = new JSONArray();
        int i = 0;
        for (Call c : calls) {
            try {
                JSONObject fn = new JSONObject();
                fn.put("name", c.name);
                fn.put("arguments", c.argumentsJson());
                JSONObject tc = new JSONObject();
                tc.put("id", c.id != null && !c.id.isEmpty() ? c.id : ("call_" + (i + 1)));
                tc.put("type", "function");
                tc.put("function", fn);
                arr.put(tc);
            } catch (Throwable ignored) {
            }
            i++;
        }
        return arr;
    }

    /** XML 里常见的手写转义 */
    private static String unescape(String s) {
        if (s == null) return "";
        return s.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    /**
     * 把「工具执行结果」拼成给引擎看的文本。
     * twoyi 回传时是 OpenAI 的 role=tool 消息，这里转成引擎能读的形式。
     */
    public static String formatToolResults(String toolName, String content) {
        String c = content == null ? "" : content.trim();
        if (c.length() > 4000) c = c.substring(0, 4000) + "…(截断)";
        return "<tool_result tool=\"" + toolName + "\">\n" + c + "\n</tool_result>";
    }
}
