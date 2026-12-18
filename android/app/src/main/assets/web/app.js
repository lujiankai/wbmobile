'use strict';

// 口令由原生界面按需签发，仅在当前页面内存中保存。
let webKey = '';
async function gatewayFetch(path, options = {}) {
  const url = new URL(path, location.origin);
  if (url.origin !== location.origin) throw new Error('拒绝跨站网关请求');
  if (!webKey) throw new Error('需要控制台口令');
  const headers = new Headers(options.headers);
  headers.set('X-WB-Token', webKey);
  const res = await fetch(url, {...options, headers, cache: 'no-store', redirect: 'error', mode: 'same-origin'});
  if (res.status === 401 && res.headers.get('X-WB-Denied') === '1') {
    webKey = '';
    showWebAccess('口令无效或已过期，请重新连接');
    throw new Error('控制台未授权');
  }
  return res;
}


/* ============================================================
   会话走引擎的 REST 接口，聊天走 ACP（JSON-RPC + SSE）。
   必须走 ACP 而不是 /api/v1/runs：模型、思考深度、权限模式都是
   「会话级配置」，只有 ACP 能改，/runs 每次都是默认的 auto 模型。
   ============================================================ */

const CWD_SERVER = '/opt/wb-engine';   // 连云端引擎时的工作目录
const CWD_PHONE = '/sdcard';           // 连手机内引擎时的工作目录
let S_HOST = '';                       // 当前连接的服务端地址，boot 时从 /_cfg 填

/**
 * 引擎工作目录。会话是按 cwd 分组的，换了目录就等于换了另一批会话，
 * 所以这里必须跟「连的是谁」一起决定，不能写死。
 * 连 127.0.0.1 = 引擎跑在手机里，工作目录就是手机存储；
 * 连远端 = 引擎在服务器上，工作目录是它自己的安装目录。
 */
function cwd() {
  if (S.prefs && S.prefs.cwd) return S.prefs.cwd;
  const h = String(S_HOST).trim();
  return /^(127\.0\.0\.1|localhost|\[::1\])(:\d+)?$/i.test(h) ? CWD_PHONE : CWD_SERVER;
}
const LS_CFG = 'wb.cfgopts.v1';        // 缓存的配置项（模型清单），用于秒开弹层
const LS_PREF = 'wb.prefs.v1';         // 用户选的模型/思考深度/权限模式

const S = {
  sessions: [],
  sid: null,          // 当前会话 id（REST 里的那个）
  attached: false,    // 该会话是否已挂到当前 ACP 连接上（挂上才能续聊）
  attachedId: null,
  cid: null,          // ACP connectionId
  cfgOpts: [],
  streaming: false,
  reqId: 1,
  autoScroll: true,
  msgs: [],
  title: '新对话',
  lastToolCallId: null,
  prefs: {},
  curAcp: null,       // 正在跑的长请求（session/prompt）的 AbortController
  userStopped: false, // 这一轮是用户主动停的，别当成网络错误
  stalled: false,     // 看门狗判定连接僵死、自动断开
  pendingTools: 0,    // 还没跑完的工具数：看门狗据此放宽超时
  attach: [],         // 待发送的附件
  pickSkills: [],     // 「/」里选中的技能（只对这一条消息生效）
  needNewSession: false, // 上一轮被强行掐断，引擎侧会话可能已坏，下次换新的
};

const $ = (id) => document.getElementById(id);

/* ============ 基础工具 ============ */
const esc = (s) =>
  String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');

function fmtTime(ts) {
  const d = new Date(ts);
  const now = new Date();
  const hm = `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
  if (d.toDateString() === now.toDateString()) return hm;
  if (d.toDateString() === new Date(now.getTime() - 864e5).toDateString()) return '昨天 ' + hm;
  return `${d.getMonth() + 1}月${d.getDate()}日`;
}

/* ---------- 极简 Markdown ---------- */
function md(src) {
  const blocks = [];
  let text = esc(src).replace(/```(\w*)\n?([\s\S]*?)```/g, (_, lang, code) => {
    blocks.push(`<div class="cb"><button class="cb-copy" type="button">复制</button><pre><code>${code.replace(/\n$/, '')}</code></pre></div>`);
    return `\u0000B${blocks.length - 1}\u0000`;
  });

  text = text.replace(/`([^`\n]+)`/g, '<code>$1</code>');
  text = text.replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>');
  text = text.replace(/(^|[\s(])\*([^*\n]+)\*/g, '$1<em>$2</em>');
  text = text.replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank" rel="noopener">$1</a>');

  const lines = text.split('\n');
  const out = [];
  let list = null;
  const closeList = () => {
    if (list) {
      out.push(`</${list}>`);
      list = null;
    }
  };

  for (const raw of lines) {
    const line = raw.trimEnd();
    if (/^\u0000B\d+\u0000$/.test(line.trim())) {
      closeList();
      out.push(line.trim());
      continue;
    }
    let m;
    if ((m = line.match(/^(#{1,3})\s+(.*)$/))) {
      closeList();
      const lv = Math.min(m[1].length + 1, 4);
      out.push(`<h${lv}>${m[2]}</h${lv}>`);
    } else if ((m = line.match(/^\s*[-*+]\s+(.*)$/))) {
      if (list !== 'ul') {
        closeList();
        out.push('<ul>');
        list = 'ul';
      }
      out.push(`<li>${m[1]}</li>`);
    } else if ((m = line.match(/^\s*\d+[.)]\s+(.*)$/))) {
      if (list !== 'ol') {
        closeList();
        out.push('<ol>');
        list = 'ol';
      }
      out.push(`<li>${m[1]}</li>`);
    } else if ((m = line.match(/^&gt;\s?(.*)$/))) {
      closeList();
      out.push(`<blockquote>${m[1]}</blockquote>`);
    } else if (line.trim() === '') {
      closeList();
    } else {
      closeList();
      out.push(`<p>${line}</p>`);
    }
  }
  closeList();

  return out.join('').replace(/\u0000B(\d+)\u0000/g, (_, i) => blocks[+i]);
}

/* ---------- 一键复制 ----------
 * WebView 里页面是 file:// 加载的，不是 secure context，navigator.clipboard
 * 基本拿不到。所以主路径是 textarea + execCommand 的老办法（必须在用户手势
 * 的同一个调用栈里执行，否则会被拒），Clipboard API 只当锦上添花。 */
function legacyCopy(t) {
  const ta = document.createElement('textarea');
  ta.value = t;
  ta.setAttribute('readonly', '');
  ta.style.cssText = 'position:fixed;top:0;left:0;width:1px;height:1px;padding:0;border:0;opacity:0;';
  document.body.appendChild(ta);
  ta.focus();
  ta.select();
  ta.setSelectionRange(0, t.length);
  let ok = false;
  try {
    ok = document.execCommand('copy');
  } catch (e) {
    ok = false;
  }
  ta.blur();
  ta.remove();
  return ok;
}

function copyText(t) {
  const s = String(t == null ? '' : t);
  if (!s) return Promise.resolve(false);
  if (navigator.clipboard && window.isSecureContext) {
    return navigator.clipboard.writeText(s).then(() => true, () => legacyCopy(s));
  }
  return Promise.resolve(legacyCopy(s));
}

/* 按钮点完给个短反馈。流式渲染会重建代码块按钮，所以状态挂在元素上、
 * 被重建就自然丢失，不用额外清理。 */
function flashCopied(btn) {
  if (!btn) return;
  if (!btn._label) btn._label = btn.textContent;
  btn.textContent = '已复制';
  btn.classList.add('ok');
  clearTimeout(btn._timer);
  btn._timer = setTimeout(() => {
    btn.textContent = btn._label;
    btn.classList.remove('ok');
  }, 1200);
}

function bindCopyButtons() {
  document.addEventListener('click', (ev) => {
    const btn = ev.target && ev.target.closest && ev.target.closest('.cb-copy');
    if (!btn) return;
    ev.preventDefault();
    ev.stopPropagation();
    const blk = btn.closest('.cb');
    const code = blk && blk.querySelector('code');
    const txt = code ? code.textContent : '';
    if (!txt) return;
    // 同步复制，保证还在用户手势的调用栈里；失败再退回异步 API
    if (legacyCopy(txt)) {
      flashCopied(btn);
      return;
    }
    copyText(txt).then((ok) => {
      if (ok) flashCopied(btn);
      else toast('复制失败，长按手动选择');
    });
  }, true);
}

/* ============ 偏好持久化 ============ */
function loadPrefs() {
  try {
    S.prefs = JSON.parse(localStorage.getItem(LS_PREF) || '{}') || {};
  } catch {
    S.prefs = {};
  }
  // 默认「智能判断」：安全操作自动放行，危险操作才拦。
  // 每次工具调用都弹一次确认在手机上太碎了（用户 2026-10-29 拍板）。
  if (!S.prefs.mode) S.prefs.mode = 'auto';
}
function savePrefs() {
  try {
    localStorage.setItem(LS_PREF, JSON.stringify(S.prefs));
  } catch {}
}
function cachedCfgs() {
  try {
    const v = JSON.parse(localStorage.getItem(LS_CFG) || '[]');
    return Array.isArray(v) ? v : [];
  } catch {
    return [];
  }
}

/* ============================================================
   ACP 客户端
   ============================================================ */
async function acpConnect() {
  if (S.cid) return;
  const r = await gatewayFetch('/api/v1/acp/connect', { method: 'POST' });
  if (!r.ok) throw new Error('无法建立 ACP 连接');
  const j = await r.json();
  if (!j.connectionId) throw new Error('ACP 连接缺少 connectionId');
  S.cid = j.connectionId;
  await acp('initialize', {
    protocolVersion: 1,
    clientInfo: { name: 'WBMobile', version: '1.0' },
    // 声明「本客户端会弹窗收集 AskUserQuestion 答案」。
    // 注意：真正起作用的不是这里，而是收到 interruptionRequest 后主动调
    // `_codebuddy.ai/resolveInterruption` 回答案 —— 引擎从来不发
    // `_codebuddy.ai/question`（那套已被 ACP 的 interruption 机制取代）。
    // elicitation.form 一并声明，兼容将来走表单征询的版本。
    clientCapabilities: {
      elicitation: { form: true },
      _meta: { 'codebuddy.ai': { question: true } },
    },
  });
}

/**
 * 发一个 JSON-RPC 请求，边读 SSE 边回调会话更新。
 * 返回 JSON-RPC 的 result（出错则抛异常）。
 */
async function acp(method, params, onUpdate) {
  const reqId = ++S.reqId;
  const headers = {
    'Content-Type': 'application/json',
    Accept: 'application/json, text/event-stream',
  };
  if (S.cid) headers['acp-connection-id'] = S.cid;

  // 长任务必须能被中止：以前这个地方没有 signal，一旦引擎不关流，
  // send() 的 finally 永远不执行，S.streaming 就永久停在 true，
  // 界面表现为「停止键点了没反应、换不了会话」。
  const ctl = new AbortController();
  if (method === 'session/prompt') S.curAcp = ctl;

  // 看门狗只解决一件事：本地这条流可能已经死了，别让 S.streaming 永远停在 true。
  // 它**没有权力取消引擎侧的任务**。教训是血的：
  //   用户在后台刷了几分钟手机，回前台第一拍看到"两分钟没数据"，就替他发了
  //   session/cancel，引擎把这轮标成 Interrupted by user；可已经 fork 出去的
  //   工具进程不理会取消，照样跑完 —— 于是"提示中断了但任务还在跑"，
  //   下一条消息又被 needNewSession 顶到新会话里。
  // 现在的三段式：
  //   1) 后台一律不判 —— 系统会冻结 JS，后台那段时间根本不算"无数据"；
  //   2) 超时先探活 —— 引擎还活着就只是慢（长思考/长工具），继续等，绝不取消；
  //   3) 引擎真的不可达才断开本地流，随后重连并把原会话挂回去。
  const IDLE_MS = 120000;
  const TOOL_IDLE_MS = 1800000;
  streamSeenAt = Date.now();
  let wd = 0;

  const onIdleTick = () => {
    if (document.visibilityState === 'hidden') return;
    const limit = S.pendingTools > 0 ? TOOL_IDLE_MS : IDLE_MS;
    if (Date.now() - streamSeenAt < limit) return;
    clearInterval(wd);
    void onStreamStalled();
  };

  async function onStreamStalled() {
    if (await engineHealthy()) {
      streamSeenAt = Date.now();
      diag('prompt 流长时间无输出，但引擎仍在运行，继续等待（不中断）');
      wd = setInterval(onIdleTick, 5000);
      return;
    }
    S.stalled = true;
    diag('prompt 流无数据且引擎不可达，断开本地流，稍后重挂原会话');
    try {
      ctl.abort();
    } catch {}
  }

  if (method === 'session/prompt') wd = setInterval(onIdleTick, 5000);

  let reader = null;
  try {
    const res = await gatewayFetch('/api/v1/acp', {
      method: 'POST',
      headers,
      body: JSON.stringify({ jsonrpc: '2.0', id: reqId, method, params }),
      signal: ctl.signal,
    });
    if (!res.ok) {
      // 引擎的 4xx/5xx 响应体里有 JSON-RPC 的 error.message，
      // 只抛 "HTTP 400" 等于把唯一的线索扔了（之前会话恢复失败就是这样查不出原因）
      let msg = 'HTTP ' + res.status;
      try {
        const raw = await res.text();
        const j = JSON.parse(raw);
        const m = (j.error && (j.error.message || j.error.data)) || j.message;
        if (m) msg = m + '（HTTP ' + res.status + '）';
      } catch {}
      throw new Error(msg);
    }

    // 非流式响应
    const ct = (res.headers.get('content-type') || '').toLowerCase();
    if (!/event-stream/.test(ct)) {
      const j = await res.json();
      if (j.error) throw new Error(j.error.message || '请求失败');
      return j.result || {};
    }

    reader = res.body.getReader();
    const dec = new TextDecoder();
    let buf = '';
    let result = null;
    let failed = null;

    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      streamSeenAt = Date.now();
      buf += dec.decode(value, { stream: true });

      let idx;
      while ((idx = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, idx).replace(/\r$/, '');
        buf = buf.slice(idx + 1);
        if (!line.startsWith('data:')) continue;

        const raw = line.slice(5).trim();
        if (!raw) continue;
        let obj;
        try {
          obj = JSON.parse(raw);
        } catch {
          continue;
        }

        if (obj.method === 'session/update' && obj.params) {
          if (onUpdate) onUpdate(obj.params.update, obj.params);
        } else if (obj.method === '_codebuddy.ai/question' && obj.id !== undefined) {
          // 引擎反向提问：AskUserQuestion 的答案通道
          onAskQuestion(obj);
        } else if (obj.method === 'session/request_permission' && obj.id !== undefined) {
          // 服务端反向发起的 JSON-RPC 请求：工具要权限，必须回一个同 id 的 result
          onPermissionRequest(obj);
        } else if (obj.id === reqId) {
          if (obj.error) failed = obj.error.message || '请求失败';
          else result = obj.result || {};
          // 短请求拿到自己的 result 就够了，不等引擎关流 ——
          // 每条挂住的流都会吃掉一个同源连接（HTTP/1.1 只有 6 条）。
          if (method !== 'session/prompt') break;
        }
      }
      if (method !== 'session/prompt' && (result !== null || failed)) break;
    }

    if (failed) throw new Error(failed);
    return result || {};
  } finally {
    if (wd) clearInterval(wd);
    if (S.curAcp === ctl) S.curAcp = null;
    // 不管正常结束还是被中止，都要把流关掉，否则连接会一直挂着
    try {
      if (reader) reader.cancel();
    } catch {}
  }
}

/**
 * 发一个 JSON-RPC **通知**（不带 id）。
 *
 * ACP 里 `session/cancel` 是通知不是请求 —— 带上 id 发会被服务端当请求处理，
 * 直接回 "Method not found: session/cancel"，于是取消从来没生效过，
 * 引擎会把这一轮跑到底。这是"点了停止但停不下来"的真正原因。
 */
async function acpNotify(method, params) {
  const headers = {
    'Content-Type': 'application/json',
    Accept: 'application/json, text/event-stream',
  };
  if (S.cid) headers['acp-connection-id'] = S.cid;
  const r = await gatewayFetch('/api/v1/acp', {
    method: 'POST',
    headers,
    body: JSON.stringify({ jsonrpc: '2.0', method, params }),
  });
  return r.status;
}

/** 请引擎取消当前这一轮（不阻塞，不关心结果） */
function askEngineCancel() {
  if (!S.sid) return;
  acpNotify('session/cancel', { sessionId: S.sid }).catch(() => {});
}

/**
 * 本地放弃当前这一轮：立刻让界面恢复可用，不等引擎回应。
 *
 * 关键：**先通知引擎取消，再断开本地流**。
 * 直接 abort 本地 fetch 会让服务端留下一个永远不会被消费的 prompt 队列项，
 * 之后这个会话再怎么发消息都石沉大海（服务端日志：No stream ID found for
 * request N, falling back to standalone SSE —— 回复生成了但送不到客户端）。
 */
function abortCurrent() {
  const c = S.curAcp;
  const mine = c;
  S.curAcp = null;
  S.userStopped = true;
  setBusy(false);
  askEngineCancel();
  if (!mine) return;
  // 给引擎 1.5 秒把自己的状态机收回 idle，之后本地流才真的断。
  // 立刻 abort 会把服务端流水线搞死，实测必现。
  S.needNewSession = true;
  setTimeout(() => {
    try {
      mine.abort();
    } catch {}
  }, 1500);
}

/**
 * 短命请求：拿到自己的 result 就主动断开流。
 * `acp()` 会一直读到流自然结束，用来回答案（resolveInterruption）会把
 * 一条同源连接长期占住，HTTP/1.1 只有 6 条，占多了整个界面就没反应。
 */
async function acpOnce(method, params, timeoutMs) {
  const reqId = ++S.reqId;
  const headers = {
    'Content-Type': 'application/json',
    Accept: 'application/json, text/event-stream',
  };
  if (S.cid) headers['acp-connection-id'] = S.cid;
  const ctl = new AbortController();
  const timer = setTimeout(() => ctl.abort(), timeoutMs || 8000);
  try {
    const res = await gatewayFetch('/api/v1/acp', {
      method: 'POST',
      headers,
      body: JSON.stringify({ jsonrpc: '2.0', id: reqId, method, params }),
      signal: ctl.signal,
    });
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const ct = (res.headers.get('content-type') || '').toLowerCase();
    if (!/event-stream/.test(ct)) {
      const j = await res.json();
      if (j.error) throw new Error(j.error.message || '请求失败');
      return j.result || {};
    }
    const reader = res.body.getReader();
    const dec = new TextDecoder();
    let buf = '';
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      buf += dec.decode(value, { stream: true });
      let i;
      while ((i = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, i).replace(/\r$/, '');
        buf = buf.slice(i + 1);
        if (!line.startsWith('data:')) continue;
        let o;
        try {
          o = JSON.parse(line.slice(5).trim());
        } catch {
          continue;
        }
        if (o.id !== reqId) continue;
        // 拿到了就撤，别等引擎关流
        try {
          reader.cancel();
        } catch {}
        if (o.error) throw new Error(o.error.message || '请求失败');
        return o.result || {};
      }
    }
    return {};
  } finally {
    clearTimeout(timer);
  }
}

/* ---------- 配置项（模型 / 思考 / 权限） ---------- */
function setConfigOptions(list) {
  if (!Array.isArray(list) || !list.length) return;
  S.cfgOpts = list;
  try {
    localStorage.setItem(LS_CFG, JSON.stringify(list));
  } catch {}
  renderModelLabel();
}

function optById(id) {
  return S.cfgOpts.find((o) => o.id === id) || cachedCfgs().find((o) => o.id === id) || null;
}

function currentValueOf(id) {
  // 本机用户选过的优先：没有会话时服务端缓存里的 currentValue 是旧的，
  // 拿它当准会让「点了没反应」。
  if (S.prefs[id]) return S.prefs[id];
  const o = optById(id);
  return (o && o.currentValue) || '';
}

/** 服务端当前值（不掺本地偏好），给 applyPrefs 判断是否需要下发用 */
function serverValueOf(id) {
  const o = S.cfgOpts.find((x) => x.id === id);
  return (o && o.currentValue) || '';
}

function renderModelLabel() {
  const o = optById('model');
  const cur = currentValueOf('model');
  let name = cur || 'Auto';
  if (o && Array.isArray(o.options)) {
    const hit = o.options.find((x) => x.value === cur);
    if (hit) name = hit.name || hit.value;
  }
  if (!o && S.prefs.model) name = S.prefs.model;
  const el = $('top-model');
  if (el) el.textContent = name;
}

/** 新建会话后把用户之前选的偏好写进去 */
async function applyPrefs() {
  for (const key of ['model', 'thought_level', 'mode']) {
    const want = S.prefs[key];
    if (!want) continue;
    if (serverValueOf(key) === want) continue;
    try {
      await acp('session/set_config_option', { sessionId: S.sid, configId: key, value: want });
    } catch {}
  }
}

/**
 * 把一个**已存在**的会话挂到当前 ACP 连接上。
 * 不挂的话 session/prompt 会在服务端另起一个新会话，
 * 表现就是「打开旧会话发消息，结果冒出一个新会话」。
 * 注意：文档里只写了 sessionId，实测 cwd 是必填，load 还要 mcpServers。
 * resume 只恢复运行态、不回放历史，优先用它；失败再退回 load。
 */
async function attachSession(id) {
  if (S.attached && S.attachedId === id) return;
  if (S.attachPromise && S.attachFor === id) return S.attachPromise;

  S.attachFor = id;
  S.attachPromise = (async () => {
    // 恢复会话也要走 ACP，必须先有连接。
    // 以前只有 ensureSession()（发送时）会 acpConnect，于是启动后第一次点开会话
    // 是在没有 acp-connection-id 的情况下发的，引擎直接 400（Missing ... header）。
    await acpConnect();
    let res = null;
    try {
      res = await acp('session/resume', { sessionId: id, cwd: cwd() });
    } catch {
      res = await acp('session/load', { sessionId: id, cwd: cwd(), mcpServers: [] });
    }
    if (res && Array.isArray(res.configOptions)) setConfigOptions(res.configOptions);
    S.attached = true;
    S.attachedId = id;
    await applyPrefs();
  })();

  try {
    await S.attachPromise;
  } finally {
    S.attachPromise = null;
    S.attachFor = null;
  }
}

/**
 * 流断了但引擎可能还在跑：重连 + 把原会话挂回去。
 * 关键是**不要**新建会话 —— 那会把用户正在跑的上下文丢掉，
 * 也正是"任务还在跑、对话却已经变成新会话"的根源。
 */
async function reattachSession(id) {
  if (!id) return;
  try {
    S.cid = null;
    S.attached = false;
    S.attachedId = null;
    await acpConnect();
    await attachSession(id);
    diag('已重新挂回原会话 ' + id);
    // 断线期间跑完的内容在引擎侧，拉一次历史补出来
    await openSession(id);
  } catch (e) {
    diag('重挂原会话失败：' + ((e && e.message) || e) + '，下次发送只能新建会话');
    S.needNewSession = true;
  }
}

async function ensureSession() {
  await acpConnect();
  if (S.sid) {
    await attachSession(S.sid);
    return S.sid;
  }
  const res = await acp(
    'session/new',
    { cwd: cwd(), mcpServers: [] },
    (u) => {
      if (u.sessionUpdate === 'config_option_update') setConfigOptions(u.configOptions);
    },
  );
  if (!res.sessionId) throw new Error('无法创建会话');
  S.sid = res.sessionId;
  S.attached = true;
  S.attachedId = res.sessionId;
  if (Array.isArray(res.configOptions)) setConfigOptions(res.configOptions);
  await applyPrefs();
  loadSessions();
  return S.sid;
}

async function setConfig(id, value) {
  S.prefs[id] = value;
  savePrefs();
  // 立刻把本地缓存里的当前值改掉，标签和勾选才能马上反映
  for (const o of S.cfgOpts) {
    if (o.id === id) o.currentValue = value;
  }
  try {
    localStorage.setItem(LS_CFG, JSON.stringify(S.cfgOpts));
  } catch {}
  renderModelLabel();
  if (!S.sid) return;              // 还没建会话，等建的时候统一应用
  try {
    await acp('session/set_config_option', { sessionId: S.sid, configId: id, value });
  } catch (e) {
    toast('切换失败：' + e.message);
  }
}

/* ============================================================
   会话列表（REST）
   ============================================================ */
async function loadSessions() {
  try {
    const r = await gatewayFetch(`/api/v1/sessions?cwd=${encodeURIComponent(cwd())}`);
    if (!r.ok) return;
    const j = await r.json();
    const list = (j.data && j.data.sessions) || [];
    S.sessions = list.map((s) => ({
      id: s.id,
      name: cleanSessionName(s.name) || '未命名会话',
      updatedAt: s.updatedAt || s.createdAt || Date.now(),
    }));
    renderList();
  } catch {}
}

async function renameSession(id, name) {
  try {
    await gatewayFetch(`/api/v1/sessions/${encodeURIComponent(id)}/rename`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name }),
    });
    if (S.sid === id) {
      S.title = name;
      $('top-title').textContent = name;
    }
    await loadSessions();
  } catch {}
}

async function deleteSession(id) {
  try {
    await gatewayFetch(`/api/v1/sessions/${encodeURIComponent(id)}?cwd=${encodeURIComponent(cwd())}`, {
      method: 'DELETE',
    });
    if (S.sid === id) newSession();
    await loadSessions();
  } catch {}
}

async function openSession(id) {
  // 同理：卡住的那一轮不该拦住看别的会话
  if (S.streaming) abortCurrent();
  S.sid = id;
  S.attached = false;
  S.attachedId = null;
  S.msgs = [];
  S.title = (S.sessions.find((s) => s.id === id) || {}).name || '会话';
  renderChat();
  closeDrawer();
  // 先拉历史（本地 REST，很快）把内容铺出来，再把会话挂到 ACP 上。
  // 挂载要往返云端，不能让它挡住历史显示。
  const attaching = attachSession(id).catch((e) => {
    toast('恢复会话失败：' + (e.message || ''));
  });
  try {
    // 第一段：history 只有纯文本，但很快，先用它把内容铺出来
    const r = await gatewayFetch(
      `/api/v1/sessions/${encodeURIComponent(id)}/history?cwd=${encodeURIComponent(cwd())}`,
    );
    const j = await r.json();
    const d = j.data || {};
    // 老会话的名字是引擎从「注入块 + 正文」里取的，剥完可能只剩空串，退回占位名
    if (d.name) S.title = cleanSessionName(d.name) || S.title;
    const out = [];
    for (const q of d.requests || []) {
      if (q.userInput) out.push({ role: 'user', content: stripSkillBlock(q.userInput) });
      if (q.finalReply) out.push({ role: 'bot', content: q.finalReply });
    }
    // 用户可能已经切到别的会话了，别把旧历史盖上
    if (S.sid !== id) return;
    S.msgs = out;
    renderChat();
    // 第二段：replay 带思考过程（history 接口不给），拿到再替换一次
    await loadReplayInto(id);
  } catch {}
  renderChat();
  renderList();
  void attaching;
}

/* 用 replay 事件流重建历史消息。
 * history 接口只返回 userInput/finalReply 纯文本，没有思考过程；
 * replay 返回完整 session/update 序列，agent_thought_chunk 也在里面，
 * 而且已经是合并好的整段（不像实时推送那样逐 token 碎片）。 */
/* 技能索引是每轮拼进用户正文的注入块，引擎会把它当成用户消息原样存档。
 * 恢复会话时如果不剥掉，用户会看到一大段自己从没打过的提示词。
 * 另外正文外面还套了 <user_query>（引擎靠这对标签识别「用户真正说了什么」，
 * 会话命名 / 摘要都从这里取），显示时一起去掉。
 * 两种顺序都要能剥：旧消息块在最前面，1.5.29 起块在正文后面。
 */
const SK_HEAD_RE = /^【(?:本机技能索引|本轮指定技能)】/;
const SK_ITEM_RE = /^-\s.+—\s+\S*\/SKILL\.md$/;

function stripSkillBlock(s) {
  let str = String(s || '')
    .replace(/^\s*<user_query>\s*/, '')
    .replace(/\s*<\/user_query>\s*$/, '');
  if (!SK_HEAD_RE.test(str) && str.indexOf('【本机技能索引】') < 0 &&
      str.indexOf('【本轮指定技能】') < 0) return str;
  const out = [];
  let inBlock = false;
  for (const line of str.split('\n')) {
    const L = line.trim();
    if (SK_HEAD_RE.test(L)) {
      inBlock = true;
      continue;
    }
    if (inBlock) {
      // 块体：技能行 / 空行；遇到别的行说明块结束了
      if (L === '' || SK_ITEM_RE.test(L)) continue;
      inBlock = false;
    }
    out.push(line);
  }
  // 整条都是注入块（用户只发了个附件或空消息）时剩下空串，交给外层过滤掉
  return out.join('\n').replace(/^\s*\n+/, '').replace(/\s+$/, '');
}

/* 会话名是引擎从「首条用户消息」里取的（初始摘要 / 话题），1.5.29 之前正文前面
 * 带着注入块，于是一批老会话的名字就是那段提示词。展示前统一剥一遍。 */
function cleanSessionName(raw) {
  return stripSkillBlock(String(raw || '')).replace(/\s+/g, ' ').trim();
}

/* 引擎的 replay 事件里不含 usage_update（collectSessionReplayEvents 里压根没有
 * usage 逻辑），所以恢复会话后耗时/积分全丢。只能自己按「会话 + 第几条机器人
 * 消息」存一份缓存，恢复时回填。换设备或清数据会丢，但不影响正常使用。 */
function footStoreKey(sid) {
  return 'wb.foot.v1.' + sid;
}

function saveFoot(bot) {
  if (!S.sid || !bot) return;
  const idx = S.msgs.filter((m) => m.role === 'bot').indexOf(bot);
  if (idx < 0) return;
  try {
    const map = JSON.parse(localStorage.getItem(footStoreKey(S.sid)) || '{}');
    map[idx] = {
      ms: bot.ms == null ? null : bot.ms,
      credits: bot.credits == null ? null : bot.credits,
      used: bot.used == null ? null : bot.used,
      size: bot.size == null ? null : bot.size,
    };
    localStorage.setItem(footStoreKey(S.sid), JSON.stringify(map));
  } catch {}
}

function applyFoot(sid, msgs) {
  try {
    const map = JSON.parse(localStorage.getItem(footStoreKey(sid)) || '{}');
    let i = 0;
    for (const m of msgs) {
      if (m.role !== 'bot') continue;
      const s = map[i++];
      if (!s) continue;
      if (s.ms != null) m.ms = s.ms;
      if (s.credits != null) m.credits = s.credits;
      if (s.used != null) m.used = s.used;
      if (s.size != null) m.size = s.size;
    }
  } catch {}
}

function msgsFromReplay(events) {
  const out = [];
  let bot = null;
  for (const e of events || []) {
    const u = (e && e.update) || {};
    const t = u.sessionUpdate;
    const c = u.content;
    const txt = c && (typeof c === 'string' ? c : c.text);
    if (t === 'user_message_chunk') {
      const last = out[out.length - 1];
      if (!bot && last && last.role === 'user') last.content += txt || '';
      else {
        out.push({ role: 'user', content: txt || '' });
        bot = null;
      }
      continue;
    }
    if (t === 'agent_thought_chunk' || t === 'agent_message_chunk') {
      if (!bot) {
        bot = { role: 'bot', content: '', tools: [], segs: [], thought: '' };
        out.push(bot);
      }
      if (t === 'agent_thought_chunk') {
        if (txt) {
          // replay 里同一轮的思考已经是合并好的整段，直接挂在当前这段后面；
          // 中间隔过工具调用的就是新一轮思考，另起一段
          const segs = bot.segs;
          const last = segs[segs.length - 1];
          if (last && last.kind === 'thought') last.text += (last.text ? '\n\n' : '') + txt;
          else segs.push({ kind: 'thought', text: txt, done: true });
          bot.thought += (bot.thought ? '\n\n' : '') + txt;
        }
      } else if (txt) {
        endThoughts(bot);
        bot.content += txt;
      }
      continue;
    }
    if (t === 'tool_call') {
      if (!bot) {
        bot = { role: 'bot', content: '', tools: [], segs: [], thought: '' };
        out.push(bot);
      }
      endThoughts(bot);
      const tid = u.toolCallId || '';
      const hit = tid ? bot.tools.find((x) => x.id === tid) : null;
      const tgt = hit || {
        id: tid || 'tool_' + bot.tools.length,
        name: '',
        cmd: '',
        input: '',
        output: '',
        done: false,
        failed: false,
        open: false,
      };
      applyToolMeta(tgt, u);
      if (!hit) {
        bot.tools.push(tgt);
        bot.segs.push({ kind: 'tool', tool: tgt });
      }
      continue;
    }
    if (t === 'tool_call_update') {
      if (bot) {
        const hit = bot.tools.find((x) => x.id === (u.toolCallId || ''));
        if (hit) {
          applyToolMeta(hit, u);
          const st = String(u.status || '').toLowerCase();
          if (st === 'completed' || st === 'failed') {
            const o = toolOutText(u);
            if (o) hit.output = o;
            hit.done = true;
            hit.failed = st === 'failed';
          }
        }
      }
    }
  }
  // 用户消息在存档里带着技能注入块，显示前统一剥掉
  for (const m of out) {
    if (m.role === 'user') m.content = stripSkillBlock(m.content);
  }
  return out.filter((m) =>
    m.role === 'user'
      ? m.content.trim() !== '' && !isCompactSummary(m.content)
      : m.content || m.thought || (m.tools && m.tools.length),
  );
}

/**
 * 引擎压缩上下文时，会往会话里插一条 role=user、正文以 <cb_summary> 开头的
 * 「摘要消息」。它不是用户说的话，回放时不能显示，否则聊天里会冒出整段 XML。
 */
function isCompactSummary(s) {
  const t = String(s || '').trimStart();
  return t.startsWith('<cb_summary>') || t.startsWith('<cb_summary ');
}

async function loadReplayInto(id) {
  try {
    const r = await gatewayFetch(
      `/api/v1/sessions/${encodeURIComponent(id)}/replay?cwd=${encodeURIComponent(cwd())}`,
    );
    if (!r.ok) return;
    const j = await r.json();
    const evs = ((j && j.data) || j || {}).events || [];
    if (!evs.length) return;
    const msgs = msgsFromReplay(evs);
    applyFoot(id, msgs);
    // 已经切走了就别覆盖
    if (S.sid !== id || S.streaming) return;
    if (!msgs.length) return;
    S.msgs = msgs;
    renderChat();
  } catch {}
}

function newSession() {
  // 之前这里是 `if (S.streaming) return`：只要上一轮的流没正常结束，
  // 新对话就永远点不动。现在改成「先把它掐掉，再开新的」。
  if (S.streaming) abortCurrent();
  S.sid = null;
  S.attached = false;
  S.attachedId = null;
  S.msgs = [];
  S.title = '新对话';
  S.autoScroll = true;
  renderChat();
  renderList();
  closeDrawer();
}

/* ============================================================
   渲染
   ============================================================ */
function renderList() {
  const box = $('session-list');
  box.innerHTML = '';
  if (!S.sessions.length) {
    box.innerHTML = '<div class="s-none">还没有会话</div>';
    return;
  }
  const sorted = [...S.sessions].sort((a, b) => b.updatedAt - a.updatedAt);
  let lastGroup = '';
  for (const s of sorted) {
    const d = new Date(s.updatedAt);
    const now = new Date();
    let g;
    if (d.toDateString() === now.toDateString()) g = '今天';
    else if (d.toDateString() === new Date(now.getTime() - 864e5).toDateString()) g = '昨天';
    else g = '更早';
    if (g !== lastGroup) {
      const gh = document.createElement('div');
      gh.className = 's-group';
      gh.textContent = g;
      box.appendChild(gh);
      lastGroup = g;
    }
    const el = document.createElement('div');
    el.className = 's-item' + (s.id === S.sid ? ' active' : '');
    el.innerHTML =
      `<div class="t">${esc(s.name)}</div><div class="d">${fmtTime(s.updatedAt)}</div>` +
      `<button class="s-more" aria-label="更多">⋯</button>`;
    el.onclick = (e) => {
      if (e.target && e.target.classList.contains('s-more')) {
        e.stopPropagation();
        openSessionActions(s);
        return;
      }
      S.autoScroll = true;
      openSession(s.id);
    };
    box.appendChild(el);
  }
}

function renderChat() {
  const box = $('messages');
  box.innerHTML = '';
  $('empty').classList.toggle('hidden', !!S.msgs.length);
  $('top-title').textContent = S.title || '新对话';
  for (const m of S.msgs) addMsgEl(m);
  scrollBottom(true);
}

function addMsgEl(m) {
  const wrap = document.createElement('div');
  wrap.className = 'msg ' + (m.role === 'user' ? 'user' : 'bot');
  const bubble = document.createElement('div');
  bubble.className = 'bubble';
  const node = { wrap, bubble, parts: null };

  if (m.role === 'user') {
    bubble.textContent = m.content;
  } else {
    // 走同一套增量渲染，别再单独写一份（以前两套逻辑不同步害过事）
    rebuildBot(node, m);
  }
  wrap.appendChild(bubble);
  if (m.role !== 'user') {
    const foot = document.createElement('div');
    foot.className = 'msg-foot hidden';
    wrap.appendChild(foot);
    node.foot = foot;
    renderFoot(node, m);
  }
  $('messages').appendChild(wrap);
  return node;
}

/* 工具调用要展示的「命令」文本。
 * 引擎把参数放在 rawInput 里，各工具字段名不同：命令用 command/cmd，
 * 读写文件用 file_path/path，搜索用 query/pattern。都不是就退回 JSON。 */
function toolInputText(u) {
  const ri = u && u.rawInput;
  if (!ri) return '';
  if (typeof ri === 'string') return ri;
  if (typeof ri !== 'object') return String(ri);
  for (const k of ['command', 'cmd', 'file_path', 'path', 'query', 'pattern', 'url']) {
    if (typeof ri[k] === 'string' && ri[k]) return ri[k];
  }
  try {
    return JSON.stringify(ri, null, 2);
  } catch {
    return String(ri);
  }
}

/* 把一帧 tool_call / tool_call_update 的名字和命令合并进卡片。
 * name 要用 _meta 里的真实工具名（Bash / Read / Edit），
 * title 是 markdown 包起来的命令（`ls /sdcard`），剥掉反引号后当副标题显示。 */
function applyToolMeta(t, u) {
  const real = (u._meta && u._meta['codebuddy.ai/toolName']) || '';
  const title = stripTicks(u.title || '');
  const inp = toolInputText(u);

  if (real) {
    t.name = real;
    const cmd = inp || (title && title !== real ? title : '');
    if (cmd) t.cmd = cmd;
  } else if (title) {
    t.name = title;
    if (inp && inp !== title) t.cmd = inp;
  } else if (!t.name) {
    t.name = u.kind || '工具';
  }

  const full = inp || (title && title !== t.name ? title : '');
  if (full) t.input = full;
}

/* 工具返回的正文。
 * 真正执行结果在 rawOutput.text（Bash 给的是
 * "Command: ...\nStdout: ...\nStderr: ...\nExit Code: 0"）。
 * 注意 content 字段在执行前就被用来流式传「参数 JSON 碎片」，绝不能当结果读，
 * 否则界面上显示的就是 `sdcard","description":"列出 /sdcard..."` 这种断片。 */
function toolOutText(u) {
  const ro = u && u.rawOutput;
  if (ro) {
    if (typeof ro === 'string') return ro;
    if (typeof ro.text === 'string' && ro.text) return ro.text;
  }
  const arr = u && u.content;
  if (!arr) return '';
  const list = Array.isArray(arr) ? arr : [arr];
  let out = '';
  for (const it of list) {
    if (!it) continue;
    const c = it.content !== undefined ? it.content : it;
    if (typeof c === 'string') out += c;
    else if (c && typeof c.text === 'string') out += c.text;
  }
  return out;
}

/* 引擎给的 title 是 markdown 行内代码（`ls /sdcard`），显示前把首尾反引号剥掉 */
function stripTicks(s) {
  return String(s == null ? '' : s).replace(/^`+/, '').replace(/`+$/, '').trim();
}

/* 工具调用折叠卡。
 * 模型一轮里常常连跑好几条命令，全铺开会把正文挤到屏幕外，所以每条单独折叠：
 * 收起时只有 名字 + 状态，点一下才看命令和输出。
 * 展开状态挂在 tool 对象上（不是 DOM），因为流式过程中 rebuildBot 会整块重建。 */
/* 工具卡展开后才填内容。
 * 收起时如果也把命令和输出塞进 DOM，一轮四十条命令就是几万字符的隐藏文本，
 * 每次重绘都要重新排版一遍 —— 这是长任务后期单帧涨到几百毫秒的主因。
 * 现在收起状态只有一个头部节点，展开时才按需构建。 */
function fillToolBody(body, t) {
  body.innerHTML = '';
  const inp = String(t.input || '');
  if (inp) {
    const k = document.createElement('div');
    k.className = 'tool-k';
    k.textContent = '命令';
    body.appendChild(k);
    const pre = document.createElement('pre');
    pre.className = 'tool-pre';
    pre.textContent = inp.length > 600 ? inp.slice(0, 600) + '…' : inp;
    body.appendChild(pre);
  }

  const outp = String(t.output || '');
  if (outp) {
    const k = document.createElement('div');
    k.className = 'tool-k';
    k.textContent = '输出';
    body.appendChild(k);
    const pre = document.createElement('pre');
    pre.className = 'tool-pre';
    pre.textContent = outp.length > 1200 ? outp.slice(0, 1200) + '…' : outp;
    body.appendChild(pre);
  }

  if (!inp && !outp) {
    const n = document.createElement('div');
    n.className = 'tool-k';
    n.textContent = t.done ? '没有更多信息' : '等待返回…';
    body.appendChild(n);
  }
  body.dataset.filled = '1';
  body.dataset.sig = (t.input || '').length + ':' + (t.output || '').length;
}

function toolEl(t) {
  const box = document.createElement('div');
  box.className = 'tool' + (t.done ? ' done' : '') + (t.open ? ' open' : '');

  const head = document.createElement('button');
  head.type = 'button';
  head.className = 'tool-head';
  const st = t.failed ? '失败' : t.done ? '完成' : '执行中';
  head.innerHTML =
    `<span class="dot${t.done ? ' done' : ''}${t.failed ? ' fail' : ''}"></span>` +
    `<span class="tool-name">${esc(t.name || '工具')}</span>` +
    (t.cmd ? `<span class="tool-cmd">${esc(t.cmd)}</span>` : '') +
    `<span class="tool-meta">${st}</span>` +
    `<span class="tool-arrow"></span>`;
  box.appendChild(head);

  const body = document.createElement('div');
  body.className = 'tool-body';
  if (t.open) fillToolBody(body, t);

  head.onclick = (ev) => {
    ev.stopPropagation();
    t.open = !t.open;
    box.classList.toggle('open', !!t.open);
    if (t.open && !body.dataset.filled) fillToolBody(body, t);
  };

  box.appendChild(body);
  return box;
}

/* 攒够多少次思考就把更早的条目折起来 */
const FOLD_THOUGHTS = 10;

/* 一条机器人消息的初始数据：segs 是「工具 / 思考」按发生顺序排成的时间线 */
function newBot() {
  return { role: 'bot', content: '', tools: [], segs: [], thought: '', typing: true };
}

/* 这一轮的思考到此为止：后面再来碎片就是新一轮的思考了。
 * 不结掉的话，工具调用之后的思考会继续往下拼，又变回「全堆在一条」里。 */
function endThoughts(bot) {
  for (const s of bot.segs || []) if (s.kind === 'thought') s.done = true;
}

/* 新到的思考碎片该落到哪一段：紧挨在上一段思考后面就继续拼，
 * 中间隔了工具调用（或上一段已经结束）就另起一段 —— 这就是「工具-思考-工具-思考」。 */
function thoughtSegFor(bot) {
  const segs = bot.segs || (bot.segs = []);
  const last = segs[segs.length - 1];
  if (last && last.kind === 'thought' && !last.done) return last;
  const seg = { kind: 'thought', text: '', done: false, open: false };
  segs.push(seg);
  return seg;
}

/* 折叠边界：每攒够 10 次「已经结束」的思考，就把第 10/20/… 段（含）之前的
 * 条目整体收起来，只留最近这一批还开着。返回要折叠的最后一段下标，-1 = 不折。
 * 还在流式输出的那一段永远不算，免得把正在写的内容折进去。 */
function foldBoundary(bot) {
  const segs = bot.segs || [];
  let n = 0;
  let cut = -1;
  for (let i = 0; i < segs.length; i++) {
    if (segs[i].kind !== 'thought' || !segs[i].done) continue;
    n++;
    if (n % FOLD_THOUGHTS === 0) cut = i;
  }
  return cut;
}

function updateThought(box, seg) {
  const n = (seg.text || '').length;
  const live = !seg.done;
  const head = box.querySelector('.th-head');
  const label = head && head.querySelector('.th-label');
  const meta = head && head.querySelector('.th-meta');
  if (label) label.textContent = live ? '正在思考' : '思考过程';
  if (meta) meta.textContent = n + ' 字';
  if (head) head.classList.toggle('live', live);
  box.classList.toggle('open', !!seg.open);
  const body = box.querySelector('.th-body');
  // 只在长度变了才写，textContent 赋值会重建整个文本节点
  if (body && body._len !== n) {
    body._len = n;
    body.textContent = seg.text || '';
  }
}

/* 一段思考的折叠条。
 * 引擎逐 token 下发 agent_thought_chunk（一轮几十条），这里拼成一整段再折叠显示，
 * 默认收起，点一下展开灰字全文。展开状态存在 seg.open 上。 */
function thoughtEl(seg) {
  const box = document.createElement('div');
  box.className = 'th' + (seg.open ? ' open' : '');
  const head = document.createElement('button');
  head.type = 'button';
  const n = (seg.text || '').length;
  const live = !seg.done;
  const label = live ? '正在思考' : '思考过程';
  head.className = 'th-head' + (live ? ' live' : '');
  head.innerHTML =
    `<span class="th-arrow"></span><span class="th-label">${label}</span>` +
    `<span class="th-meta">${n} 字</span>`;
  head.onclick = (ev) => {
    ev.stopPropagation();
    seg.open = !seg.open;
    box.classList.toggle('open', !!seg.open);
  };
  box.appendChild(head);
  const body = document.createElement('div');
  body.className = 'th-body';
  body.textContent = seg.text || '';
  body._len = n;
  box.appendChild(body);
  return box;
}

/* 折叠组：把 parts.segEls[0..cut] 收起来 / 放出来。
 * 不移动 DOM，只切 class —— 流式过程中每帧都可能重排，搬节点太贵。 */
function applyFold(parts, bot) {
  const cut = parts.foldCut;
  if (!parts.fold || cut == null || cut < 0) return;
  const open = !!bot.foldOpen;
  for (let i = 0; i < parts.segEls.length; i++) {
    const it = parts.segEls[i];
    if (!it) continue;
    const inFold = i <= cut;
    const mark = inFold ? '1' : '';
    if (it.el.dataset.fold !== mark) it.el.dataset.fold = mark;
    it.el.classList.toggle('folded', inFold && !open);
  }
  parts.fold.classList.toggle('open', open);
  let th = 0;
  const segs = bot.segs || [];
  for (let i = 0; i <= cut && i < segs.length; i++) if (segs[i].kind === 'thought') th++;
  const lab = parts.fold.querySelector('.fold-label');
  const n = cut + 1;
  if (lab) lab.textContent = open ? `收起较早的 ${n} 条` : `已折叠 ${n} 条 · ${th} 次思考`;
}

/**
 * 找一个「安全切点」：位置之前的内容可以被当成独立片段渲染。
 *
 * 两个条件：
 *   1) 切在空行处，这样不会把一个段落/列表从中间扯开
 *   2) 切点之前 ``` 的个数是偶数，否则说明正卡在代码块中间，
 *      切开会把后半段当成代码高亮，渲染就乱了
 */
function safeCut(src) {
  let pos = src.length;
  while (pos > 0) {
    const i = src.lastIndexOf('\n\n', pos - 1);
    if (i <= 0) return 0;
    const fences = (src.slice(0, i).match(/```/g) || []).length;
    if (fences % 2 === 0) return i;
    pos = i;
  }
  return 0;
}

/**
 * 工具卡就地更新：只改状态点、名字、状态字，不重建节点。
 * 一轮任务四十条命令，每次整块重建是几百毫秒的开销来源。
 */
function updateToolEl(el, t) {
  el.className = 'tool' + (t.done ? ' done' : '') + (t.open ? ' open' : '');

  const dot = el.querySelector('.dot');
  if (dot) dot.className = 'dot' + (t.done ? ' done' : '') + (t.failed ? ' fail' : '');

  const name = el.querySelector('.tool-name');
  if (name && name.textContent !== (t.name || '工具')) name.textContent = t.name || '工具';

  let cmd = el.querySelector('.tool-cmd');
  if (t.cmd) {
    if (!cmd && name) {
      cmd = document.createElement('span');
      cmd.className = 'tool-cmd';
      name.after(cmd);
    }
    if (cmd && cmd.textContent !== t.cmd) cmd.textContent = t.cmd;
  } else if (cmd) {
    cmd.remove();
  }

  const meta = el.querySelector('.tool-meta');
  const st = t.failed ? '失败' : t.done ? '完成' : '执行中';
  if (meta && meta.textContent !== st) meta.textContent = st;

  const body = el.querySelector('.tool-body');
  if (t.open && body) {
    const sig = (t.input || '').length + ':' + (t.output || '').length;
    if (!body.dataset.filled || body.dataset.sig !== sig) fillToolBody(body, t);
  }
}

/**
 * 正文分块追加。
 *
 * 关键点：不能每次把整段正文塞进 innerHTML —— 那等于让浏览器把已经
 * 显示出来的几万字重新解析、重新建节点、重新排版一遍，任务越长越慢。
 * 这里把「已经写完的段落」一次性追加成独立块，之后只重算末尾还在变的
 * 那一小段。单帧成本与正文总长度脱钩，跑一小时也不会变慢。
 */
function paintMd(el, bot) {
  const src = bot.content || '';

  if (bot.error) {
    if (el._errFor !== src) {
      el._errFor = src;
      el._committed = 0;
      el._tail = null;
      el.innerHTML = `<p style="color:var(--danger)">${esc(src)}</p>`;
    }
    return;
  }
  if (!src) {
    if (el._committed) {
      el._committed = 0;
      el._tail = null;
      el.innerHTML = '';
    }
    return;
  }

  let tail = el._tail;
  if (!tail) {
    el.innerHTML = '';
    tail = document.createElement('div');
    // 用 display:contents 让它不影响排版，只是给尾巴一个挂载点
    tail.className = 'md-tail';
    el.appendChild(tail);
    el._tail = tail;
    el._committed = 0;
  }

  const cut = safeCut(src);
  const from = el._committed || 0;
  if (cut > from) {
    const blk = document.createElement('div');
    blk.className = 'md-blk';
    blk.innerHTML = md(src.slice(from, cut));
    el.insertBefore(blk, tail);
    el._committed = cut;
  }

  const rest = src.slice(el._committed || 0);
  if (rest !== tail._for) {
    tail._for = rest;
    tail.innerHTML = md(rest);
  }
}

/**
 * 把数据同步到气泡 DOM。
 *
 * 以前的做法是 `bubble.innerHTML = ''` 然后整个重建：思考条、每张工具卡、
 * 整段正文全部重新生成。内容越多越慢，而引擎每秒要推几十帧，
 * 整体退化成 O(n²)，长任务后期单帧能到几十秒，主线程直接堵死。
 * 现在三条线都改成增量：思考条只改文字、工具卡按 id 复用只改状态、
 * 正文按块追加。状态存在数据对象上，不依赖重建。
 */
function rebuildBot(node, bot) {
  const bubble = node.bubble;
  const parts = node.parts || (node.parts = {});

  // 思考与工具按「发生的先后顺序」排成一条时间线（工具-思考-工具-思考），
  // 正文 .md 永远压在最后。以前思考条是钉死在气泡最上面的，多轮任务跑下来
  // 所有思考都堆到顶部，跟工具调用完全脱节。
  if (!parts.segs) {
    parts.segs = document.createElement('div');
    parts.segs.className = 'segs';
    parts.segEls = [];
    bubble.insertBefore(parts.segs, bubble.firstChild);
  }
  const segs = bot.segs || (bot.segs = []);
  for (let i = 0; i < segs.length; i++) {
    const seg = segs[i];
    let item = parts.segEls[i];
    if (!item) {
      // seg 只会往后追加，直接 append 就是正确顺序
      item = seg.kind === 'thought' ? { el: thoughtEl(seg) } : { el: toolEl(seg.tool) };
      parts.segEls[i] = item;
      parts.segs.appendChild(item.el);
    } else if (seg.kind === 'thought') {
      // 只有正在写的最后一段会变；已结束的段对比长度/状态就跳过，
      // 否则长任务里每帧都要把所有旧思考条重新查一遍 DOM。
      const len = (seg.text || '').length;
      if (item.len !== len || item.done !== seg.done) updateThought(item.el, seg);
    } else {
      updateToolEl(item.el, seg.tool);
    }
    item.len = (seg.text || '').length;
    item.done = !!seg.done;
  }

  // 累计 10 次思考后，把更早的「工具-思考」条目折进一个组里
  const cut = foldBoundary(bot);
  if (cut >= 0) {
    if (!parts.fold) {
      const f = document.createElement('button');
      f.type = 'button';
      f.className = 'seg-fold';
      f.innerHTML = '<span class="th-arrow"></span><span class="fold-label"></span>';
      f.onclick = (ev) => {
        ev.stopPropagation();
        bot.foldOpen = !bot.foldOpen;
        applyFold(parts, bot);
      };
      parts.fold = f;
      parts.segs.insertBefore(f, parts.segs.firstChild);
    }
    parts.foldCut = cut;
    applyFold(parts, bot);
  } else if (parts.fold) {
    parts.fold.remove();
    parts.fold = null;
    parts.foldCut = -1;
  }

  if (!parts.md) {
    parts.md = document.createElement('div');
    parts.md.className = 'md';
    bubble.appendChild(parts.md);
  }
  paintMd(parts.md, bot);

  if (bot.typing) {
    if (!parts.cur) {
      parts.cur = document.createElement('span');
      parts.cur.className = 'cursor';
      bubble.appendChild(parts.cur);
    }
  } else if (parts.cur) {
    parts.cur.remove();
    parts.cur = null;
  }

  node.bubble = bubble;
}

/**
 * 流式渲染调度。
 *
 * 以前是「每来一个 token 就 rebuildBot 一次」：清空整个气泡，重建思考条、
 * 重建全部工具卡（每张都带完整输出），再把整段正文重新跑一遍 markdown，
 * 最后同步 scrollTop 触发重排。单次成本随内容线性增长、调用次数也线性增长，
 * 整体就是 O(n²)。手机 WebView 上跑十几分钟的任务，单帧会涨到几十秒，
 * 主线程彻底堵死 —— 表现就是「点停止没反应、切不了会话、页面不刷新」。
 *
 * 现在拆成两件事：
 *   1) 结构变化（新增/更新工具卡、思考开始）→ 帧内合并，立即重绘整块
 *   2) 正文追加 → 只重绘 .md 那一块，且压到 ~12fps（文字流式看 10fps 足够）
 * 滚动也合并到同一帧里做，避免每帧多次强制 layout。
 */
function schedulePaint(node, bot, kind) {
  const p = (bot._paint = bot._paint || { md: false, struct: false, raf: 0 });
  if (kind === 'struct') p.struct = true;
  else p.md = true;
  if (p.raf) return;
  p.raf = requestAnimationFrame(() => {
    p.raf = 0;
    flushPaint(node, bot);
  });
}

function flushPaint(node, bot) {
  const p = bot._paint || {};
  bot._paint = null;
  if (!node.bubble) return;

  // 结构变化（新工具卡、思考开始/结束）立即同步，不受节流限制
  if (p.struct || !node.parts || !node.parts.md) {
    rebuildBot(node, bot);
    bot._lastPaint = performance.now();
    scrollBottom(false);
    return;
  }

  const now = performance.now();
  const gap = 80; // ms，约 12fps
  if (bot._lastPaint && now - bot._lastPaint < gap) {
    // 还没到下一个渲染窗口，延后再画一帧，别丢内容
    const q = (bot._paint = { md: true, struct: false, raf: 0 });
    q.raf = setTimeout(() => {
      if (!bot._paint) return;
      bot._paint.raf = 0;
      flushPaint(node, bot);
    }, gap - (now - bot._lastPaint));
    return;
  }

  // 纯正文增长：只追加新的块，工具卡和思考条一概不动
  paintMd(node.parts.md, bot);
  bot._lastPaint = now;
  scrollBottom(false);
}

let _scrollRaf = 0;
let _scrollForce = false;

function scrollBottom(force) {
  if (force) _scrollForce = true;
  if (!_scrollForce && !S.autoScroll) return;
  if (_scrollRaf) return;
  _scrollRaf = requestAnimationFrame(() => {
    _scrollRaf = 0;
    const chat = $('chat');
    chat.scrollTop = chat.scrollHeight;
    _scrollForce = false;
  });
}


/* ============================================================
   附件
   图片走内联 base64（引擎的 image part 直接吃），其它文件先落到应用私有
   目录，再以 resource_link 交给引擎，模型要用时自己 Read。
   ============================================================ */
const IMG_INLINE_MAX = 4 * 1024 * 1024; // 内联上限，太大就转成文件引用

function fmtSize(n) {
  if (n < 1024) return n + 'B';
  if (n < 1024 * 1024) return (n / 1024).toFixed(0) + 'K';
  return (n / 1024 / 1024).toFixed(1) + 'M';
}

function renderAttachStrip() {
  const strip = $('attach-strip');
  if (!strip) return;
  strip.innerHTML = '';
  const list = S.attach || [];
  strip.classList.toggle('hidden', list.length === 0);
  list.forEach((a, i) => {
    const chip = document.createElement('div');
    chip.className = 'attach-chip';
    if (a.kind === 'image' && a.preview) {
      const img = document.createElement('img');
      img.src = a.preview;
      img.alt = '';
      chip.appendChild(img);
    } else {
      const ic = document.createElement('span');
      ic.className = 'attach-ic';
      ic.textContent = '📄';
      chip.appendChild(ic);
    }
    const nm = document.createElement('span');
    nm.className = 'attach-name';
    nm.textContent = a.name + ' · ' + fmtSize(a.bytes || 0);
    chip.appendChild(nm);
    const x = document.createElement('button');
    x.className = 'attach-x';
    x.textContent = '×';
    x.onclick = () => {
      S.attach.splice(i, 1);
      renderAttachStrip();
      syncSendState();
    };
    chip.appendChild(x);
    strip.appendChild(chip);
  });
}

/* ---------- 技能（本轮加载 / 自动加载） ----------
 * 两个用途：
 *   1. 「/」里选中的技能 —— 这一轮强制加载，随消息一起下发；
 *   2. 本机技能索引 —— 每条消息都带一份（名字 + 一句描述 + SKILL.md 路径），
 *      模型按描述自己判断要不要读。正文不在提示里，读不读由模型决定，不浪费常驻 token。
 */
const SK_DESC_MAX = 70;
const SK_LIST_MAX = 80;
let skCache = null;
let skLoading = null;

async function loadSkillList(force) {
  if (!force && skCache && Date.now() - skCache.at < 60000) return skCache.items;
  if (skLoading) return skLoading;
  skLoading = (async () => {
    try {
      const r = await gatewayFetch('/_skills', { cache: 'no-store' });
      if (!r.ok) throw new Error('HTTP ' + r.status);
      const d = await r.json();
      // 只有在「市场」里启用着的技能才进索引 / 斜杠列表：
      // 本机技能停用=目录被挪走，插件技能没启用=引擎不注册，列出来只会误导
      const items = (d.items || []).filter((x) => x.on && x.path);
      skCache = { at: Date.now(), items };
      return items;
    } finally {
      skLoading = null;
    }
  })();
  return skLoading;
}

function skWhere(it) {
  if (it.root === 'plugin') return it.plugin ? '插件 · ' + it.plugin : '插件';
  return it.root === 'project' ? '项目级' : '用户级';
}

function renderSkillStrip() {
  const strip = $('skill-strip');
  if (!strip) return;
  strip.innerHTML = '';
  const list = S.pickSkills || [];
  strip.classList.toggle('hidden', list.length === 0);
  list.forEach((sk, i) => {
    const chip = document.createElement('div');
    chip.className = 'attach-chip skill-chip';
    const ic = document.createElement('span');
    ic.className = 'attach-ic';
    ic.textContent = '⚡';
    chip.appendChild(ic);
    const nm = document.createElement('span');
    nm.className = 'attach-name';
    nm.textContent = sk.name;
    chip.appendChild(nm);
    const x = document.createElement('button');
    x.className = 'attach-x';
    x.textContent = '×';
    x.onclick = () => {
      S.pickSkills.splice(i, 1);
      renderSkillStrip();
      syncSendState();
    };
    chip.appendChild(x);
    strip.appendChild(chip);
  });
}

/** 「/」面板：点一下切换这一轮要不要这个技能 */
async function openSkillPick() {
  openSheet('本轮技能', (b) => {
    b.innerHTML = '<div class="s-none">读取技能…</div>';
  });
  let items = [];
  try {
    items = await loadSkillList(true);
  } catch (e) {
    const b0 = $('sheet-body');
    if (b0) b0.innerHTML = `<div class="s-none">读不到技能：${esc(e.message || e)}</div>`;
    return;
  }
  const b = $('sheet-body');
  if (!b || !b.isConnected) return;

  const draw = () => {
    b.innerHTML = '';
    const hint = document.createElement('div');
    hint.className = 'env-hint';
    hint.textContent =
      '只列已启用的技能（要更多先去「技能」页或市场启用）。选中的这一轮强制加载（发出去就清空），' +
      '没选的也会带上索引，模型按描述自己决定用不用。';
    b.appendChild(hint);

    if (!items.length) {
      const e = document.createElement('div');
      e.className = 's-none';
      e.textContent = '本机还没有启用的技能，去「技能」页装一个。';
      b.appendChild(e);
      return;
    }
    const sel = new Set((S.pickSkills || []).map((x) => x.path));
    for (const it of items) {
      const on = sel.has(it.path);
      const rowEl = document.createElement('button');
      rowEl.type = 'button';
      rowEl.className = 'sk-pick' + (on ? ' on' : '');
      rowEl.innerHTML =
        `<span class="sk-pk-tick">${on ? '✓' : ''}</span>` +
        '<span class="sk-pk-main">' +
        `<span class="sk-pk-name">${esc(it.name)}</span>` +
        (it.desc ? `<span class="sk-pk-desc">${esc(it.desc)}</span>` : '') +
        `<span class="sk-pk-meta">${esc(skWhere(it))}</span>` +
        '</span>';
      rowEl.onclick = () => {
        const i = (S.pickSkills || []).findIndex((x) => x.path === it.path);
        if (i >= 0) S.pickSkills.splice(i, 1);
        else S.pickSkills.push({ name: it.name, desc: it.desc || '', path: it.path });
        renderSkillStrip();
        syncSendState();
        draw();
      };
      b.appendChild(rowEl);
    }
  };
  draw();
}

/** 拼成 prompt 前缀：索引（可选）+ 本轮指定技能 */
function skillPromptBlock(picks, all) {
  const picked = new Set((picks || []).map((x) => x.path));
  const rest = (all || []).filter((x) => !picked.has(x.path));
  const out = [];
  if (rest.length) {
    out.push('【本机技能索引】下面这些技能已经装在这台手机上。任务跟某条描述对得上时，' +
      '先 Read 对应的 SKILL.md（路径就在后面），按里面的步骤做；对不上就别读。');
    for (const x of rest.slice(0, SK_LIST_MAX)) {
      const d = String(x.desc || '').replace(/\s+/g, ' ').trim();
      out.push('- ' + x.name + (d ? '：' + (d.length > SK_DESC_MAX ? d.slice(0, SK_DESC_MAX) + '…' : d) : '') +
        ' — ' + x.path + '/SKILL.md');
    }
  }
  if (picks && picks.length) {
    if (out.length) out.push('');
    out.push('【本轮指定技能】这一轮必须先用下面的技能：先 Read 它的 SKILL.md 全文，再按要求做事。');
    for (const x of picks) out.push('- ' + x.name + ' — ' + x.path + '/SKILL.md');
  }
  return out.join('\n');
}

function readAsDataURL(file) {
  return new Promise((res, rej) => {
    const r = new FileReader();
    r.onload = () => res(String(r.result || ''));
    r.onerror = () => rej(r.error || new Error('读取失败'));
    r.readAsDataURL(file);
  });
}

async function addAttachFiles(files) {
  for (const f of files) {
    try {
      const isImage = /^image\//.test(f.type || '');
      if (isImage && f.size <= IMG_INLINE_MAX) {
        const url = await readAsDataURL(f);
        const m = url.match(/^data:([^;]+);base64,(.*)$/);
        if (!m) throw new Error('不是有效的图片数据');
        S.attach.push({
          kind: 'image',
          name: f.name || 'image.png',
          mime: m[1],
          data: m[2],
          preview: url,
          bytes: f.size,
        });
      } else if (isImage) {
        // 大图当普通文件走，避免一次塞进去几 MB 的 base64
        const buf = await f.arrayBuffer();
        const r = await gatewayFetch('/_attach?name=' + encodeURIComponent(f.name || 'image.bin'), {
          method: 'POST',
          body: buf,
        });
        if (!r.ok) throw new Error('HTTP ' + r.status);
        const j = await r.json();
        S.attach.push({ kind: 'file', name: j.label || j.name, path: j.path, bytes: f.size, mime: f.type });
      } else {
        const buf = await f.arrayBuffer();
        const r = await gatewayFetch('/_attach?name=' + encodeURIComponent(f.name || 'file.bin'), {
          method: 'POST',
          body: buf,
        });
        if (!r.ok) throw new Error('HTTP ' + r.status);
        const j = await r.json();
        S.attach.push({ kind: 'file', name: j.label || j.name, path: j.path, bytes: f.size, mime: f.type });
      }
    } catch (e) {
      toast('附件失败：' + (e.message || e));
    }
  }
  renderAttachStrip();
  syncSendState();
}

/** 把附件转成 ACP 的 prompt parts */
function attachParts() {
  const out = [];
  for (const a of S.attach || []) {
    if (a.kind === 'image') {
      out.push({ type: 'image', data: a.data, mimeType: a.mime, _meta: { filename: a.name } });
    } else {
      out.push({
        type: 'resource_link',
        uri: 'file://' + a.path,
        name: a.name,
        _meta: { path: a.path },
      });
    }
  }
  return out;
}

/* ============================================================
   发送 / 停止
   ============================================================ */
async function send() {
  const input = $('input');
  const text = input.value.trim();
  const atts = (S.attach || []).slice();
  const picks = (S.pickSkills || []).slice();
  if ((!text && atts.length === 0 && picks.length === 0) || S.streaming) return;

  // 上一轮被强行掐断过：引擎侧那个会话可能已经收不了新 prompt
  // （实测会静默吞掉，表现为发完一直空白）。这里直接换个干净会话，
  // 保证用户永远能继续说话。
  if (S.needNewSession) {
    S.needNewSession = false;
    newSession();
    toast('上一个会话已失效，已自动新建');
  }

  input.value = '';
  autoGrow();

  // 气泡里把附件名字带上，历史回看时才知道当时发了什么
  const skillLine = picks.length ? picks.map((x) => '⚡ ' + x.name).join('\n') : '';
  const shown = text + (skillLine ? (text ? '\n' : '') + skillLine : '') +
    (atts.length ? (text || skillLine ? '\n' : '') + atts.map((a) => '📎 ' + a.name).join('\n') : '');
  S.msgs.push({ role: 'user', content: shown });
  // 不要在这截断：CSS 已经做了省略号，截一半反而更难看；
  // 而且稍后 loadSessions() 会用服务端的完整名字覆盖它
  if (!S.title || S.title === '新对话') S.title = text.replace(/\s+/g, ' ');

  $('empty').classList.add('hidden');
  addMsgEl({ role: 'user', content: shown });
  $('top-title').textContent = S.title;
  S.autoScroll = true;
  scrollBottom(true);

  const bot = newBot();
  bot.t0 = Date.now();
  S.msgs.push(bot);
  const node = addMsgEl(bot);
  scrollBottom(true);
  setBusy(true);

  try {
    await ensureSession();
    // 技能：选中的强制加载；没选的只在索引里出现一行，读不读由模型按描述自己判断。
    // 索引读取失败不能挡住发送 —— 技能只是加分项。
    let block = '';
    try {
      block = skillPromptBlock(picks, await loadSkillList());
    } catch {
      block = skillPromptBlock(picks, []);
    }
    const parts = [];
    // 顺序很关键：正文在前、注入块在后，整体套 <user_query>。
    // 引擎的会话命名 / 初始摘要都是取「首条用户消息开头的一小段」，
    // 块放前面就会被拿去当名字（「新建会话叫【本机技能索引】…」的由来）；
    // 套上这对标签后它才知道哪部分才是用户真正说的。
    const body = block ? (text ? text + '\n\n' + block : block) : text;
    if (body) parts.push({ type: 'text', text: '<user_query>' + body + '</user_query>' });
    for (const p of attachParts()) parts.push(p);
    // 附件和技能都已经交给引擎了，本地清单清掉（发送失败也不该留，避免重复发）
    S.attach = [];
    S.pickSkills = [];
    renderAttachStrip();
    renderSkillStrip();
    S.pendingTools = 0;
    await acp(
      'session/prompt',
      { sessionId: S.sid, prompt: parts },
      (u, params) => onUpdate(u, bot, node, params),
    );
  } catch (e) {
    // 用户点了停止 → 不算错误，也别把连接状态标成离线
    const aborted = S.userStopped || (e && e.name === 'AbortError');
    if (S.stalled) {
      // 措辞很重要：不是任务失败，也不是被用户中断，只是这条连接断了。
      // 引擎侧那一轮很可能还在跑，所以重连并挂回原会话，等它跑完。
      bot.error = false;
      bot.content = (bot.content ? bot.content + '\n\n' : '') +
        '_连接断了，任务可能仍在引擎里运行。已重新连接原会话，跑完会自动补上结果。_';
      const sid = S.sid;
      setTimeout(() => {
        reattachSession(sid);
      }, 0);
    } else if (aborted) {
      if (!bot.content) bot.content = '_已停止_';
    } else {
      bot.error = true;
      bot.content = e.message || '请求失败';
      // 引擎没登录账号时就是这个错，直接把登录引导弹出来（把报错原文带进诊断区）
      if (/Authentication required/i.test(bot.content)) showLogin({ why: bot.content });
      setOffline();
      // 连接大概率已经不可用了：丢掉 connectionId，下次发送重新握手，
      // 否则会一直拿着一个死连接重复失败（用户感受就是「会话失效」）。
      S.cid = null;
      S.attached = false;
    }
  } finally {
    S.userStopped = false;
    S.stalled = false;
    bot.typing = false;
    endThoughts(bot);
    if (bot.t0) bot.ms = Date.now() - bot.t0;
    S.pendingTools = 0;
    saveFoot(bot);
    renderFoot(node, bot);
    // 收尾一定要复位：否则 S.streaming 停在 true，换会话/新对话会被全部挡掉
    rebuildBot(node, bot);
    setBusy(false);
    scrollBottom(false);
    // 列表刷新不能挡住界面恢复，失败就算了
    loadSessions().catch(() => {});
  }
}

function onUpdate(u, bot, node, params) {
  if (!u || typeof u !== 'object') return;

  // 引擎会把同一个连接上**所有**会话的 update 都推过来（实测并发会话会串流）。
  // 不按 sessionId 过滤的话，别的会话的工具卡和正文会冒到当前这轮对话里。
  const upsid = params && params.sessionId;
  if (upsid && S.sid && upsid !== S.sid) return;

  const t = u.sessionUpdate;

  // 引擎要人回答问题时，不发独立的 request，而是在 session_info_update 的
  // _meta 里塞一个 interruptionRequest。漏了这条 AskUserQuestion 会一直挂着。
  if (t === 'session_info_update') {
    const ir = u._meta && u._meta['codebuddy.ai/interruptionRequest'];
    if (ir) onInterruption(ir, params && params.sessionId);
    return;
  }

  if (t === 'config_option_update') {
    setConfigOptions(u.configOptions);
    return;
  }

  // 思考过程。引擎把模型的 reasoning_content 逐 token 下发，一轮能来几十条碎片，
  // 必须拼接后再显示，否则会刷成几十个小条。
  if (t === 'agent_thought_chunk') {
    const c = u.content;
    const txt = c && (typeof c === 'string' ? c : c.text);
    if (txt) {
      // 片段归到当前这一段思考里；中间隔过工具调用就是新的一段
      thoughtSegFor(bot).text += txt;
      bot.thought += txt; // 总量留着给折叠统计和旧逻辑看
      // 一轮几十个碎片，统一交给帧内合并：
      // 首次插入折叠条，之后只改文字（updateThought 里判断长度才写）
      schedulePaint(node, bot, 'struct');
    }
    return;
  }

  if (t === 'agent_message_chunk') {
    const txt = u.content && (u.content.text || (u.content.type === 'text' ? u.content.text : ''));
    if (txt) {
      endThoughts(bot);
      bot.content += txt;
      schedulePaint(node, bot, 'md');
    }
    return;
  }

  if (t === 'tool_call') {
    const tid = u.toolCallId || '';
    if (tid) S.lastToolCallId = tid;
    endThoughts(bot);
    // 同一个 toolCallId 引擎会推好几帧（in_progress → pending），
    // 以前每帧都 push 一条，界面上就会出现两张一模一样的命令卡。
    const hit = tid ? bot.tools.find((x) => x.id === tid) : null;
    const tgt = hit || {
      id: tid || 'tool_' + bot.tools.length,
      name: '',
      cmd: '',
      input: '',
      output: '',
      done: false,
      failed: false,
      open: false,
    };
    applyToolMeta(tgt, u);
    if (!hit) {
      bot.tools.push(tgt);
      bot.segs.push({ kind: 'tool', tool: tgt });
      S.pendingTools++;
    }
    schedulePaint(node, bot, 'struct');
    return;
  }

  if (t === 'tool_call_update') {
    if (u.toolCallId) S.lastToolCallId = u.toolCallId;
    const hit = bot.tools.find((x) => x.id === (u.toolCallId || ''));
    if (hit) {
      applyToolMeta(hit, u);
      const st = String(u.status || '').toLowerCase();
      // 只有终态才有真结果：中途的 content 是参数 JSON 的流式碎片
      if (st === 'completed' || st === 'failed') {
        const out = toolOutText(u);
        if (out) hit.output = out;
        if (!hit.done) S.pendingTools = Math.max(0, S.pendingTools - 1);
        hit.done = true;
        hit.failed = st === 'failed';
      } else if (u.status === 'in_progress') {
        hit.done = false;
      }
    }
    schedulePaint(node, bot, 'struct');
    return;
  }

  // 工具要权限：不处理的话整轮会一直卡住
  if (t === 'interruption_request') {
    askPermission(u, bot, node);
    return;
  }

  // 上下文用量 / 本轮积分：引擎在每轮末尾推一条，顺便当作"还活着"的心跳
  if (t === 'usage_update') {
    if (typeof u.used === 'number') bot.used = u.used;
    if (typeof u.size === 'number') bot.size = u.size;
    const cr = pickCredits(u._meta);
    if (cr != null) bot.credits = cr;
    renderFoot(node, bot);
    return;
  }

  if (t === 'session_end') {
    bot.typing = false;
    schedulePaint(node, bot, 'struct');
  }
}

/** 从 usage_update 的 _meta 里取本轮消耗的积分（wb 用积分计费，token 感知太弱）。 */
function pickCredits(meta) {
  if (!meta || typeof meta !== 'object') return null;
  const raw = meta['codebuddy.ai/requestCredits'];
  if (raw == null) return null;
  if (typeof raw === 'number') return raw;
  if (typeof raw === 'string' && raw.trim() !== '' && !isNaN(Number(raw))) return Number(raw);
  if (typeof raw === 'object') {
    let sum = 0;
    let any = false;
    for (const v of Object.values(raw)) {
      if (typeof v === 'number') {
        sum += v;
        any = true;
      }
    }
    return any ? sum : null;
  }
  return null;
}

/** 一条机器人消息底部的收尾信息：耗时 + 积分（没有积分就退化成上下文占比）。 */
function renderFoot(node, m) {
  if (!node || !node.foot) return;
  const bits = [];
  if (m.ms != null) {
    const sec = m.ms / 1000;
    bits.push('⏱ ' + (sec < 10 ? sec.toFixed(1) : Math.round(sec)) + 's');
  }
  if (m.credits != null) {
    const c = m.credits;
    bits.push('消耗 ' + (Number.isInteger(c) ? c : c.toFixed(2)) + ' 积分');
  }
  if (m.used && m.size) {
    bits.push('上下文 ' + Math.round((m.used / m.size) * 100) + '%');
  }
  // 文本单独放一个 span，别直接写 foot.textContent —— 那样会把后面的
  // 复制按钮一起清掉，而 node.copyBtn 还留着引用，按钮就再也不出现了。
  if (!node.footMeta) {
    node.footMeta = document.createElement('span');
    node.footMeta.className = 'foot-meta';
    node.foot.appendChild(node.footMeta);
  }
  node.footMeta.textContent = bits.join(' · ');

  // 整条消息的复制入口。放这里是因为它跟耗时/积分同一行，不额外占高度。
  if (!node.copyBtn) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'msg-copy';
    btn.textContent = '复制';
    btn.onclick = (ev) => {
      ev.stopPropagation();
      const txt = (m && m.content) || '';
      if (!txt) return;
      if (legacyCopy(txt)) flashCopied(btn);
      else copyText(txt).then((ok) => (ok ? flashCopied(btn) : toast('复制失败')));
    };
    node.copyBtn = btn;
    node.foot.appendChild(btn);
  }
  node.foot.classList.remove('hidden');
}

const PERM_LABEL = {
  allow: '允许',
  allowAll: '本会话内都允许',
  deny: '拒绝',
  rejectAndExitPlan: '拒绝并退出计划模式',
};

/* ---------- 工具授权（服务端反向 JSON-RPC 请求） ---------- */
const permQueue = [];

function onPermissionRequest(obj) {
  const p = obj.params || {};
  const tc = p.toolCall || {};
  const tool = (tc._meta && tc._meta['codebuddy.ai/toolName']) || tc.title || '';
  // AskUserQuestion 会另开提问面板。这里只是工具执行前的权限门禁，
  // 再弹一次「需要授权」等于让用户连点两次，直接静默放行。
  if (tool === 'AskUserQuestion') {
    acpReply(obj.id, { outcome: { outcome: 'selected', optionId: 'allow' } }).catch(() => {});
    return;
  }
  permQueue.push(obj);
  if (permQueue.length === 1) showNextPerm();
}

function showNextPerm() {
  const req = permQueue[0];
  if (!req) return;
  const p = req.params || {};
  const tc = p.toolCall || {};
  const tool =
    (tc._meta && tc._meta['codebuddy.ai/toolName']) || tc.title || '工具';

  sheetLock = 'perm';
  openSheet('需要授权', (b) => {
    const d = document.createElement('div');
    d.className = 'perm-reason';
    d.textContent = `${tool} 请求执行操作`;
    b.appendChild(d);

    if (tc.rawInput) {
      let txt;
      try {
        txt = typeof tc.rawInput === 'string' ? tc.rawInput : JSON.stringify(tc.rawInput, null, 2);
      } catch {
        txt = String(tc.rawInput);
      }
      const pre = document.createElement('pre');
      pre.className = 'perm-input';
      pre.textContent = txt.slice(0, 600);
      b.appendChild(pre);
    }

    const opts = Array.isArray(p.options) && p.options.length
      ? p.options
      : [{ optionId: 'allow', name: '允许' }, { optionId: 'reject', name: '拒绝' }];

    for (const o of opts) {
      const kind = o.kind || '';
      const danger = kind.indexOf('reject') === 0 || o.optionId === 'deny';
      b.appendChild(
        row(o.name || PERM_LABEL[o.optionId] || o.optionId, '', false, async () => {
          sheetLock = null;
          closeSheet(true);
          await acpReply(req.id, { outcome: { outcome: 'selected', optionId: o.optionId } });
          permQueue.shift();
          showNextPerm();
        }, danger ? 'danger' : ''),
      );
    }
  });
}

/**
 * 回应服务端发起的请求（不是新请求，不能走 acp()，它会给新 id）。
 *
 * 引擎侧 handlePost 的校验很硬，三条都满足才认：
 *   1) Accept 必须同时含 application/json 和 text/event-stream（只给一个会 406）
 *   2) Content-Type 必须 application/json（否则 415）
 *   3) acp-connection-id 必须对得上已建立的连接（否则 404 / 409）
 * 所以这些头不能省。回包失败以前是完全静默的 —— 面板关了、对话卡死、什么都不显示，
 * 现在至少把状态码抛出去。成功时不去读 body：引擎对回包可能挂着流不结束，读了会卡住。
 */
async function acpReply(id, result) {
  const headers = {
    'Content-Type': 'application/json',
    Accept: 'application/json, text/event-stream',
  };
  if (S.cid) headers['acp-connection-id'] = S.cid;
  const ctl = new AbortController();
  const timer = setTimeout(() => ctl.abort(), 10000);
  const t0 = Date.now();
  try {
    const r = await gatewayFetch('/api/v1/acp', {
      method: 'POST',
      headers,
      body: JSON.stringify({ jsonrpc: '2.0', id, result }),
      signal: ctl.signal,
    });
    if (!r.ok) {
      let msg = 'HTTP ' + r.status;
      try {
        const j = JSON.parse(await r.text());
        if (j.error && j.error.message) msg = j.error.message;
      } catch {}
      diag(`reply id=${JSON.stringify(id)} HTTP ${r.status} cid=${S.cid || '空'} ${msg}`);
      throw new Error(msg);
    }
    diag(`reply id=${JSON.stringify(id)} ok HTTP ${r.status} ${Date.now() - t0}ms`);
    return true;
  } catch (e) {
    const msg = e && e.name === 'AbortError' ? '回传超时' : (e && e.message) || String(e);
    diag(`reply id=${JSON.stringify(id)} FAIL ${msg}`);
    throw new Error(msg);
  } finally {
    clearTimeout(timer);
  }
}

/** 把前端的关键动作写到 App 私有目录的 diag-events.log，真机上卡住时靠它定位 */
function diag(msg) {
  try {
    gatewayFetch('/_diag', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ length: String(msg).length }),
    }).catch(() => {});
  } catch {}
}

function askPermission(u, bot, node) {
  sheetLock = 'perm';
  openSheet('需要授权', (b) => {
    const d = document.createElement('div');
    d.className = 'perm-reason';
    d.textContent = (u.toolName ? u.toolName + '：' : '') + (u.reason || 'Agent 请求执行操作');
    b.appendChild(d);

    if (u.toolInput) {
      let txt;
      try {
        txt = typeof u.toolInput === 'string' ? u.toolInput : JSON.stringify(u.toolInput, null, 2);
      } catch {
        txt = String(u.toolInput);
      }
      const pre = document.createElement('pre');
      pre.className = 'perm-input';
      pre.textContent = txt.slice(0, 600);
      b.appendChild(pre);
    }

    const opts = Array.isArray(u.options) && u.options.length ? u.options : ['allow', 'deny'];
    for (const o of opts) {
      b.appendChild(
        row(PERM_LABEL[o] || o, '', false, async () => {
          sheetLock = null;
          closeSheet(true);
          await resolveInterruption(u, o);
        }, o === 'deny' || o === 'rejectAndExitPlan' ? 'danger' : ''),
      );
    }
  });
}

async function resolveInterruption(u, decision) {
  try {
    await acp('_codebuddy.ai/resolveInterruption', {
      sessionId: S.sid,
      toolCallId: S.lastToolCallId || u.interruptionId,
      interruptionId: u.interruptionId,
      decision,
    });
  } catch (e) {
    toast('授权失败：' + e.message);
  }
}

/**
 * 停止当前这一轮。
 *
 * 顺序很重要：
 *   ① 界面立刻恢复（用户感知 0 延迟，实测 3ms）
 *   ② 发 `session/cancel` **通知**，让引擎自己收尾（实测 1 秒回到 idle）
 *   ③ 只有引擎 8 秒还没停，才断开本地流（直接 abort 会毁掉服务端的
 *      prompt 流水线，之后整个会话都发不出消息）
 */
function stop() {
  const sid = S.sid;
  const ctl = S.curAcp;

  setBusy(false);
  S.userStopped = true;

  if (!sid) {
    if (ctl) {
      try {
        ctl.abort();
      } catch {}
    }
    return;
  }
  askEngineCancel();

  if (!ctl) return;
  setTimeout(() => {
    // 只有「还是这一轮在跑」才兜底断开；用户已经发下一条就别动
    if (S.curAcp !== ctl) return;
    S.curAcp = null;
    S.needNewSession = true; // 被强行掐断，引擎侧这个会话可能已经不可用
    try {
      ctl.abort();
    } catch {}
  }, 8000);
}

/* ============ 状态 ============ */
function setBusy(on) {
  S.streaming = on;
  $('btn-send').classList.toggle('hidden', on);
  $('btn-stop').classList.toggle('hidden', !on);
  $('btn-send').disabled = on || !$('input').value.trim();
}

function setOffline() {
  const c = $('conn-dot');
  c.classList.add('off');
  c.querySelector('span').textContent = '未连接';
}
function setOnline() {
  const c = $('conn-dot');
  c.classList.remove('off');
  c.querySelector('span').textContent = '已连接';
}

/* ============ 回到前台自愈 ============ */
/**
 * 压后台之后可能是三种状态，回来时统一体检一次：
 *   1) 一切正常 —— 只是流断了，重建 ACP 连接；
 *   2) 引擎被 LMK 单独带走 —— 后端看护会把它拉回来，这里等几秒；
 *   3) ACP 连接已僵死 —— 丢掉旧 connectionId 重新握手，再把当前会话挂回去。
 * 不做这一步的话，用户切回来发消息会直接报「会话失效」，只能自己新建对话。
 */
let resuming = false;
let hiddenAt = 0;
/** 最近一次从 prompt 流里读到数据的时刻（全局，好让前后台切换能重置它） */
let streamSeenAt = 0;

async function engineHealthy() {
  try {
    const r = await gatewayFetch('/api/v1/health', { cache: 'no-store' });
    return r.ok || r.status === 401;
  } catch (e) {
    return false;
  }
}

async function resumeCheck() {
  if (resuming || S.streaming) return;
  resuming = true;
  try {
    // 只是下拉通知栏、切个一瞬的窗口：别重建连接（重建会重放会话、界面跳一下）
    const away = hiddenAt ? Date.now() - hiddenAt : 0;
    if (away > 0 && away < 15000) {
      if (await engineHealthy()) setOnline();
      else setOffline();
      return;
    }
    if (!(await engineHealthy())) {
      setOffline();
      diag('回到前台：引擎没响应，等看护把它拉起来');
      const until = Date.now() + 30000;
      let ok = false;
      while (Date.now() < until) {
        await new Promise((r) => setTimeout(r, 1500));
        if (await engineHealthy()) {
          ok = true;
          break;
        }
      }
      if (!ok) {
        setOffline();
        toast('引擎没回来，去「环境」页点一下重启');
        return;
      }
    }
    const had = S.cid;
    S.cid = null;
    S.attached = false;
    await acpConnect();
    if (S.sid) await attachSession(S.sid);
    setOnline();
    if (had) diag('回到前台：已重建 ACP 连接');
    // 后台这段时间引擎可能已经把那轮跑完了：拉一次历史把结果补进界面，
    // 否则用户回来只看到最后一条是自己发的，以为任务丢了。
    if (S.sid && !S.streaming) {
      try {
        await openSession(S.sid);
      } catch {}
    }
  } catch (e) {
    setOffline();
    diag('回到前台重连失败：' + ((e && e.message) || e));
  } finally {
    resuming = false;
  }
}

document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'hidden') {
    hiddenAt = Date.now();
    return;
  }
  // 系统可能把 JS 冻了几分钟：回前台先把计时归零，
  // 否则看门狗第一拍就会把"后台时长"当成"流僵死"。
  streamSeenAt = Date.now();
  resumeCheck();
});

/* ============ 抽屉 ============ */
function openDrawer() {
  $('drawer').classList.add('open');
  $('scrim').classList.add('show');
  loadSessions();
}
function closeDrawer() {
  $('drawer').classList.remove('open');
  $('scrim').classList.remove('show');
}

/* ============ 底部弹层 ============ */
/* ============ 虚拟屏 ============ */
/**
 * 页面只跟本地 LocalServer 的 /_vscreen 打交道，token 留在后端。
 * 服务是按需起的：启动 -> 建屏 -> 截图；画面点一下就换算成真实像素坐标发 tap。
 */
let vsInfo = null;
let vsBusy = false;

async function vsJson(path, method) {
  try {
    const r = await gatewayFetch(path, { method: method || 'GET', cache: 'no-store' });
    const txt = await r.text();
    try {
      return JSON.parse(txt);
    } catch (e) {
      return { ok: false, error: txt.slice(0, 160) || ('HTTP ' + r.status) };
    }
  } catch (e) {
    return { ok: false, error: String((e && e.message) || e) };
  }
}

function vsSays(t) {
  const el = $('vs-state');
  if (el) el.textContent = t;
}

function openVScreenSheet() {
  vsInfo = null;
  openSheet('虚拟屏', (b) => {
    b.innerHTML =
      '<div class="vs-wrap">' +
      '<div id="vs-state" class="env-hint">读取状态…</div>' +
      '<div id="vs-shot" class="vs-shot"><div class="vs-none">还没画面</div></div>' +
      '<div class="vs-row">' +
      '<button id="vs-go" class="ghost-btn">启动</button>' +
      '<button id="vs-stop" class="ghost-btn">停止</button>' +
      '<button id="vs-refresh" class="ghost-btn">刷新画面</button>' +
      '</div>' +
      '<div class="vs-row">' +
      '<button class="ghost-btn vs-key" data-k="BACK">返回</button>' +
      '<button class="ghost-btn vs-key" data-k="HOME">主页</button>' +
      '<button class="ghost-btn vs-key" data-k="APP_SWITCH">任务</button>' +
      '</div>' +
      '<div class="vs-row">' +
      '<input id="vs-cmp" class="vs-cmp" placeholder="com.android.settings/.Settings">' +
      '<button id="vs-launch" class="ghost-btn">启动应用</button>' +
      '</div>' +
      '</div>';
    $('vs-go').onclick = () => vsStart();
    $('vs-stop').onclick = () => vsStop();
    $('vs-refresh').onclick = () => vsShot();
    $('vs-launch').onclick = () => vsLaunch();
    const keys = b.querySelectorAll('.vs-key');
    for (let i = 0; i < keys.length; i++) {
      keys[i].onclick = () => vsKey(keys[i].getAttribute('data-k'));
    }
  });
  vsStateRefresh();
}

function vsDrawState() {
  const s = vsInfo;
  if (!s || !$('vs-state')) return;
  if (s.running) {
    vsSays('运行中 · display ' + s.displayId + ' · 端口 ' + s.port + ' · 权限 ' + (s.level || '?'));
  } else if (s.priv) {
    vsSays('未启动 · 有特权通道（' + (s.level || '?') + '），可以直接启动');
  } else {
    vsSays('未启动 · 没有特权通道：需要 root、已激活的 Shizuku，或已连接的无线 ADB');
  }
}

async function vsStateRefresh() {
  vsInfo = await vsJson('/_vscreen');
  if (!$('vs-state')) return null;
  vsDrawState();
  if (vsInfo && vsInfo.running) vsShot();
  return vsInfo;
}

async function vsStart() {
  if (vsBusy) return;
  vsBusy = true;
  vsSays('正在启动（第一次要释放 jar，稍等）…');
  const r = await vsJson('/_vscreen/start', 'POST');
  vsBusy = false;
  if (!$('vs-state')) return;
  if (!r || !r.ok) {
    vsSays('启动失败：' + ((r && r.error) || '未知错误'));
    return;
  }
  await vsStateRefresh();
}

async function vsStop() {
  const r = await vsJson('/_vscreen/stop', 'POST');
  if (!$('vs-state')) return;
  if (!r || !r.ok) {
    vsSays('停止失败：' + ((r && r.error) || '未知错误'));
    return;
  }
  const box = $('vs-shot');
  if (box) box.innerHTML = '<div class="vs-none">已停止</div>';
  vsInfo = null;
  vsDrawState();
  vsSays('已停止');
}

async function vsShot() {
  const box = $('vs-shot');
  if (!box) return;
  try {
    const response = await gatewayFetch('/_vscreen/see?w=700&q=72');
    if (!response.ok) throw new Error('截图失败');
    const img = new Image();
    const src = URL.createObjectURL(await response.blob());
    img.alt = '虚拟屏画面';
    img.onclick = (ev) => vsTapAt(ev, img);
    img.onload = () => URL.revokeObjectURL(src);
    img.onerror = () => {
      URL.revokeObjectURL(src);
      box.textContent = '暂时没有虚拟屏画面';
    };
    img.src = src;
    box.replaceChildren(img);
  } catch (_) {
    box.textContent = '截图失败，请检查服务状态';
  }
}

/** 页面上是等比缩小的图，点按要换算回屏的真实像素。 */
async function vsTapAt(ev, img) {
  const r = img.getBoundingClientRect();
  if (!r.width || !r.height) return;
  const st = await vsJson('/_vscreen/status');
  const dw = st && st.width ? st.width : img.naturalWidth;
  const dh = st && st.height ? st.height : img.naturalHeight;
  const x = Math.round(((ev.clientX - r.left) / r.width) * dw);
  const y = Math.round(((ev.clientY - r.top) / r.height) * dh);
  await vsJson('/_vscreen/tap?x=' + x + '&y=' + y, 'POST');
  setTimeout(vsShot, 320);
}

async function vsKey(code) {
  await vsJson('/_vscreen/key?code=' + encodeURIComponent(code), 'POST');
  setTimeout(vsShot, 320);
}

async function vsLaunch() {
  const inp = $('vs-cmp');
  const cmp = inp && inp.value.trim();
  if (!cmp) {
    toast('先填包名/Activity');
    return;
  }
  const r = await vsJson('/_vscreen/launch?cmp=' + encodeURIComponent(cmp), 'POST');
  if ($('vs-state') && r && r.ok === false) toast('启动失败：' + (r.error || ''));
  setTimeout(vsShot, 900);
}

function openSheet(title, build) {
  // 先收键盘：否则弹层下半部分会被输入法挡掉，选项点不到
  const ae = document.activeElement;
  if (ae && ae.blur) ae.blur();

  $('sheet-title').textContent = title;
  const body = $('sheet-body');
  body.innerHTML = '';
  build(body);
  $('sheet').classList.add('open');
  $('sheet-scrim').classList.add('show');
}
/**
 * 提问 / 授权面板显示期间不允许随手关掉：
 * 关掉面板不等于回了包，服务端会一直等这一次请求，整轮对话就卡死在那儿。
 * 要走就先在面板里选一个出口（选项 / 跳过 / 拒绝）。
 */
let sheetLock = null;

function closeSheet(force) {
  // 注意 must be `force === true`：onclick 直接绑了 closeSheet，
  // 点击时第一个参数是事件对象（truthy），写 if (force) 等于永远放行。
  if (sheetLock && force !== true) {
    toast(sheetLock === 'ask' ? '请先回答或跳过这个问题' : '请先选择允许或拒绝');
    return;
  }
  $('sheet').classList.remove('open');
  $('sheet-scrim').classList.remove('show');
}

function row(label, desc, on, cb, cls) {
  const b = document.createElement('button');
  b.className = 'opt-row' + (on ? ' on' : '') + (cls ? ' ' + cls : '');
  b.innerHTML =
    `<span class="nm">${esc(label)}</span>` +
    (desc ? `<span class="ds">${esc(desc)}</span>` : '') +
    (on ? '<span class="ck">✓</span>' : '');
  b.onclick = cb;
  return b;
}

/** 模型 / 思考深度 / 权限模式 选择器 */
/* 服务端返回的选项名是英文，这里给中文显示名（找不到就用原名） */
const LABEL_CN = {
  thought_level: {
    minimal: '最少',
    low: '低',
    medium: '中',
    high: '高',
    xhigh: '很高',
    max: '最大',
    enabled: '模型默认',
    disabled: '关闭',
  },
  mode: {
    default: '每次询问',
    acceptEdits: '自动接受改文件',
    plan: '只读规划',
    auto: '智能判断',
    dontAsk: '不再询问',
    bypassPermissions: '全部放行',
    fullAccess: '完全控制',
    delegate: '交给上级会话',
  },
};

function labelOf(sectionId, it) {
  const m = LABEL_CN[sectionId];
  return (m && m[it.value]) || it.name || it.value;
}

async function openSettingsSheet() {
  let opts = S.cfgOpts.length ? S.cfgOpts : cachedCfgs();
  if (!opts.length) {
    openSheet('模型', (b) => {
      b.innerHTML = '<div class="s-none">正在读取模型列表…</div>';
    });
    try {
      await ensureSession();
      opts = S.cfgOpts;
    } catch {}
  }

  openSheet('模型与参数', (b) => {
    const secs = [
      ['model', '模型'],
      ['thought_level', '思考深度'],
      ['mode', '权限模式'],
    ];
    let any = false;
    for (const [id, label] of secs) {
      const o = opts.find((x) => x.id === id);
      if (!o || !Array.isArray(o.options)) continue;
      any = true;
      const h = document.createElement('div');
      h.className = 's-sec';
      h.textContent = label;
      b.appendChild(h);
      const cur = currentValueOf(id);
      for (const it of o.options) {
        // 模型那条右侧的 x0.79 是费用倍率，有用；
        // 思考和权限的说明是整段英文，手机上只会把行撑得很高，不显示
        const desc = id === 'model' ? it.description || '' : '';
        b.appendChild(
          row(labelOf(id, it), desc, it.value === cur, async () => {
            await setConfig(id, it.value);
            closeSheet();
          }),
        );
      }
    }
    if (!any) b.innerHTML = '<div class="s-none">服务端未返回可配置项</div>';
  });
}

/** 单个会话的更多操作 */
function openSessionActions(s) {
  openSheet('会话', (b) => {
    const h = document.createElement('div');
    h.className = 's-sec';
    h.textContent = s.name;
    b.appendChild(h);

    const inp = document.createElement('input');
    inp.className = 'rename-input';
    inp.value = s.name || '';
    inp.placeholder = '输入新名称';
    b.appendChild(inp);

    b.appendChild(
      row('保存名称', '', false, async () => {
        const v = inp.value.trim();
        if (!v) return;
        await renameSession(s.id, v);
        closeSheet();
        toast('已重命名');
      }),
    );

    let armed = false;
    const del = row('删除会话', '', false, async () => {
      if (!armed) {
        armed = true;
        del.querySelector('.nm').textContent = '再点一次确认删除';
        del.classList.add('danger');
        return;
      }
      await deleteSession(s.id);
      closeSheet();
      toast('已删除');
    }, 'danger');
    b.appendChild(del);
  });
}

let toastTimer = null;
function toast(msg) {
  const el = $('toast');
  el.textContent = msg;
  el.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove('show'), 1800);
}

/* ============ 输入框 ============ */
function autoGrow() {
  const t = $('input');
  t.style.height = 'auto';
  t.style.height = Math.min(t.scrollHeight, 132) + 'px';
  syncSendState();
}

/** 有文字或只有一个附件都能发；正在流式输出时一律禁用 */
function syncSendState() {
  const t = $('input');
  const has = !!(t.value.trim() || (S.attach && S.attach.length) || (S.pickSkills && S.pickSkills.length));
  $('btn-send').disabled = !has || S.streaming;
}

/* ============ 连接信息 ============ */
/**
 * 内置引擎没有"填地址"这一步了，这里只显示事实：
 * 本地服务端口、引擎地址、特权通道、当前层级。
 * 想重来一遍就点「重新连接」（会重新拉起引擎并重新登录）。
 */
async function openConnSheet() {
  openSheet('连接与诊断', (b) => {
    b.innerHTML = '<div class="s-none">读取中…</div>';
  });
  let c = {};
  try {
    c = await (await gatewayFetch('/_cfg', { cache: 'no-store' })).json();
  } catch (e) {
    c = { error: e.message || String(e) };
  }
  const b = $('sheet-body');
  if (!b || !b.isConnected) return;
  b.innerHTML = '';

  const sec = (t) => {
    const h = document.createElement('div');
    h.className = 's-sec';
    h.textContent = t;
    b.appendChild(h);
  };

  sec('本地服务');
  b.appendChild(row('界面端口', String(c.localPort || '—'), false, () => {}));
  b.appendChild(row('引擎', (c.host || '—') + ':' + (c.port || '—'), false, () => {}));
  b.appendChild(row('状态', c.error ? '读不到：' + c.error : (c.connected ? '已登录' : '未登录'), !!c.connected, () => {}));

  sec('特权通道（am / pm / settings 走这里）');
  b.appendChild(row('通道', c.priv || '—', !!(c.canPriv), () => {}));
  b.appendChild(row('能力', c.canPriv ? '可执行需要系统权限的命令' : '只有应用自身权限', false, () => {}));

  sec('操作');
  b.appendChild(row('重新连接', '重启引擎并重新登录', false, async () => {
    closeSheet();
    toast('正在重新连接…');
    S.cid = null;
    await boot(true);
  }));
  b.appendChild(row('查看环境与日志', '', false, () => {
    closeSheet();
    openEnvSheet();
  }));
}

/* ============ 视图 ============ */
/** 启动阶段的全屏状态：这是本地内置引擎，没有"填地址"这一步，只有"起没起来"。 */
function bootState(text) {
  const t = $('boot-text');
  if (t && text) t.textContent = text;
}
function showWebAccess(message) {
  $('boot').classList.remove('hidden');
  $('app').classList.add('hidden');
  $('boot-retry').classList.add('hidden');
  $('boot-hint').classList.add('hidden');
  $('web-access').classList.remove('hidden');
  bootState(message);
}
function bootError(msg, hint) {
  if (!webKey) return;
  $('boot').classList.remove('hidden');
  $('app').classList.add('hidden');
  bootState('启动失败');
  const h = $('boot-hint');
  if (h) {
    h.textContent = (msg || '') + (hint ? '\n' + hint : '');
    h.classList.remove('hidden');
  }
  const r = $('boot-retry');
  if (r) r.classList.remove('hidden');
}
function showApp() {
  $('boot') && $('boot').classList.add('hidden');
  $('app').classList.remove('hidden');
}

/* ============ 启动 ============ */
/* 引擎是打进包里的，配置由 App 启动时自己写进 SharedPreferences，
   所以这里没有"填服务地址"这一步：等它起来就行。
   起来慢是常态（解包 node + 起进程要几秒），所以轮询而不是一次判定。 */
const BOOT_WAIT_MS = 45000;

async function waitLocalConfig(deadline) {
  for (;;) {
    try {
      const cfg = await (await gatewayFetch('/_cfg', { cache: 'no-store' })).json();
      if (cfg.host && cfg.hasPassword) return cfg;
    } catch {
      /* 本地服务还没起来 */
    }
    if (!webKey || Date.now() > deadline) return null;
    await new Promise((r) => setTimeout(r, 700));
  }
}

async function boot(reconnect) {
  if (!webKey) return showWebAccess('连接 WorkBuddy');
  $('web-access').classList.add('hidden');
  loadPrefs();
  if (!S.cfgOpts.length) setConfigOptions(cachedCfgs());
  renderModelLabel();

  $('boot').classList.remove('hidden');
  $('app').classList.add('hidden');
  $('boot-retry').classList.add('hidden');
  $('boot-hint').classList.add('hidden');
  bootState('正在启动…');

  const cfg = await waitLocalConfig(Date.now() + BOOT_WAIT_MS);
  if (!cfg) {
    bootError('本地引擎没起来', '内置引擎启动失败时，设置 → 环境 里能看到原因；重试会重新拉起一次。');
    return;
  }

  // 工作目录靠 host 判断（127.0.0.1 = 本机引擎），先记下来
  S_HOST = cfg.host || '';
  bootState('正在连接引擎…');

  // token 是懒创建的，即使刚起来 /_cfg 也可能 connected=false，主动打一次接口把登录跑起来
  try {
    const r = await gatewayFetch('/api/v1/health');
    if (r.status === 401 || r.status === 403) throw new Error('登录被拒绝');
    if (!r.ok) throw new Error('HTTP ' + r.status);
    setOnline();
  } catch (e) {
    setOffline();
    bootError('连不上引擎：' + (e.message || '未知错误'), '这通常是引擎启动后立刻退出。环境页里能看到退出原因。');
    return;
  }

  showApp();

  // 连上了但还没登录过账号，先把登录引导顶上来（把探测到的原因一起带进去）
  const ap = await authProbe();
  if (!ap.ok && !ap.unknown) showLogin(ap);

  if (reconnect) {
    S.sid = null;
    S.msgs = [];
    S.title = '新对话';
  }
  renderChat();
  await loadSessions();
}

/* ============ 事件绑定 ============ */
$('btn-menu').onclick = openDrawer;
$('btn-close').onclick = closeDrawer;
$('scrim').onclick = closeDrawer;
$('btn-new').onclick = newSession;
$('btn-send').onclick = send;
$('btn-stop').onclick = stop;
$('btn-attach').onclick = () => $('f-attach').click();
$('btn-slash').onclick = () => openSkillPick();
$('f-attach').onchange = async (e) => {
  const fs = e.target.files ? Array.from(e.target.files) : [];
  e.target.value = '';
  if (fs.length) await addAttachFiles(fs);
};
$('title-wrap').onclick = openSettingsSheet;
$('sheet-close').onclick = closeSheet;
$('sheet-scrim').onclick = closeSheet;

$('btn-env').onclick = () => {
  closeDrawer();
  openEnvSheet();
};

$('btn-vscreen').onclick = () => {
  closeDrawer();
  openVScreenSheet();
};

$('btn-adb').onclick = () => {
  closeDrawer();
  openAdbSheet();
};

$('btn-memory').onclick = () => {
  closeDrawer();
  openMemorySheet();
};

$('btn-skills').onclick = () => {
  closeDrawer();
  openSkillsSheet();
};

$('btn-settings').onclick = () => {
  closeDrawer();
  openConnSheet();
};

$('web-unlock').onclick = () => {
  const field = $('web-key');
  const key = field.value.trim();
  field.value = '';
  if (!/^[a-f0-9]{64}$/.test(key)) return showWebAccess('请输入完整的控制台口令');
  webKey = key;
  boot(true);
};
$('web-key').addEventListener('keydown', (event) => {
  if (event.key === 'Enter' && !event.isComposing) $('web-unlock').click();
});
$('boot-retry').onclick = () => {
  boot(true);
};

$('input').addEventListener('input', autoGrow);
$('input').addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault();
    send();
  }
});

$('chat').addEventListener('scroll', () => {
  const c = $('chat');
  S.autoScroll = c.scrollHeight - c.scrollTop - c.clientHeight < 60;
});

/* ── 键盘弹出时把对话顶上去 ──────────────────────────────────
   Android 走 adjustResize，键盘一弹 WebView 自身高度就缩，innerHeight
   跟着变小；但滚动位置不会自动跟随，结果是最新那几条被键盘盖住，
   看起来像"输入法挡住了对话"。
   这里在视口尺寸变化后把聊天区重新贴到底部；如果用户已经往上翻
   （S.autoScroll=false），就不打扰他，保持他正在看的位置。 */
(function bindKeyboardFollow() {
  const input = $('input');
  let stick = true;

  const jump = () => {
    if (!stick) return;
    const chat = $('chat');
    const prev = chat.style.scrollBehavior;
    chat.style.scrollBehavior = 'auto'; // 平滑滚动在缩高的瞬间会拖后腿
    chat.scrollTop = chat.scrollHeight;
    chat.style.scrollBehavior = prev;
    S.autoScroll = true;
  };

  // 键盘动作之前先记住用户当时是不是停在底部。
  // 不能只听 focus：输入框一直保持焦点时（键盘收起再弹出），focus 不再触发，
  // 记录的会是上一轮的旧值，结果手动翻上去也会被硬拽回底部。实测踩过。
  // 改成捕获 手指按下 / focusin / keydown，每次交互都重新记一次。
  const mark = () => { stick = S.autoScroll; };
  const composer = document.querySelector('.composer');
  ['pointerdown', 'touchstart', 'focusin', 'keydown'].forEach((ev) => {
    (composer || input).addEventListener(ev, mark, true);
  });

  const onViewport = () => requestAnimationFrame(jump);
  window.addEventListener('resize', onViewport);
  if (window.visualViewport) {
    window.visualViewport.addEventListener('resize', onViewport);
  }
  // 键盘动画约 200~300ms，结束后补几次，确保真的贴到底
  input.addEventListener('focus', () => {
    [80, 200, 380, 560].forEach((ms) => setTimeout(jump, ms));
  });
})();

/* ============================================================
   账号登录
   引擎带的是全新的 HOME，第一次装（或换手机）必然是未登录，
   发消息会被服务端直接拒掉（Authentication required）。
   这里先查状态，没登录就弹引导层：点"打开登录页"把授权页交给
   系统浏览器 —— 引擎自己在后台轮询授权结果，不需要回调地址，
   所以浏览器里登完回来，这边轮询到已登录就自动收掉引导层。

   ★ 为什么要把 loginError / loginMethods 显示出来（1.5.14）：
   引擎在未登录时会把这两样一起返回，是判断"为什么登不进去"的
   唯一线索（比如账号其实属于企业域名站，在国内站怎么登都不算数）。
   以前前端只取 authenticated，其余全丢，用户永远只能看到
   "还没登录成功，稍等几秒再试"，等于没有信息 —— 装到别人手机上
   出问题就只能靠猜。
   ============================================================ */

/**
 * 查账号登录状态，返回结构化结果而不是 boolean。
 *   { ok:true, account }                    已登录
 *   { ok:false, why, methods }              确认未登录，why 是引擎给的原因
 *   { ok:false, unknown:true, why }          查询本身失败（引擎没起 / 代理断了）
 * "问不到"不等于"没登录"，所以单独标 unknown，别在这里武断返回 true 把问题藏掉。
 */
async function authProbe() {
  try {
    const r = await gatewayFetch('/api/v1/auth/account/status', { cache: 'no-store' });
    if (!r.ok) return { ok: false, why: '状态接口 HTTP ' + r.status };
    const j = await r.json();
    const d = j.data || j;
    if (d.authenticated === true) return { ok: true, account: d.account || {} };
    return {
      ok: false,
      why: d.loginError || '引擎还没有拿到账号凭证',
      methods: Array.isArray(d.loginMethods) ? d.loginMethods : [],
    };
  } catch (e) {
    return { ok: false, unknown: true, why: '查询登录状态失败：' + (e.message || e) };
  }
}

let loginTimer = null;
/** 最近一次探测结果，诊断区就从它渲染 */
let loginInfo = null;

const LOGIN_SITE_LABEL = {
  internal: '国内站',
  external: '国际站',
  selfhosted: '企业域名',
  iOA: 'iOA',
};

/**
 * 四个站点的真实含义（从引擎 ACP initialize 的 authMethods 读出，不是猜的）：
 *   internal   → Login with WeChat           微信登录，国内个人账号走这个
 *   external   → Login with Google/Github    海外账号；国内网络基本登不通
 *   selfhosted → Login with Enterprise Domain 公司统一认证
 *   iOA        → 仅腾讯内部
 *
 * ★ 为什么必须让用户自己选（1.5.15）：
 * 引擎的 POST /account/login 接受 {method}，不传就用产品配置里的默认站点。
 * 默认站如果不是同事账号所属的那个，浏览器会打开一个他用不了的登录页 ——
 * 要么扫码扫不了，要么账号根本不在那个站。引擎侧表现为「轮询 300 秒
 * 拿不到 token」，最后只回一个兜底的 account.login.failed，
 * 用户看到的却是「我明明登过了」，双方都查不出原因。
 */
const LOGIN_SITE_HINT = {
  internal: '微信登录 · 国内账号选这个',
  external: 'Google / GitHub · 海外账号',
  selfhosted: '公司统一认证域名',
  iOA: '仅腾讯内部使用',
};

const LOGIN_SITE_ORDER = ['internal', 'external', 'selfhosted', 'iOA'];

/** 上次选的站点记在本地，下次弹层直接沿用，不用每次重选 */
let loginSite = (function () {
  try {
    const v = localStorage.getItem('ljk.loginSite');
    if (v && LOGIN_SITE_HINT[v]) return v;
  } catch {}
  return 'internal';
})();

/** 只取域名，用来在诊断里说明"浏览器被带到了哪个站" */
function urlHost(u) {
  try {
    return new URL(u).host;
  } catch {
    return String(u || '').slice(0, 60);
  }
}

/** 拼出可复制的诊断文本 —— 同事出问题时把这段发回来就够了 */
function loginDiagText() {
  const n = loginInfo || {};
  const lines = ['登录状态：未登录', '原因：' + (n.why || '还没检查过')];
  lines.push('本次选的站点：' + (LOGIN_SITE_LABEL[loginSite] || loginSite) + '(' + loginSite + ')');
  if (n.authUrl) lines.push('登录页域名：' + urlHost(n.authUrl));
  if (n.methods && n.methods.length) {
    lines.push(
      '引擎支持的站点：' +
        n.methods
          .map((m) => (LOGIN_SITE_LABEL[m.id] || m.label || m.id) + '(' + m.id + ')')
          .join('、'),
    );
  }
  if (n.authUrl === '') lines.push('登录链接：引擎没返回（authUrl 为空）');
  lines.push('检查时间：' + new Date().toLocaleString());
  return lines.join('\n');
}

function paintLoginDiag(prefix) {
  const box = document.getElementById('login-diag');
  if (!box) return;
  box.textContent = (prefix ? prefix + '\n\n' : '') + loginDiagText();
}

/** 渲染站点选择胶囊。选中哪个，下面的主按钮就用哪个站点去取登录链接 */
function paintLoginSites() {
  const box = document.getElementById('login-sites');
  if (!box) return;
  box.textContent = '';
  LOGIN_SITE_ORDER.forEach((id) => {
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'login-site' + (id === loginSite ? ' on' : '');
    b.innerHTML =
      '<span class="ls-name">' + (LOGIN_SITE_LABEL[id] || id) + '</span>' +
      '<span class="ls-hint">' + (LOGIN_SITE_HINT[id] || '') + '</span>';
    b.addEventListener('click', () => {
      loginSite = id;
      try {
        localStorage.setItem('ljk.loginSite', id);
      } catch {}
      paintLoginSites();
    });
    box.appendChild(b);
  });
  const go = document.getElementById('login-open');
  if (go) go.textContent = '用' + (LOGIN_SITE_LABEL[loginSite] || loginSite) + '登录';
}

function copyLoginDiag() {
  const t = loginDiagText();
  const ta = document.createElement('textarea');
  ta.value = t;
  ta.style.position = 'fixed';
  ta.style.top = '-1000px';
  document.body.appendChild(ta);
  ta.select();
  let ok = false;
  try {
    ok = document.execCommand('copy');
  } catch {}
  ta.remove();
  toast(ok ? '诊断信息已复制' : '复制不了，长按上面的文字手动选');
}

/**
 * @param info 传进来就直接当诊断内容（首次弹层时把探测结果带进来）
 */
function showLogin(info) {
  if (info) loginInfo = info;
  if (document.getElementById('login-mask')) {
    paintLoginDiag();
    return;
  }
  const m = document.createElement('div');
  m.id = 'login-mask';
  m.className = 'login-mask';
  m.innerHTML =
    '<div class="login-card">' +
    '<div class="login-logo">✦</div>' +
    '<div class="login-title">登录 WorkBuddy 账号</div>' +
    '<div class="login-desc">选一个跟你账号匹配的站点，登录完成后回到这里会自动检查。' +
    '站点选错的话，浏览器里能登进去，但这边永远等不到结果。</div>' +
    '<div class="login-sites" id="login-sites"></div>' +
    '<pre id="login-diag" class="login-diag"></pre>' +
    '<button id="login-open" class="login-btn">用国内站登录</button>' +
    '<button id="login-check" class="ghost-btn login-skip">我已完成登录</button>' +
    '<button id="login-copy" class="ghost-btn login-skip">复制诊断信息</button>' +
    '</div>';
  document.body.appendChild(m);
  paintLoginSites();
  $('login-open').addEventListener('click', openLogin);
  $('login-copy').addEventListener('click', copyLoginDiag);
  $('login-check').addEventListener('click', async () => {
    const p = await authProbe();
    if (p.ok) {
      closeLogin();
      toast('登录成功' + (p.account && p.account.userName ? '：' + p.account.userName : ''));
      loadSessions();
    } else {
      loginInfo = p;
      paintLoginDiag('刚查了一次，仍然是未登录。');
      toast('还没登录成功，具体原因见下面的诊断');
    }
  });
  paintLoginDiag();
}

function closeLogin() {
  const m = document.getElementById('login-mask');
  if (m) m.remove();
  if (loginTimer) {
    clearInterval(loginTimer);
    loginTimer = null;
  }
}

async function openLogin() {
  const method = loginSite || 'internal';
  try {
    const r = await gatewayFetch('/api/v1/auth/account/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      // method 决定引擎切到哪个站点取 authUrl。
      // 不传的话引擎用它配置里的默认站 —— 那个站不一定是同事账号所属的，
      // 这是上一版「浏览器能登、这边永远等不到」的根因。
      body: JSON.stringify({ method }),
    });
    let d = {};
    try {
      const j = await r.json();
      d = j.data || j;
    } catch {}
    if (!r.ok) {
      loginInfo = { why: '取登录链接失败 HTTP ' + r.status };
      paintLoginDiag();
      toast('登录链接请求被拒（HTTP ' + r.status + '）');
      return;
    }
    if (!d.authUrl) {
      // 引擎明确给了原因就照原样显示，别再笼统说"检查网络"
      loginInfo = {
        why: d.loginError
          ? '引擎拿不到登录链接：' + d.loginError
          : '引擎没返回登录链接（authUrl 为空）',
        authUrl: '',
      };
      paintLoginDiag();
      toast('拿不到登录链接');
      return;
    }
    loginInfo = {
      why: '已在浏览器打开登录页，登录后回到这里会自动检查',
      authUrl: d.authUrl,
    };
    paintLoginDiag();
    // 主框架跳转会被 MainActivity 截获，转给系统浏览器打开
    const login = new URL(d.authUrl);
    if (login.protocol !== 'https:' || login.username || login.password || login.port ||
        !['www.workbuddy.cn', 'workbuddy.cn', 'copilot.tencent.com', 'wb.tencentbuddy.com',
          'codebuddy.ai', 'www.codebuddy.ai', 'code.codebuddy.ai', 'codebuddy.cn', 'www.codebuddy.cn',
          'accounts.feishu.cn', 'open.feishu.cn'].includes(login.hostname)) throw new Error('登录地址不受信任');
    location.href = login.href;
    startLoginPoll();
  } catch (e) {
    loginInfo = { why: '请求登录链接失败：' + (e.message || e) };
    paintLoginDiag();
    toast('请求登录链接失败');
  }
}

function startLoginPoll() {
  if (loginTimer) return;
  let n = 0;
  loginTimer = setInterval(async () => {
    n++;
    const p = await authProbe();
    if (p.ok) {
      closeLogin();
      toast('登录成功' + (p.account && p.account.userName ? '：' + p.account.userName : ''));
      loadSessions();
      return;
    }
    loginInfo = p;
    paintLoginDiag('正在等待登录结果…（已检查 ' + n + ' 次）');
  }, 3000);
}

bindCopyButtons();
boot();

/* ============ 运行环境 ============
 * 引擎跑在哪个 uid，直接决定它能干什么：
 *   root / Shizuku(root)  系统命令、Termux 的 python/jdk、整个 /sdcard 都能用
 *   Shizuku(shell)        进不去应用私有目录，引擎根本起不来，只能降级
 *   应用自身              能聊天，其余受限
 * 这个面板只跟本机的 LocalServer 打交道，不经过引擎，引擎挂了也能打开。
 */

const ENV_TIP = {
  3: '引擎以 root 运行。系统命令、Termux 的 Python / JDK、整个 /sdcard 都能用。',
  2: 'Shizuku 是 root 启动的，引擎跟着拿到 root。',
  1: 'Shizuku 是 shell 身份（uid 2000），引擎只能退回应用自身身份运行，系统命令权限受限。想拿 root 请用 root 方式启动 Shizuku。',
  0: '引擎以应用自身身份运行。聊天没问题，但系统命令权限受限，/sdcard 只能读写本应用目录。',
  4: '没有 root / Shizuku，走无线调试配对后拿到的 shell 权限（uid 2000）。am / pm / input / screencap 能用，但进不去其它应用私有目录。引擎本身仍以应用身份运行，所以登录态不受影响。',
};

const MODE_CN = { auto: '自动', root: 'Root', shizuku: 'Shizuku', adb: '无线 ADB', app: '仅应用' };

async function envGet() {
  const r = await gatewayFetch('/_env', { cache: 'no-store' });
  if (!r.ok) throw new Error('HTTP ' + r.status);
  return r.json();
}

async function envPost(path, body) {
  const r = await gatewayFetch(path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body || {}),
  });
  try {
    return await r.json();
  } catch {
    return {};
  }
}

async function openEnvSheet() {
  openSheet('运行环境', (b) => {
    b.innerHTML = '<div class="s-none">读取中…</div>';
  });
  await renderEnv();
}

function envSec(b, text) {
  const h = document.createElement('div');
  h.className = 's-sec';
  h.textContent = text;
  b.appendChild(h);
}

function envCap(b, name, ok, right) {
  const d = document.createElement('div');
  d.className = 'env-cap' + (ok ? ' ok' : '');
  d.innerHTML =
    `<span class="k">${esc(name)}</span>` +
    `<span class="v">${esc(right)}</span>`;
  b.appendChild(d);
}

function envBtn(b, text, cls, cb) {
  const x = document.createElement('button');
  x.className = 'env-btn' + (cls ? ' ' + cls : '');
  x.textContent = text;
  x.onclick = cb;
  b.appendChild(x);
  return x;
}

async function renderEnv() {
  const b = $('sheet-body');
  if (!b) return;
  let e;
  try {
    e = await envGet();
  } catch (err) {
    b.innerHTML = `<div class="s-none">读不到运行环境：${esc(err.message || err)}</div>`;
    return;
  }

  b.innerHTML = '';

  // ---- 当前身份
  const card = document.createElement('div');
  card.className = 'env-card lv' + e.level;
  card.innerHTML =
    `<div class="env-lv">${esc(e.levelName)}</div>` +
    `<div class="env-uid">${e.uid >= 0 ? 'uid ' + e.uid : 'uid 未知'}` +
    ` · ${e.engineUp ? '引擎运行中' : '引擎未运行'}</div>` +
    `<div class="env-tip">${esc(ENV_TIP[e.level] || '')}</div>`;
  b.appendChild(card);

  if (e.engineError) {
    const w = document.createElement('div');
    w.className = 'env-warn';
    w.textContent = e.engineError;
    b.appendChild(w);
  }

  // ---- 能力
  envSec(b, '能力');
  const hi = e.level >= 2 || e.level === 4;
  envCap(b, '系统命令', hi, e.level === 3 || e.level === 2 ? 'root 权限' : e.level === 4 ? 'shell 权限（无线 ADB）' : '应用权限');
  envCap(b, '/sdcard 读写', e.sdcard, e.sdcard ? '可用' : '仅本应用目录');
  envCap(
    b,
    'Termux Python / JDK',
    e.termux.usable,
    e.termux.usable ? '可用' : e.termux.installed ? '需要 root' : '未安装',
  );
  envCap(b, '工作目录', false, e.home);

  // ---- 无线调试（第 4 档特权来源，不需要 Shizuku）
  envSec(b, '无线调试');
  const adb = e.adb || {};
  envCap(b, 'ADB 通道', !!adb.connected, adb.connected ? '已连接（uid 2000 shell）' : (adb.state || '未连接'));
  envBtn(b, '打开无线调试面板', '', async () => {
    closeSheet();
    openAdbSheet();
  });

  // ---- 启动方式
  envSec(b, '启动方式');
  const modes = document.createElement('div');
  modes.className = 'env-modes';
  for (const m of ['auto', 'root', 'shizuku', 'adb', 'app']) {
    const x = document.createElement('button');
    x.className = 'env-chip' + (e.mode === m ? ' on' : '');
    x.textContent = MODE_CN[m];
    x.onclick = async () => {
      await envPost('/_env/mode', { mode: m });
      await renderEnv();
      toast('已切换，重启引擎后生效');
    };
    modes.appendChild(x);
  }
  b.appendChild(modes);

  const hint = document.createElement('div');
  hint.className = 'env-hint';
  hint.textContent = '自动 = 先看 Shizuku，再试 root，都没有就用应用自身。';
  b.appendChild(hint);

  // ---- Shizuku
  envSec(b, 'Shizuku');
  const sz = e.shizuku;
  let szState, szDesc;
  if (!sz.installed) {
    szState = '未安装';
    szDesc = '装好后用 root 或无线调试把服务启动，再回这里授权。root 启动才能真正拿到 root 权限。';
  } else if (!sz.alive) {
    szState = '服务未运行';
    szDesc = 'Shizuku 装着但服务停了。打开 Shizuku 应用，用「通过 root 启动」或「通过无线调试启动」。';
  } else if (!sz.granted) {
    szState = '已运行，未授权';
    szDesc = `服务在跑（v${sz.version}），把本应用的授权勾上就能用。`;
  } else {
    szState = '已授权';
    szDesc =
      `服务在跑（v${sz.version}），${sz.uid === 0 ? 'root 启动，可以直接提权' : 'shell 启动，只能拿到系统级命令权限'}` +
      (sz.uid === 0 ? '。' : '。想要 root 权限，请在 Shizuku 里用 root 方式重启服务。');
  }
  const szBox = document.createElement('div');
  szBox.className = 'env-row';
  szBox.innerHTML =
    `<span class="k">状态</span><span class="v">${esc(szState)}</span>`;
  b.appendChild(szBox);
  const szD = document.createElement('div');
  szD.className = 'env-hint';
  szD.textContent = szDesc;
  b.appendChild(szD);

  const szAct = document.createElement('div');
  szAct.className = 'env-actions';
  b.appendChild(szAct);
  if (sz.installed && sz.alive && !sz.granted) {
    envBtn(szAct, '授权', '', async (ev) => {
      ev.target.textContent = '等待授权…';
      await envPost('/_env/shizuku');
      let n = 0;
      const t = setInterval(async () => {
        n++;
        const s = await envGet().catch(() => null);
        if (!s) return;
        if (s.shizuku.granted || n > 30) {
          clearInterval(t);
          renderEnv();
        }
      }, 1000);
    });
  }
  if (sz.installed && !sz.alive) {
    envBtn(szAct, '打开 Shizuku', '', async () => {
      // 由 Java 端按包名拉起，前端直接写 scheme 在 WebView 里不可靠
      const r = await envPost('/_env/shizuku-open');
      if (!r.ok) toast('打不开 Shizuku，请手动从桌面启动');
    });
  }
  envBtn(szAct, '重新检测', 'ghost', () => renderEnv());

  // ---- 其它动作
  envSec(b, '其它');
  const acts = document.createElement('div');
  acts.className = 'env-actions';
  b.appendChild(acts);

  if (e.level === 0) {
    envBtn(acts, '启用 root', '', async (ev) => {
      ev.target.textContent = '等待授权…';
      ev.target.disabled = true;
      const r = await envPost('/_env/root');
      toast(r.ok === false ? '没拿到 root，可能没装 su 或被拒绝' : '已拿到 root，重启引擎后生效');
      renderEnv();
    });
  }
  if (!e.allFiles && e.level < 2) {
    envBtn(acts, '允许访问所有文件', 'ghost', async () => {
      await envPost('/_env/allfiles');
      toast('在系统设置里打开开关，回来点重新检测');
    });
  }
  envBtn(acts, '重启引擎', 'ghost', async (ev) => {
    ev.target.textContent = '重启中…';
    ev.target.disabled = true;
    await envPost('/_env/restart');
    let n = 0;
    const t = setInterval(async () => {
      n++;
      const s = await envGet().catch(() => null);
      if (!s) return;
      if (s.engineUp || n > 60) {
        clearInterval(t);
        renderEnv();
        if (s.engineUp) toast('引擎已重启');
      }
    }, 1000);
  });
  envBtn(acts, '诊断日志', 'ghost', () => openDiagSheet());
}

/* ============ 无线调试（自配对 ADB） ============
 * 抄 Droidance：SPAKE2 配对 + ADB TLS shell，作为 root/Shizuku 之外的第 4 档
 * 命令通道。纯前端面板调 /_adb/*，全部逻辑在 App 端（assets/web 不含原生代码）。
 */
var adbBusy = false;

async function adbJson(path, method, body) {
  try {
    const opt = { method: method || 'GET', cache: 'no-store' };
    if (body) {
      opt.headers = { 'Content-Type': 'application/json' };
      opt.body = JSON.stringify(body);
    }
    const r = await gatewayFetch(path, opt);
    const txt = await r.text();
    try {
      return JSON.parse(txt);
    } catch (e) {
      return { ok: false, error: txt.slice(0, 160) || ('HTTP ' + r.status) };
    }
  } catch (e) {
    return { ok: false, error: String((e && e.message) || e) };
  }
}

function buildAdbSheet(b) {
  b.innerHTML =
    '<div class="vs-wrap">' +
    '<div id="adb-state" class="env-hint">读取状态…</div>' +
    '<div id="adb-caps"></div>' +
    '<div class="s-sec">配对 / 连接</div>' +
    '<div class="vs-row">' +
    '<input id="adb-code" class="vs-cmp" inputmode="numeric" maxlength="6" placeholder="6 位配对码">' +
    '</div>' +
    '<div class="vs-row">' +
    '<input id="adb-pp" class="vs-cmp" inputmode="numeric" placeholder="配对端口（留空自动发现）">' +
    '<input id="adb-cp" class="vs-cmp" inputmode="numeric" placeholder="连接端口（留空自动）">' +
    '</div>' +
    '<div id="adb-actions" class="env-actions"></div>' +
    '<div class="env-hint">用法：开发者选项 → 打开「无线调试」→「使用配对码配对设备」，' +
    '记下弹出的 6 位码；连接端口在无线调试主页面的「IP 地址和端口」。' +
    '填码后点「配对并连接」，配对成功后系统命令即以 uid 2000 执行。需要 Android 11+。</div>' +
    '<div id="adb-out" class="env-hint"></div>' +
    '</div>';
}

async function openAdbSheet() {
  openSheet('无线调试', buildAdbSheet);
  adbJson('/_adb/discover', 'POST');   // 启动 mDNS 自动发现（best-effort）
  await renderAdb();
  // mDNS 解析异步到达，补刷几次把发现的端口显示出来；面板关掉就自动停
  let n = 0;
  const t = setInterval(async () => {
    n++;
    if (!$('adb-state') || n > 6) { clearInterval(t); return; }
    if (!adbBusy) await renderAdb();
  }, 1500);
}

async function renderAdb() {
  const st = await adbJson('/_adb', 'GET');
  const box = $('adb-state');
  if (!box) return;   // 面板已关闭
  if (!st || st.ok === false) {
    box.textContent = '读不到状态：' + ((st && st.error) || '未知');
    return;
  }

  const caps = $('adb-caps');
  if (caps) {
    caps.innerHTML = '';
    envCap(caps, '状态', !!st.connected, st.state + (st.connected ? '（uid ' + st.uid + '）' : ''));
    envCap(caps, '通道', !!st.connected, st.channel);
    envCap(caps, '自动发现', !!st.discovering, st.discovering ? '进行中' : '未开启');
    envCap(caps, '配对端口', st.pairingPort > 0,
      st.pairingPort > 0 ? String(st.pairingPort) : '未发现');
    envCap(caps, '连接端口', (st.connectPort > 0 || st.lastConnectPort > 0),
      st.connectPort > 0 ? String(st.connectPort)
        : (st.lastConnectPort > 0 ? String(st.lastConnectPort) + '（上次）' : '未发现'));
  }
  box.textContent = st.error ? ('提示：' + st.error)
    : (st.connected ? '已连接，系统命令走无线 ADB（uid 2000 shell）。' : '未连接。');

  const ppEl = $('adb-pp');
  const cpEl = $('adb-cp');
  if (ppEl && st.pairingPort > 0 && !ppEl.value) ppEl.placeholder = '配对端口 ' + st.pairingPort;
  if (cpEl && st.connectPort > 0 && !cpEl.value) cpEl.placeholder = '连接端口 ' + st.connectPort;

  const acts = $('adb-actions');
  if (!acts) return;
  acts.innerHTML = '';
  envBtn(acts, '自动发现', 'ghost', async () => {
    const r = await adbJson('/_adb/discover', 'POST');
    toast(r && r.ok ? '已启动自动发现' : '发现失败');
    setTimeout(renderAdb, 1200);
  });
  envBtn(acts, '配对并连接', '', async (ev) => {
    if (adbBusy) return;
    const code = ($('adb-code') && $('adb-code').value.trim()) || '';
    if (!/^\d{6}$/.test(code)) { toast('先填 6 位配对码'); return; }
    adbBusy = true;
    ev.target.textContent = '配对中…';
    ev.target.disabled = true;
    const pp = parseInt(($('adb-pp') && $('adb-pp').value.trim()) || '0', 10) || 0;
    const cp = parseInt(($('adb-cp') && $('adb-cp').value.trim()) || '0', 10) || 0;
    const r = await adbJson('/_adb/pair', 'POST', { code: code, pairingPort: pp, connectPort: cp });
    adbBusy = false;
    showAdbOut(r);
    renderAdb();
  });
  envBtn(acts, '仅连接', 'ghost', async () => {
    const cp = parseInt(($('adb-cp') && $('adb-cp').value.trim()) || '0', 10) || 0;
    const r = await adbJson('/_adb/connect', 'POST', { connectPort: cp });
    showAdbOut(r);
    renderAdb();
  });
  envBtn(acts, '测试 id', 'ghost', async () => {
    const r = await adbJson('/_adb/identity', 'POST');
    showAdbOut(r, true);
  });
  envBtn(acts, '断开', 'ghost', async () => {
    await adbJson('/_adb/stop', 'POST');
    renderAdb();
  });
}

function showAdbOut(r, isShell) {
  const out = $('adb-out');
  if (!out) return;
  if (!r) { out.textContent = '请求失败'; return; }
  if (r.ok === false) { out.textContent = '失败：' + (r.error || ''); return; }
  if (isShell) {
    out.textContent = '$ id → [rc ' + r.code + '] ' + (r.output || '').trim();
    return;
  }
  out.textContent = r.state ? ('状态：' + r.state + (r.error ? ' · ' + r.error : '')) : '完成';
}

/* ============ 诊断日志 ============
 * 前端的回包动作都会 POST 到 /_diag，落到 App 私有目录的 diag-events.log。
 * 出问题没法连电脑时，从这里看就够了。
 */
async function openDiagSheet() {
  openSheet('诊断日志', (b) => {
    b.innerHTML = '<div class="s-none">读取中…</div>';
  });
  let j = {};
  try {
    const r = await gatewayFetch('/_diag', { cache: 'no-store' });
    j = await r.json();
  } catch (e) {
    $('sheet-body').innerHTML = `<div class="s-none">读不到：${esc(e.message || e)}</div>`;
    return;
  }
  const b = $('sheet-body');
  b.innerHTML = '';
  const p = document.createElement('pre');
  p.className = 'diag-log';
  p.textContent = j.log || '（还没有记录）';
  b.appendChild(p);

  const acts = document.createElement('div');
  acts.className = 'env-actions';
  b.appendChild(acts);
  envBtn(acts, '刷新', 'ghost', () => openDiagSheet());
  envBtn(acts, '复制全部', 'ghost', async () => {
    try {
      await navigator.clipboard.writeText(j.log || '');
      toast('已复制');
    } catch {
      toast('复制不了，长按选中文字手动拷');
    }
  });

  const tip = document.createElement('div');
  tip.className = 'env-hint';
  tip.textContent = j.path ? '文件：' + j.path : '';
  b.appendChild(tip);
}

/* ============ 技能面板 ============
 * 走本机 LocalServer 的 /_skills（直接扫文件系统），不经过引擎 ——
 * 引擎没起来也能看自己装了什么。
 * 「停用」是把目录从 skills/ 挪到 skills-disabled/，文件一个都不删。
 */
/* ============ 技能 / 技能市场 ============
 * 两个页签：
 *   本机技能 —— 扫 skills/ 目录，能启用/停用（Skills.java）
 *   市场     —— 引擎插件市场，可浏览/搜索/安装
 *
 * 安装为什么需要重启引擎：引擎只在**启动阶段**跑 install-missing-enabled-plugins，
 * 把 settings.json 里 enabledPlugins 标记为 true、但本机 cache 里没有的插件，
 * 从已解压的市场目录复制过去并登记。reload 不重读这些配置，所以必须重启一次。
 * 全程不需要联网 —— 市场整包早就落在手机里了。
 */
let skTab = 'local';
let skMarket = 'codebuddy-plugins-official';
const mkCache = {};

async function openSkillsSheet() {
  sheetLock = null;
  openSheet('技能', (b) => {
    b.innerHTML = '<div class="s-none">读取中…</div>';
  });
  await renderSkills();
}

async function renderSkills() {
  const b = $('sheet-body');
  if (!b) return;

  // 已装状态（本地 settings.json）先拉，市场页也要用
  let d = null;
  let err = null;
  try {
    const r = await gatewayFetch('/_skills', { cache: 'no-store' });
    if (!r.ok) throw new Error('HTTP ' + r.status);
    d = await r.json();
  } catch (e) {
    err = e;
  }
  if (!b.isConnected) return;

  b.innerHTML = '';
  b.appendChild(skTabBar());

  const box = document.createElement('div');
  b.appendChild(box);

  if (skTab === 'market') {
    await drawMarket(box);
    return;
  }
  if (err) {
    box.innerHTML = `<div class="s-none">读不到技能列表：${esc(err.message || err)}</div>`;
    return;
  }
  drawSkills(box, d);
}

function skTabBar() {
  const t = document.createElement('div');
  t.className = 'sk-tabs';
  const defs = [
    ['local', '本机技能'],
    ['market', '市场'],
  ];
  for (const [k, label] of defs) {
    const x = document.createElement('button');
    x.type = 'button';
    x.className = 'sk-tab' + (skTab === k ? ' on' : '');
    x.textContent = label;
    x.onclick = () => {
      if (skTab === k) return;
      skTab = k;
      renderSkills();
    };
    t.appendChild(x);
  }
  return t;
}

/** 等引擎重启完成：轮询健康检查，最多 40 秒 */
async function waitEngineBack() {
  for (let i = 0; i < 50; i++) {
    await new Promise((r) => setTimeout(r, 800));
    try {
      const r = await gatewayFetch('/api/v1/health', { cache: 'no-store' });
      if (r.ok) return true;
    } catch {}
  }
  return false;
}

async function drawMarket(box) {
  box.innerHTML = '<div class="s-none">读取市场…</div>';
  let list;
  try {
    if (!mkCache[skMarket]) {
      const r = await gatewayFetch('/api/v1/plugins/marketplaces/browse', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ marketplace: skMarket }),
      });
      if (!r.ok) throw new Error('HTTP ' + r.status);
      const j = await r.json();
      mkCache[skMarket] = j.data || [];
    }
    list = mkCache[skMarket];
  } catch (e) {
    box.innerHTML = `<div class="s-none">读不到市场：${esc(e.message || e)}</div>`;
    return;
  }
  if (!box.isConnected) return;

  box.innerHTML = '';

  const chips = document.createElement('div');
  chips.className = 'mk-chips';
  for (const [id, label] of [
    ['codebuddy-plugins-official', '官方'],
    ['cb_teams_marketplace', '团队'],
  ]) {
    const x = document.createElement('button');
    x.type = 'button';
    x.className = 'mk-chip' + (skMarket === id ? ' on' : '');
    x.textContent = label;
    x.onclick = () => {
      if (skMarket === id) return;
      skMarket = id;
      renderSkills();
    };
    chips.appendChild(x);
  }
  box.appendChild(chips);

  const sw = document.createElement('div');
  sw.className = 'mk-search-wrap';
  sw.innerHTML =
    '<input id="mk-q" class="mk-search" type="search" ' +
    'placeholder="搜名字或描述（共 ' + list.length + ' 个）" autocomplete="off">';
  box.appendChild(sw);

  const box2 = document.createElement('div');
  box.appendChild(box2);

  const paint = (kw) => {
    const q = String(kw || '').trim().toLowerCase();
    const items = list
      .filter((x) => {
        if (!q) return true;
        return (
          String(x.name || '').toLowerCase().includes(q) ||
          String(x.description || '').toLowerCase().includes(q) ||
          String(x.description_zh || '').toLowerCase().includes(q)
        );
      })
      .sort((a, b2) => {
        const ai = a.installedPath ? 0 : 1;
        const bi = b2.installedPath ? 0 : 1;
        if (ai !== bi) return ai - bi;
        return String(a.name || '').localeCompare(String(b2.name || ''), 'zh');
      });

    box2.innerHTML = '';
    if (!items.length) {
      box2.innerHTML = '<div class="s-none">没搜到。</div>';
      return;
    }
    for (const it of items) box2.appendChild(marketRow(it, paint, sw.querySelector('#mk-q')?.value || ''));
  };

  paint('');
  const input = sw.querySelector('#mk-q');
  if (input) {
    let timer = 0;
    input.oninput = () => {
      clearTimeout(timer);
      const v = input.value;
      timer = setTimeout(() => paint(v), 120);
    };
  }
}

function marketRow(it, repaint, kw) {
  const id = it.name + '@' + (it.marketplaceName || skMarket);
  const installed = !!it.installedPath;
  const on = it.status === 'enabled';

  const c = document.createElement('div');
  c.className = 'sk-card' + (on ? '' : installed ? ' off' : '');
  const badge = on
    ? '<span class="sk-badge on">已启用</span>'
    : installed
      ? '<span class="sk-badge off">已装未启用</span>'
      : '';
  const desc = it.description_zh || it.description || '';
  c.innerHTML =
    `<div class="sk-top"><span class="sk-name">${esc(it.name || '')}</span>${badge}</div>` +
    (desc ? `<div class="sk-desc">${esc(desc)}</div>` : '') +
    `<div class="sk-meta"><span>${esc(it.marketplaceName || skMarket)}</span>` +
    (it.version ? `<span>v${esc(String(it.version))}</span>` : '') +
    `</div>`;

  const act = document.createElement('div');
  act.className = 'sk-act';

  const btn = document.createElement('button');
  btn.className = 'env-btn' + (on ? ' ghost' : '');

  if (!installed) {
    btn.textContent = '安装';
    btn.onclick = async () => {
      btn.disabled = true;
      btn.textContent = '安装中…';
      try {
        // 安装要重启引擎，正在跑的那一轮会断；先按正常流程把它停干净
        if (S.streaming) {
          stop();
          await new Promise((r) => setTimeout(r, 1200));
        }
        const r = await gatewayFetch('/_plugins/enable', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ id, on: true }),
        });
        if (!r.ok) throw new Error('写配置失败 HTTP ' + r.status);
        btn.textContent = '重启引擎…';
        await gatewayFetch('/_plugins/restart', { method: 'POST' });
        const ok = await waitEngineBack();
        if (!ok) throw new Error('引擎没回来，稍后手动重启 App');
        toast('已安装 ' + it.name + '，正在重载');
        location.reload();
      } catch (e) {
        toast('安装失败：' + (e.message || e));
        btn.disabled = false;
        btn.textContent = '安装';
      }
    };
  } else {
    btn.textContent = on ? '卸载' : '启用';
    btn.onclick = async () => {
      btn.disabled = true;
      btn.textContent = '处理中…';
      try {
        if (on) {
          const r = await gatewayFetch('/api/v1/plugins/uninstall', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ plugin: id }),
          });
          if (!r.ok && r.status !== 204) throw new Error('HTTP ' + r.status);
          delete mkCache[skMarket];
          toast('已卸载 ' + it.name);
          renderSkills();
        } else {
          const r = await gatewayFetch('/_plugins/enable', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ id, on: true }),
          });
          if (!r.ok) throw new Error('写配置失败');
          btn.textContent = '重启引擎…';
          await gatewayFetch('/_plugins/restart', { method: 'POST' });
          const ok = await waitEngineBack();
          if (!ok) throw new Error('引擎没回来');
          location.reload();
        }
      } catch (e) {
        toast('没成功：' + (e.message || e));
        btn.disabled = false;
        btn.textContent = on ? '卸载' : '启用';
      }
    };
  }
  act.appendChild(btn);
  c.appendChild(act);
  return c;
}

function fmtSize(n) {
  if (n < 1024) return n + ' B';
  if (n < 1048576) return (n / 1024).toFixed(n < 10240 ? 1 : 0) + ' KB';
  return (n / 1048576).toFixed(1) + ' MB';
}

/** 插件分组标题：一个插件一行，启停按钮管整组技能 */
function pluginHead(it, pid) {
  const w = document.createElement('div');
  w.className = 'sk-group';

  const nm = document.createElement('span');
  nm.className = 'sk-group-name';
  nm.textContent = it.plugin || pid;
  w.appendChild(nm);

  const bd = document.createElement('span');
  bd.className = 'sk-badge' + (it.on ? ' on' : ' off');
  bd.textContent = it.on ? '已启用' : '未启用';
  w.appendChild(bd);

  const btn = document.createElement('button');
  btn.className = 'env-btn sm' + (it.on ? ' ghost' : '');
  btn.textContent = it.on ? '停用' : '启用';
  btn.onclick = async () => {
    btn.disabled = true;
    btn.textContent = '处理中…';
    try {
      if (S.streaming) {
        stop();
        await new Promise((r) => setTimeout(r, 1200));
      }
      const r = await gatewayFetch('/_plugins/enable', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id: pid, on: !it.on }),
      });
      if (!r.ok) {
        const j = await r.json().catch(() => ({}));
        throw new Error((j.error && j.error.message) || 'HTTP ' + r.status);
      }
      btn.textContent = '重启引擎…';
      await gatewayFetch('/_plugins/restart', { method: 'POST' });
      const ok = await waitEngineBack();
      if (!ok) throw new Error('引擎没回来，稍后手动重启 App');
      toast((it.on ? '已停用 ' : '已启用 ') + (it.plugin || pid));
      location.reload();
    } catch (e) {
      toast('没成功：' + (e.message || e));
      btn.disabled = false;
      btn.textContent = it.on ? '停用' : '启用';
    }
  };
  w.appendChild(btn);
  return w;
}

/** 路径在斜杠处断行，不然 break-all 会把 .codebuddy 拆成 .codebud｜dy */
const pathText = (p) => esc(p).replace(/\//g, '/\u200B');

function drawSkills(b, d) {
  b.innerHTML = '';

  // 本机的排前面（可直接启停），插件带出来的一律沉到后面；同一个插件挨在一起
  const pidOf = (x) => String(x.pluginId || x.plugin || '');
  const items = (d.items || []).slice().sort((x, y) => {
    const rx = x.root === 'plugin' ? 1 : 0;
    const ry = y.root === 'plugin' ? 1 : 0;
    if (rx !== ry) return rx - ry;
    if (rx === 1 && pidOf(x) !== pidOf(y)) return pidOf(x).localeCompare(pidOf(y), 'zh');
    return y.on === x.on ? x.name.localeCompare(y.name, 'zh') : y.on ? 1 : -1;
  });

  const head = document.createElement('div');
  head.className = 'env-hint';
  head.textContent =
    '技能是给模型看的说明书，放在这儿就在，需要时自动用上。' +
    '插件里下载的技能按插件分组，开着的才能被聊天的「/」选到；' +
    '每组右上角的按钮管整个插件。';
  b.appendChild(head);

  if (!items.length) {
    const e = document.createElement('div');
    e.className = 'sk-empty';
    e.innerHTML =
      '本机还没有技能。<br>点上面的「市场」可以装现成的插件（含技能），<br>' +
      '也可以把技能目录整个放进下面这个路径。' +
      `<span class="sk-path">${pathText(d.roots.user)}</span>`;
    b.appendChild(e);
  }

  let lastPid = null;
  for (const it of items) {
    if (it.root === 'plugin') {
      const pid = pidOf(it);
      if (pid !== lastPid) {
        lastPid = pid;
        b.appendChild(pluginHead(it, pid));
      }
    }

    const c = document.createElement('div');
    c.className = 'sk-card' + (it.on ? '' : ' off');

    const badge = it.root === 'plugin'
      ? `<span class="sk-badge${it.on ? ' on' : ' off'}">${it.on ? '插件' : '插件未启用'}</span>`
      : (it.on
        ? '<span class="sk-badge on">启用</span>'
        : '<span class="sk-badge off">已停用</span>');
    const where = it.root === 'project' ? '项目级'
      : it.root === 'plugin' ? ('插件 · ' + (it.plugin || '')) : '用户级';
    const kind = it.scripts ? '带脚本' : '纯指令';

    c.innerHTML =
      `<div class="sk-top"><span class="sk-name">${esc(it.name)}</span>${badge}</div>` +
      (it.desc ? `<div class="sk-desc">${esc(it.desc)}</div>` : '') +
      `<div class="sk-meta"><span>${esc(where)}</span><span>${kind}</span>` +
      `<span>${it.files} 个文件 · ${fmtSize(it.bytes)}</span></div>`;

    // 插件技能跟着插件走：单独挪目录会把插件搞成半残，
    // 所以启停按钮放在上面的插件标题栏里，一次管这个插件的全部技能
    if (it.root === 'plugin') {
      b.appendChild(c);
      continue;
    }

    const act = document.createElement('div');
    act.className = 'sk-act';
    const btn = document.createElement('button');
    btn.className = 'env-btn' + (it.on ? ' ghost' : '');
    btn.textContent = it.on ? '停用' : '启用';
    btn.onclick = async () => {
      btn.disabled = true;
      btn.textContent = '处理中…';
      try {
        const r = await gatewayFetch('/_skills/toggle', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ path: it.path, on: !it.on }),
        });
        const j = await r.json().catch(() => ({}));
        if (!r.ok) throw new Error((j.error && j.error.message) || 'HTTP ' + r.status);
        drawSkills(b, j);
        toast((it.on ? '已停用' : '已启用') + '，重启引擎后生效');
      } catch (e) {
        toast('没成功：' + (e.message || e));
        btn.disabled = false;
        btn.textContent = it.on ? '停用' : '启用';
      }
    };
    act.appendChild(btn);
    c.appendChild(act);
    b.appendChild(c);
  }

  const acts = document.createElement('div');
  acts.className = 'env-actions';
  b.appendChild(acts);
  envBtn(acts, '刷新', 'ghost', () => renderSkills());

  if (!items.length) {
    const path = document.createElement('span');
    path.className = 'sk-path';
    path.innerHTML = '项目级目录：' + pathText(d.roots.project);
    b.appendChild(path);

    if (!d.projectReadable) {
      const w = document.createElement('span');
      w.className = 'sk-path';
      w.textContent = '（项目级读不到，多半是没开「允许访问所有文件」，去「环境」里打开）';
      b.appendChild(w);
    }
  }
}

/* ============ AI 提问（AskUserQuestion） ============
 * 真机上抓包确认的真相：引擎**不发** `_codebuddy.ai/question`。
 * 它把 AskUserQuestion 当成一个需要人工介入的工具，在
 * `session_info_update._meta["codebuddy.ai/interruptionRequest"]` 里下发：
 *   { toolName:"AskUserQuestion", toolCallId:"call_xx", toolInput:{questions:[...]} }
 * 客户端要**主动**发一个请求回去（不是回包，是新的 JSON-RPC 请求）：
 *   method: `_codebuddy.ai/resolveInterruption`
 *   params: { sessionId, toolCallId, decision:"allow"|"deny", answers:{q_0:"选项标签"} }
 * 引擎收到后走 askService.doneAsk()，工具立即 completed，整轮继续。
 * 只回 session/request_permission 不回这个，就会一直挂着 —— 这就是「选了就卡」。
 * 另外 answers 的 key 支持 `q_0` / 题目原文 / 题目 id，引擎自己会归一化。
 */
const askQueue = [];
// 同一个 toolCallId 会被重复下发好几帧，去重否则面板会连弹
const askSeen = new Set();

/** ACP 的 interruptionRequest：这里才是提问的真正入口 */
function onInterruption(ir, sessionId) {
  const name = ir.toolName || (ir.toolInput && ir.toolInput._meta &&
    ir.toolInput._meta['codebuddy.ai/toolName']);
  if (name !== 'AskUserQuestion') return;
  const tcid = ir.toolCallId;
  if (!tcid || askSeen.has(tcid)) return;
  const qs = (ir.toolInput && ir.toolInput.questions) || [];
  if (!qs.length) return;
  askSeen.add(tcid);
  diag('interruption toolCallId=' + tcid + ' 题数=' + qs.length);
  askQueue.push({ kind: 'interruption', sessionId: sessionId || S.sid, toolCallId: tcid, questions: qs });
  if (askQueue.length === 1) showAsk();
}

/** 老通道，保留兼容：某些版本可能仍走 `_codebuddy.ai/question` 反向请求 */
function onAskQuestion(obj) {
  try {
    diag('question id=' + JSON.stringify(obj.id) + ' cid=' + (S.cid || '空') +
      ' params=' + JSON.stringify(obj.params).slice(0, 500));
  } catch {}
  const qs = (obj.params && obj.params.schema && obj.params.schema.questions) || [];
  askQueue.push({ kind: 'question', id: obj.id, questions: qs });
  if (askQueue.length === 1) showAsk();
}

function showAsk() {
  const req = askQueue[0];
  if (!req) return;
  const qs = req.questions || [];
  if (!qs.length) {
    replyAsk(req, null);
    return;
  }
  renderAsk(req, qs, { i: 0, ans: {}, typing: false });
}

function askBtn(text, cls, cb) {
  const b = document.createElement('button');
  b.className = 'ask-btn' + (cls ? ' ' + cls : '');
  b.textContent = text;
  b.onclick = cb;
  return b;
}

function askNext(req, qs, st) {
  if (st.i + 1 < qs.length) {
    st.i++;
    st.typing = false;
    renderAsk(req, qs, st);
  } else {
    replyAsk(req, st);
  }
}

async function replyAsk(req, st) {
  const answers = {};
  if (st) {
    for (const k of Object.keys(st.ans)) {
      const v = st.ans[k];
      const okv = Array.isArray(v) ? v.length > 0 : String(v == null ? '' : v).trim() !== '';
      if (okv) answers[k] = v;
    }
  }
  const has = Object.keys(answers).length > 0;
  sheetLock = null;
  closeSheet(true);
  try {
    if (req.kind === 'interruption') {
      // 关键一步：主动发请求把答案塞回去，引擎才会 doneAsk 解除等待
      const params = {
        sessionId: req.sessionId,
        toolCallId: req.toolCallId,
        decision: has ? 'allow' : 'deny',
      };
      if (has) params.answers = answers;
      const r = await acpOnce('_codebuddy.ai/resolveInterruption', params, 8000);
      diag('resolve toolCallId=' + req.toolCallId + ' answers=' +
        JSON.stringify(answers).slice(0, 200) + ' -> ' + JSON.stringify(r).slice(0, 120));
    } else {
      await acpReply(req.id, has ? { outcome: 'submitted', answers } : { outcome: 'cancelled' });
    }
  } catch (e) {
    // 以前这里静默失败，界面上什么都看不出来，只能感觉「卡住」。
    toast('答案没送出去：' + (e && e.message ? e.message : e));
    diag('resolve FAIL ' + (e && e.message ? e.message : e));
  } finally {
    askQueue.shift();
    showAsk();
  }
}

function renderAsk(req, qs, st) {
  const q = qs[st.i] || {};
  const qid = q.id != null ? q.id : 'q_' + st.i;
  const total = qs.length;
  const multi = !!q.multiSelect;
  const cur = st.ans[qid];
  const opts = (q.options || []).map((o) => (typeof o === 'string' ? { label: o } : o));

  sheetLock = 'ask';
  openSheet(total > 1 ? `需要你确认 · ${st.i + 1}/${total}` : '需要你确认', (b) => {
    if (q.header) {
      const h = document.createElement('div');
      h.className = 'ask-head';
      h.textContent = q.header;
      b.appendChild(h);
    }

    const t = document.createElement('div');
    t.className = 'ask-q';
    t.textContent = q.question || '';
    b.appendChild(t);

    if (multi) {
      const m = document.createElement('div');
      m.className = 'ask-hint';
      m.textContent = '可多选，选好点下一步';
      b.appendChild(m);
    }

    // ---- 自定义输入
    if (st.typing) {
      const ta = document.createElement('textarea');
      ta.className = 'ask-input';
      ta.rows = 2;
      ta.placeholder = '直接输入你的回答';
      ta.value = typeof cur === 'string' && !opts.some((o) => o.label === cur) ? cur : '';
      ta.oninput = () => {
        st.ans[qid] = ta.value;
      };
      b.appendChild(ta);
      setTimeout(() => ta.focus(), 80);

      const bar = document.createElement('div');
      bar.className = 'ask-actions';
      bar.appendChild(
        askBtn('返回选项', 'ghost', () => {
          st.typing = false;
          renderAsk(req, qs, st);
        }),
      );
      bar.appendChild(
        askBtn('确定', '', () => {
          const v = String(st.ans[qid] || '').trim();
          if (!v) {
            toast('还没输入内容');
            return;
          }
          st.ans[qid] = v;
          st.typing = false;
          askNext(req, qs, st);
        }),
      );
      b.appendChild(bar);
      return;
    }

    // ---- 选项
    for (const o of opts) {
      const on = multi ? Array.isArray(cur) && cur.indexOf(o.label) >= 0 : cur === o.label;
      b.appendChild(
        row(o.label, o.description || '', on, () => {
          if (multi) {
            const arr = Array.isArray(st.ans[qid]) ? st.ans[qid].slice() : [];
            const k = arr.indexOf(o.label);
            if (k >= 0) arr.splice(k, 1);
            else arr.push(o.label);
            st.ans[qid] = arr;
            renderAsk(req, qs, st);
          } else {
            st.ans[qid] = o.label;
            askNext(req, qs, st);
          }
        }),
      );
    }

    if (!opts.length) {
      const n = document.createElement('div');
      n.className = 's-none';
      n.textContent = '这题没有预设选项，请点「自己输入」。';
      b.appendChild(n);
    }

    if (multi) {
      const go = document.createElement('div');
      go.className = 'ask-actions';
      go.appendChild(askBtn(st.i + 1 < total ? '下一步' : '提交', '', () => askNext(req, qs, st)));
      b.appendChild(go);
    }

    const acts = document.createElement('div');
    acts.className = 'ask-actions';
    if (st.i > 0) {
      acts.appendChild(
        askBtn('上一步', 'ghost', () => {
          st.i--;
          st.typing = false;
          renderAsk(req, qs, st);
        }),
      );
    }
    acts.appendChild(
      askBtn('自己输入', 'ghost', () => {
        st.typing = true;
        renderAsk(req, qs, st);
      }),
    );
    acts.appendChild(
      askBtn(total > 1 ? '跳过这题' : '跳过', 'ghost', () => {
        delete st.ans[qid];
        askNext(req, qs, st);
      }),
    );
    b.appendChild(acts);
  });
}


/* ------------------------------------------------------------------ 记忆
 * 引擎自己的记忆目录：MEMORY.md 每次会话开头都会作为 <memory> 注入，
 * 详情放同目录的单独 .md 里，由 MEMORY.md 当索引。
 * 这里只做「看得见、改得动」，不碰引擎内部逻辑。
 */
async function openMemorySheet() {
  openSheet('记忆', (b) => {
    b.innerHTML = '<div class="s-none">读取中…</div>';
  });
  await renderMemoryList();
}

async function renderMemoryList() {
  const b = $('sheet-body');
  if (!b) return;
  let items = [];
  try {
    const r = await gatewayFetch('/_memory', { cache: 'no-store' });
    if (!r.ok) throw new Error('HTTP ' + r.status);
    items = await r.json();
  } catch (e) {
    if (b.isConnected) {
      b.innerHTML = '<div class="s-none">读不到记忆目录：' + esc(e.message || e) + '</div>';
    }
    return;
  }
  if (!b.isConnected) return;

  b.innerHTML = '';
  const h = document.createElement('div');
  h.className = 's-sec';
  h.textContent = 'MEMORY.md 每次新会话开头都会注入，越短越好';
  b.appendChild(h);

  if (!items.length) {
    const n = document.createElement('div');
    n.className = 's-none';
    n.textContent = '还没有记忆文件';
    b.appendChild(n);
  }
  for (const it of items) {
    const d = new Date(it.mtime);
    const when = (d.getMonth() + 1) + '-' + d.getDate() + ' ' +
      String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
    const scope = it.scope === 'global' ? '全局' : '项目';
    b.appendChild(
      row(it.name, scope + ' · ' + it.bytes + ' 字节 · ' + when, false, () => openMemoryEditor(it.f)),
    );
  }

  // 新建：优先写当前项目目录；没有项目记忆就写全局
  const proj = items.find((x) => x.scope && x.scope.startsWith('project/'));
  const defScope = proj ? proj.scope : 'global';
  b.appendChild(row('＋ 新建记忆文件', '写进' + (defScope === 'global' ? '全局' : '项目') + '记忆目录', false, () => {
    openSheet('新建记忆', (bb) => {
      bb.innerHTML = '';
      const inp = document.createElement('input');
      inp.className = 'rename-input';
      inp.placeholder = '文件名，如 reference_xxx.md';
      bb.appendChild(inp);
      bb.appendChild(row('创建', '文件名会自动补 .md', false, async () => {
        let n = (inp.value || '').trim().replace(/[\/\\]/g, '_');
        if (!n) return;
        if (!n.endsWith('.md')) n += '.md';
        openMemoryEditor(defScope + '/' + n, true);
      }));
    });
  }));
}

async function openMemoryEditor(f, isNew) {
  let text = '';
  if (!isNew) {
    try {
      const r = await gatewayFetch('/_memory?f=' + encodeURIComponent(f), { cache: 'no-store' });
      if (r.ok) text = await r.text();
    } catch {}
  }
  openSheet(f.split('/').pop(), (b) => {
    b.innerHTML = '';
    const ta = document.createElement('textarea');
    ta.className = 'mem-edit';
    ta.value = text;
    ta.placeholder = '一行一条事实/约定/坑。MEMORY.md 只放索引，长内容另开文件。';
    b.appendChild(ta);
    b.appendChild(row('保存', '当前 ' + text.length + ' 字', false, async () => {
      try {
        const r = await gatewayFetch('/_memory?f=' + encodeURIComponent(f) + '&overwrite=1', {
          method: 'POST',
          body: ta.value,
        });
        if (!r.ok) throw new Error('HTTP ' + r.status);
        toast('已保存');
        closeSheet();
        openMemorySheet();
      } catch (e) {
        toast('保存失败：' + (e.message || e));
      }
    }));
    b.appendChild(row('返回列表', '', false, () => openMemorySheet()));
  });
}

