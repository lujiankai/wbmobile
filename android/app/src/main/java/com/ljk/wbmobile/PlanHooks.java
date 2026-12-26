package com.ljk.wbmobile;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 把 PreToolUse 计划确认钩子安装进引擎的用户 settings.json。
 *
 * 引擎（codebuddy-lite-wb.mjs）在每次内置工具 / MCP 工具执行前读取用户设置里的
 * hooks.PreToolUse；命令钩子读 stdin JSON、按 stdout JSON 决定放行或拒绝。
 * 这里只合并自己那一条（以 wb-plan-gate.mjs 标识），不覆盖用户的其它 hooks / 设置。
 */
final class PlanHooks {
    private PlanHooks() {}

    static final String SCRIPT_NAME = "wb-plan-gate.mjs";
    static final String MARKER = "wb-plan-gate.mjs";

    /** 钩子脚本：把引擎给的 PreToolUse 输入转发给本机 /_plan_gate，按决定输出引擎协议。 */
    static final String HOOK_JS = String.join("\n",
            "// WorkBuddy 手机版 PreToolUse 计划确认钩子（App 生成，勿手改）",
            "'use strict';",
            "import http from 'node:http';",
            "function deny(reason) {",
            "  process.stdout.write(JSON.stringify({ hookSpecificOutput: { hookEventName: 'PreToolUse',",
            "    permissionDecision: 'deny', permissionDecisionReason: String(reason || '计划尚未确认，已阻止执行。') } }));",
            "  process.exit(0);",
            "}",
            "let raw = '';",
            "process.stdin.setEncoding('utf8');",
            "process.stdin.on('data', d => { raw += d; if (raw.length > 524288) raw = raw.slice(0, 524288); });",
            "process.stdin.on('end', () => {",
            "  let input = {};",
            "  try { input = JSON.parse(raw || '{}'); } catch (e) { return deny('计划确认钩子无法解析输入，已阻止执行。'); }",
            "  const token = process.env.WB_PRIV_TOKEN || '';",
            "  const port = parseInt(process.env.WB_PRIV_PORT || '0', 10);",
            "  if (!token || !port) return deny('计划确认网关不可用（缺少本地凭证），已阻止执行。请告知用户重启应用后重试。');",
            "  const body = Buffer.from(JSON.stringify({",
            "    session_id: input.session_id || input.sessionId || '',",
            "    tool_name: input.tool_name || input.toolName || '',",
            "    call_id: input.call_id || input.tool_use_id || '',",
            "    tool_input: input.tool_input || {}",
            "  }), 'utf8');",
            "  let done = false;",
            "  const finish = fn => { if (done) return; done = true; fn(); };",
            "  const req = http.request({ host: '127.0.0.1', port, path: '/_plan_gate', method: 'POST', timeout: 12000,",
            "    headers: { 'x-wb-token': token, 'content-type': 'application/json', 'content-length': body.length } }, res => {",
            "    const chunks = [];",
            "    res.on('data', d => chunks.push(d));",
            "    res.on('end', () => finish(() => {",
            "      let r = {};",
            "      try { r = JSON.parse(Buffer.concat(chunks).toString('utf8')); } catch (e) { r = {}; }",
            "      if (res.statusCode === 200 && r && r.allow === true) { process.stdout.write('{}'); process.exit(0); }",
            "      deny((r && r.reason) || '计划尚未确认，已阻止执行。');",
            "    }));",
            "    res.on('error', () => finish(() => deny('计划确认网关响应异常，已阻止执行。')));",
            "  });",
            "  req.on('timeout', () => { try { req.destroy(); } catch (e) {} finish(() => deny('计划确认网关超时，已阻止执行。')); });",
            "  req.on('error', e => finish(() => deny('计划确认网关不可达，已阻止执行：' + e.message)));",
            "  req.end(body);",
            "});");

    static String shellQuote(String s) {
        return "'" + (s == null ? "" : s.replace("'", "'\"'\"'")) + "'";
    }

    static String hookCommand(String nodePath, String scriptPath) {
        return shellQuote(nodePath) + " " + shellQuote(scriptPath);
    }

    /** 在 settings JSON 里合并本钩子；返回是否有改动。会保留其它字段与其它 hooks。 */
    static JSONObject mergeSettings(JSONObject root, String command) throws Exception {
        JSONObject out = root == null ? new JSONObject() : new JSONObject(root.toString());
        JSONObject hooks = out.optJSONObject("hooks");
        if (hooks == null) {
            hooks = new JSONObject();
            out.put("hooks", hooks);
        }
        JSONArray pre = hooks.optJSONArray("PreToolUse");
        if (pre == null) {
            pre = new JSONArray();
            hooks.put("PreToolUse", pre);
        }
        JSONArray kept = new JSONArray();
        boolean removed = false;
        for (int i = 0; i < pre.length(); i++) {
            JSONObject group = pre.optJSONObject(i);
            if (group == null) {
                kept.put(pre.opt(i));
                continue;
            }
            JSONArray list = group.optJSONArray("hooks");
            if (list == null) {
                kept.put(group);
                continue;
            }
            boolean ours = false;
            for (int j = 0; j < list.length(); j++) {
                JSONObject h = list.optJSONObject(j);
                if (h != null && h.optString("command", "").contains(MARKER)) {
                    ours = true;
                    break;
                }
            }
            if (ours && !hasOtherHooks(list)) {
                removed = true;
            } else if (ours) {
                // 同一条目里混有其它钩子时只剔除我们这条，保留用户配置。
                JSONArray rest = new JSONArray();
                for (int j = 0; j < list.length(); j++) {
                    JSONObject h = list.optJSONObject(j);
                    if (h != null && h.optString("command", "").contains(MARKER)) {
                        removed = true;
                        continue;
                    }
                    rest.put(list.opt(j));
                }
                JSONObject copy = new JSONObject(group.toString()).put("hooks", rest);
                kept.put(copy);
            } else {
                kept.put(group);
            }
        }
        JSONObject h = new JSONObject().put("type", "command").put("command", command).put("timeout", 20);
        JSONObject entry = new JSONObject().put("matcher", ".*").put("hooks", new JSONArray().put(h));
        kept.put(entry);
        hooks.put("PreToolUse", kept);
        return out;
    }

    private static boolean hasOtherHooks(JSONArray list) {
        for (int j = 0; j < list.length(); j++) {
            JSONObject h = list.optJSONObject(j);
            if (h == null || !h.optString("command", "").contains(MARKER)) return true;
        }
        return false;
    }

    /** 写脚本 + 合并设置。失败返回 false（不影响主流程；只是这次没有强拦截）。 */
    static boolean ensure(Context context, File home, File nodeBinary) {
        try {
            if (home == null || nodeBinary == null) return false;
            File dir = new File(home, ".codebuddy");
            if (!dir.isDirectory() && !dir.mkdirs()) return false;
            File script = new File(dir, SCRIPT_NAME);
            if (!writeIfChanged(script, HOOK_JS)) {
                // writeIfChanged false 可能是无需写入或写入失败；继续检查设置。
            }
            if (!script.isFile()) return false;
            File settings = new File(dir, "settings.json");
            String raw = settings.isFile() ? readText(settings) : "";
            JSONObject root;
            if (raw == null || raw.trim().isEmpty()) {
                root = new JSONObject();
            } else {
                try {
                    root = new JSONObject(raw.trim());
                } catch (Exception bad) {
                    // 用户配置损坏时不覆盖，留给引擎自行报告。
                    return false;
                }
            }
            String command = hookCommand(nodeBinary.getAbsolutePath(), script.getAbsolutePath());
            JSONObject merged = mergeSettings(root, command);
            String text = merged.toString(2);
            if (raw != null && raw.trim().equals(text)) return true;
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            File tmp = new File(dir, "settings.json.wb-plan.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
                out.flush();
            }
            if (!tmp.renameTo(settings)) {
                try (FileOutputStream out = new FileOutputStream(settings)) {
                    out.write(data);
                    out.flush();
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean writeIfChanged(File file, String content) {
        try {
            if (file.isFile()) {
                String cur = readText(file);
                if (content.equals(cur)) return true;
            }
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String readText(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }
}
