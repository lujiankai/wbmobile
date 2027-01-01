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
 *
 * v2 起：钩子只向本机网关发送必要元数据（会话、工具、调用编号、是否为 WB_PLAN 计划卡、
 * 执行结果状态），不转发文件正文或整份工具参数；输入完好解析不了或过大时明确拒绝。
 * ensure() 安装后会回读校验脚本内容与 settings 中的钩子条目，全部核实才返回 true。
 */
final class PlanHooks {
    private PlanHooks() {}

    static final String SCRIPT_NAME = "wb-plan-gate.mjs";
    static final String MARKER = "wb-plan-gate.mjs";
    static final String VERSION = "plan-hook-v4";
    private static final Object ENSURE_LOCK = new Object();
    /** 输入上限：超过后明确拒绝，避免截断造成误判；常见工具参数远小于此值。 */
    static final int MAX_HOOK_INPUT = 8 * 1024 * 1024;

    /** 钩子脚本：只提取有上限的元数据转发给本机 /_plan_gate，按决定输出引擎协议。 */
    static final String HOOK_JS = String.join("\n",
            "// WorkBuddy 手机版 PreToolUse 计划确认钩子 plan-hook-v4（App 生成，勿手改）",
            "'use strict';",
            "import http from 'node:http';",
            "const MAX_INPUT = 8 * 1024 * 1024;",
            "const POST = process.argv[2] === '--post';",
            "function deny(reason) {",
            "  process.stdout.write(JSON.stringify({ hookSpecificOutput: { hookEventName: 'PreToolUse',",
            "    permissionDecision: 'deny', permissionDecisionReason: String(reason || '计划尚未确认，已阻止执行。') } }));",
            "  process.exit(0);",
            "}",
            "let raw = '', bytes = 0;",
            "let overflow = false;",
            "process.stdin.setEncoding('utf8');",
            "process.stdin.on('data', d => {",
            "  if (overflow) return;",
            "  bytes += Buffer.byteLength(d, 'utf8'); if (bytes > MAX_INPUT) { overflow = true; raw = ''; return; }",
            "  raw += d;",
            "});",
            "process.stdin.on('end', () => {",
            "  if (overflow) return deny('工具输入超过 8 MB，计划确认无法完整校验，已阻止执行。请拆分任务或缩小单次输入后重试。');",
            "  let input;",
            "  try { input = JSON.parse(raw || '{}'); } catch (e) { return deny('计划确认钩子无法完整解析工具输入（可能被截断或不是有效 JSON），已阻止执行。请缩小单次输入后重试。'); }",
            "  const tool = String(input.tool_name || input.toolName || '');",
            "  const session = String(input.session_id || input.sessionId || '');",
            "  const callId = String(input.call_id || input.tool_use_id || input.toolCallId || '');",
            "  if (POST) {",
            "    const tr = (input.tool_response && typeof input.tool_response === 'object') ? input.tool_response : {};",
            "    const event = input.hook_event_name === 'PostToolUseFailure' ? 'PostToolUseFailure' : 'PostToolUse';",
            "    if (input.is_interrupt) { process.stdout.write('{}'); return; }",
            "    const failed = event === 'PostToolUseFailure' || !!(tr.is_error || tr.isError || tr.error || tr.status === 'failed' || tr.failed === true);",
            "    const token = process.env.WB_PRIV_TOKEN || '';",
            "    const port = parseInt(process.env.WB_PRIV_PORT || '0', 10);",
            "    if (!token || !port) { process.stdout.write('{}'); process.exit(0); }",
            "    // Classify locally. Do not send raw stderr, command lines, filenames or error text.",
            "    const err = [tr.code, tr.error?.code, tr.message, tr.error?.message, tr.error, input.tool_error_code,",
            "      input.error?.message, input.error, tr.stderr, typeof input.tool_response === 'string' ? input.tool_response : '']",
            "      .filter(v => typeof v === 'string').map(v => v.slice(0,1024)).join(' ');",
            "    const category = !failed ? '' : /ENOSPC|no space left|空间不足/i.test(err) ? 'space' :",
            "      /EACCES|EPERM|permission denied|权限不足|拒绝访问/i.test(err) ? 'permission' :",
            "      /ENOENT|command not found|no such file|cannot find the (file|path)|找不到文件/i.test(err) ? 'missing' :",
            "      /timed? ?out|timeout|超时/i.test(err) ? 'timeout' :",
            "      /ECONN|ENETUNREACH|ENOTFOUND|EAI_AGAIN|unknownhostexception|network is unreachable/i.test(err) ? 'network' :",
            "      /outofmemory|out of memory|heap space|内存不足/i.test(err) ? 'memory' :",
            "      /could not resolve all|could not resolve .*:|dependency resolution|version solving failed/i.test(err) ? 'dependency' :",
            "      /compilation failed|compile error|syntaxerror|cannot find symbol|unresolved reference|编译错误/i.test(err) ? 'compile' :",
            "      /build failed|execution failed for task|构建失败/i.test(err) ? 'build' : /not found/i.test(err) ? 'missing' : 'other';",
            "    const code = err.match(/\\b(?:EACCES|EPERM|ENOENT|ENOSPC|EAI_AGAIN|ETIMEDOUT|ECONNRESET|ECONNREFUSED|TS[0-9]{3,6}|CS[0-9]{3,6})\\b/i)?.[0]?.toUpperCase() || '';",
            "    const exit = tr.exitCode ?? tr.exit_code ?? err.match(/exit (?:code|status)[: =]+(-?\\d{1,5})/i)?.[1];",
            "    const diagnostic = code || (Number.isInteger(Number(exit)) && Number(exit) !== 0 ? 'exit ' + Number(exit) : '');",
            "    const pb = Buffer.from(JSON.stringify({ event: 'tool_result', session_id: session, tool_name: tool, call_id: callId, failed: failed, category, diagnostic }), 'utf8');",
            "    let pdone = false;",
            "    const pfinish = fn => { if (pdone) return; pdone = true; fn(); };",
            "    const preq = http.request({ host: '127.0.0.1', port, path: '/_plan_gate', method: 'POST', timeout: 8000,",
            "      headers: { 'x-wb-token': token, 'content-type': 'application/json', 'content-length': pb.length } }, res => {",
            "      const pc = [];",
            "      res.on('data', d => pc.push(d));",
            "      res.on('end', () => pfinish(() => {",
            "        let r = {};",
            "        try { r = JSON.parse(Buffer.concat(pc).toString('utf8')); } catch (e) { r = {}; }",
            "        if (res.statusCode === 200 && r && typeof r.note === 'string' && r.note.length > 0) {",
            "          process.stdout.write(JSON.stringify({ hookSpecificOutput: { hookEventName: event, additionalContext: r.note } }));",
            "        } else { process.stdout.write('{}'); }",
            "        process.exit(0);",
            "      }));",
            "      res.on('error', () => pfinish(() => { process.stdout.write('{}'); process.exit(0); }));",
            "    });",
            "    preq.on('timeout', () => { try { preq.destroy(); } catch (e) {} pfinish(() => { process.stdout.write('{}'); process.exit(0); }); });",
            "    preq.on('error', () => pfinish(() => { process.stdout.write('{}'); process.exit(0); }));",
            "    preq.end(pb);",
            "    return;",
            "  }",
            "  const ti = (input.tool_input && typeof input.tool_input === 'object') ? input.tool_input : {};",
            "  let plan = false;",
            "  if (tool === 'AskUserQuestion') {",
            "    const qs = Array.isArray(ti.questions) ? ti.questions : [];",
            "    plan = qs.some(q => q && String(q.header || '').trim() === 'WB_PLAN');",
            "    if (plan && (qs.length !== 1 || !String(qs[0].question || '').trim())) return deny('计划卡只允许一个带正文的 WB_PLAN 问题，请单独提交。');",
            "  }",
            "  const token = process.env.WB_PRIV_TOKEN || '';",
            "  const port = parseInt(process.env.WB_PRIV_PORT || '0', 10);",
            "  if (!token || !port) return deny('计划确认网关不可用（缺少本地凭证），已阻止执行。请告知用户重启应用后重试。');",
            "  const body = Buffer.from(JSON.stringify({",
            "    session_id: session,",
            "    tool_name: tool,",
            "    call_id: callId,",
            "    path: ['Read','LS','Glob','Grep'].includes(tool) &&",
            "      !(tool === 'Glob' && (String(ti.pattern || '').startsWith('/') || String(ti.pattern || '').includes('..')))",
            "      ? String(tool === 'Read' ? ti.file_path || ti.path || '' : ti.path || '').slice(0,4097) : '',",
            "    plan: plan",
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

    static String postHookCommand(String nodePath, String scriptPath) {
        return shellQuote(nodePath) + " " + shellQuote(scriptPath) + " '--post'";
    }

    /** 在 settings JSON 里合并本钩子（PreToolUse + PostToolUse + PostToolUseFailure）；保留其它字段与其它 hooks。 */
    static JSONObject mergeSettings(JSONObject root, String command) throws Exception {
        JSONObject out = mergeHookEvent(root, "PreToolUse", command, null);
        out = mergeHookEvent(out, "PostToolUse", command, " '--post'");
        return mergeHookEvent(out, "PostToolUseFailure", command, " '--post'");
    }

    private static JSONObject mergeHookEvent(JSONObject root, String event, String command, String argSuffix)
            throws Exception {
        JSONObject out = root == null ? new JSONObject() : new JSONObject(root.toString());
        JSONObject hooks = out.optJSONObject("hooks");
        if (hooks == null) {
            if (out.has("hooks")) throw new IllegalArgumentException("hooks 格式无效");
            hooks = new JSONObject();
            out.put("hooks", hooks);
        }
        JSONArray pre = hooks.optJSONArray(event);
        if (pre == null) {
            if (hooks.has(event)) throw new IllegalArgumentException("钩子列表格式无效");
            pre = new JSONArray();
            hooks.put(event, pre);
        }
        JSONArray kept = new JSONArray();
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
                // 整条都是我们的：丢弃后由下面重新追加当前版本
            } else if (ours) {
                // 同一条目里混有其它钩子时只剔除我们这条，保留用户配置。
                JSONArray rest = new JSONArray();
                for (int j = 0; j < list.length(); j++) {
                    JSONObject h = list.optJSONObject(j);
                    if (h != null && h.optString("command", "").contains(MARKER)) continue;
                    rest.put(list.opt(j));
                }
                JSONObject copy = new JSONObject(group.toString()).put("hooks", rest);
                kept.put(copy);
            } else {
                kept.put(group);
            }
        }
        String cmd = argSuffix == null ? command : command + argSuffix;
        JSONObject h = new JSONObject().put("type", "command").put("command", cmd).put("timeout", 20);
        JSONObject entry = new JSONObject().put("matcher", ".*").put("hooks", new JSONArray().put(h));
        kept.put(entry);
        hooks.put(event, kept);
        return out;
    }

    private static boolean hasOtherHooks(JSONArray list) {
        for (int j = 0; j < list.length(); j++) {
            JSONObject h = list.optJSONObject(j);
            if (h == null || !h.optString("command", "").contains(MARKER)) return true;
        }
        return false;
    }

    /** settings JSON 中是否已经包含指向当前脚本的钩子命令。 */
    static boolean hasOurHook(JSONObject root, String command) {
        if (root == null || command == null) return false;
        return hasHookCommand(root, "PreToolUse", command)
                && hasHookCommand(root, "PostToolUse", command + " '--post'")
                && hasHookCommand(root, "PostToolUseFailure", command + " '--post'");
    }

    private static boolean hasHookCommand(JSONObject root, String event, String command) {
        JSONObject hooks = root.optJSONObject("hooks");
        JSONArray pre = hooks == null ? null : hooks.optJSONArray(event);
        if (pre == null) return false;
        for (int i = 0; i < pre.length(); i++) {
            JSONObject group = pre.optJSONObject(i);
            JSONArray list = group == null ? null : group.optJSONArray("hooks");
            if (list == null) continue;
            for (int j = 0; j < list.length(); j++) {
                JSONObject h = list.optJSONObject(j);
                if (h != null && command.equals(h.optString("command", ""))) return true;
            }
        }
        return false;
    }

    /**
     * 写脚本 + 合并设置 + 回读校验。只有脚本内容与 settings 钩子条目都核实存在才返回 true；
     * 失败返回 false，调用方必须将计划保护标记为未就绪并提示重试，不能当作已保护。
     */
    static boolean ensure(Context context, File home, File nodeBinary) {
        synchronized (ENSURE_LOCK) {
            try {
                if (home == null || nodeBinary == null || !nodeBinary.isFile()) return false;
                File dir = new File(home, ".codebuddy");
                if (!dir.isDirectory() && !dir.mkdirs()) return false;
                File script = new File(dir, SCRIPT_NAME);
                String current = script.isFile() ? readText(script) : null;
                if (!HOOK_JS.equals(current)) {
                    if (!writeVerified(script, new File(dir, SCRIPT_NAME + ".tmp"), HOOK_JS)) return false;
                }
                String check = readText(script);
                if (!HOOK_JS.equals(check)) return false;

                File settings = new File(dir, "settings.json");
                String raw = settings.isFile() ? readText(settings) : "";
                if (raw == null) return false;
                JSONObject root;
                if (raw == null || raw.trim().isEmpty()) {
                    root = new JSONObject();
                } else {
                    try {
                        root = new JSONObject(raw.trim());
                    } catch (Exception bad) {
                        // 用户配置损坏时不覆盖，留给引擎自行报告；保护标记为未就绪。
                        return false;
                    }
                }
                String command = hookCommand(nodeBinary.getAbsolutePath(), script.getAbsolutePath());
                if (root.optBoolean("disableAllHooks") || root.optBoolean("allowManagedHooksOnly")) return false;
                JSONObject merged = mergeSettings(root, command);
                String text;
                try {
                    text = merged.toString(2);
                } catch (Exception e) {
                    return false;
                }
                if (raw == null || !raw.trim().equals(text)) {
                    if (!writeVerified(settings, new File(dir, "settings.json.wb-plan.tmp"), text)) return false;
                }
                String back = readText(settings);
                if (back == null) return false;
                try {
                    JSONObject parsed = new JSONObject(back.trim());
                    return hasOurHook(parsed, command);
                } catch (Exception bad) {
                    return false;
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    /** 写入后回读核验；rename 失败时回退到直接写（Windows 覆盖已存在文件时 renameTo 会失败）。 */
    private static boolean writeVerified(File target, File tmp, String content) {
        byte[] data = content.getBytes(StandardCharsets.UTF_8);
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
                out.flush();
            }
            if (!readText(tmp).equals(content)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return false;
            }
            java.nio.file.Files.move(tmp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            return content.equals(readText(target));
        } catch (Throwable t) {
            try {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            } catch (Throwable ignored) {
            }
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
