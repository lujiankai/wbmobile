#!/usr/bin/env node
/**
 * 飞书 MCP 服务端（零 npm 依赖，单文件）
 *
 * 为什么自己写而不是用官方 @larksuiteoapi/lark-mcp：
 *   1) 官方包依赖几十个 npm 模块，Android 上要塞进 APK 体积大、路径也容易踩坑；
 *   2) 官方默认 18 个工具，工具越多模型选错的概率越高、上下文也越贵；
 *   3) 这里只需要「消息与群 / 云文档与 Wiki / 多维表格」三类，9 个工具足够。
 *
 * 传输：MCP stdio —— 一行一个 JSON-RPC（stdout 只允许输出协议消息，日志一律走 stderr）
 * 运行时：App 内置的 libnode.so（与引擎同一个二进制）
 *
 * 凭证：全部从环境变量读，由 App 在 session/new 的 mcpServers.env 里注入
 *   FEISHU_APP_ID      自建应用 App ID
 *   FEISHU_APP_SECRET  自建应用 App Secret
 *   FEISHU_USER_TOKEN  可选，user_access_token（有就优先用，代表「你本人」操作）
 *   FEISHU_DOMAIN      可选，默认 https://open.feishu.cn
 */

'use strict';

const https = require('https');
const { URL } = require('url');

const APP_ID = process.env.FEISHU_APP_ID || '';
const APP_SECRET = process.env.FEISHU_APP_SECRET || '';
const USER_TOKEN = process.env.FEISHU_USER_TOKEN || '';
const DOMAIN = (process.env.FEISHU_DOMAIN || 'https://open.feishu.cn').replace(/\/+$/, '');

function log(...args) {
  // stdout 是协议通道，日志绝对不能写进去
  process.stderr.write('[feishu-mcp] ' + args.map(String).join(' ') + '\n');
}

/* ------------------------------------------------------------------ HTTP */

function request(method, path, { token, body, query } = {}) {
  return new Promise((resolve, reject) => {
    let u;
    try {
      u = new URL(DOMAIN + path);
    } catch (e) {
      return reject(new Error('URL 非法: ' + path));
    }
    if (query) {
      for (const k of Object.keys(query)) {
        if (query[k] !== undefined && query[k] !== null && query[k] !== '') {
          u.searchParams.set(k, String(query[k]));
        }
      }
    }
    const payload = body === undefined ? null : Buffer.from(JSON.stringify(body), 'utf8');
    const headers = { 'Content-Type': 'application/json; charset=utf-8' };
    if (payload) headers['Content-Length'] = payload.length;
    if (token) headers['Authorization'] = 'Bearer ' + token;

    const req = https.request(
      {
        hostname: u.hostname,
        port: u.port || 443,
        path: u.pathname + u.search,
        method,
        headers,
        timeout: 25000,
      },
      (res) => {
        const chunks = [];
        res.on('data', (c) => chunks.push(c));
        res.on('end', () => {
          const text = Buffer.concat(chunks).toString('utf8');
          let json = null;
          try {
            json = JSON.parse(text);
          } catch (_) {
            /* 非 JSON 响应原样返回 */
          }
          resolve({ status: res.statusCode, json, text });
        });
      }
    );
    req.on('timeout', () => req.destroy(new Error('请求超时（25s）')));
    req.on('error', reject);
    if (payload) req.write(payload);
    req.end();
  });
}

/* --------------------------------------------------------------- 鉴权 */

let tokenCache = { token: '', expireAt: 0 };

async function tenantToken() {
  const now = Date.now();
  if (tokenCache.token && tokenCache.expireAt > now + 60000) return tokenCache.token;

  if (!APP_ID || !APP_SECRET) {
    throw new Error('未配置 App ID / App Secret，请到「连接器 → 飞书」里填写');
  }
  const r = await request('POST', '/open-apis/auth/v3/tenant_access_token/internal', {
    body: { app_id: APP_ID, app_secret: APP_SECRET },
  });
  const j = r.json || {};
  if (j.code !== 0 || !j.tenant_access_token) {
    throw new Error('获取 tenant_access_token 失败：' + (j.msg || ('HTTP ' + r.status)));
  }
  tokenCache = {
    token: j.tenant_access_token,
    // expire 单位秒，留 5 分钟余量
    expireAt: now + Math.max(60, (j.expire || 7200) - 300) * 1000,
  };
  return tokenCache.token;
}

async function authToken() {
  // 有用户 token 就用用户的（代表本人），否则用应用身份
  return USER_TOKEN || (await tenantToken());
}

/** 统一处理飞书 API 响应：code !== 0 一律抛错，便于模型看懂失败原因 */
async function api(method, path, opts = {}) {
  const token = await authToken();
  const r = await request(method, path, { ...opts, token });
  const j = r.json;
  if (j && typeof j.code === 'number' && j.code !== 0) {
    const msg = j.msg || '未知错误';
    const hint =
      j.code === 99991663 || j.code === 99991661
        ? '（token 失效）'
        : j.code === 99991400
          ? '（权限不足：请到飞书开放平台给应用加对应权限并发布版本）'
          : j.code === 230001 || j.code === 230002
            ? '（机器人不在该群/会话中，先把机器人拉进群）'
            : '';
    throw new Error(`飞书接口返回 code=${j.code} ${msg}${hint}`);
  }
  if (r.status >= 400 && !j) {
    throw new Error('HTTP ' + r.status + '：' + r.text.slice(0, 200));
  }
  return j;
}

/** 从飞书链接里抽 token：/docx/xxx、/wiki/xxx、/base/xxx */
function extractToken(input, kinds) {
  const s = String(input || '').trim();
  if (!s) return { kind: kinds[0], token: '' };
  // 纯 token（没有斜杠和空格）
  if (!s.includes('/') && !s.includes(' ')) return { kind: kinds[0], token: s };
  for (const k of kinds) {
    const re = new RegExp('/' + k + '/([A-Za-z0-9_-]{6,})');
    const m = s.match(re);
    if (m) return { kind: k, token: m[1] };
  }
  return { kind: kinds[0], token: s };
}

/* -------------------------------------------------------------- 工具定义 */

const TOOLS = [
  {
    name: 'feishu_status',
    description: '检查飞书连接是否正常：返回当前身份（应用/用户）、机器人所在群数量。首次配置完先调这个验证。',
    inputSchema: { type: 'object', properties: {}, additionalProperties: false },
    handler: async () => {
      const who = USER_TOKEN ? 'user_access_token（你本人）' : 'tenant_access_token（应用/机器人）';
      const j = await api('GET', '/open-apis/im/v1/chats', { query: { page_size: 20 } });
      const items = (j.data && j.data.items) || [];
      const lines = items.map((c) => `- ${c.name || '(未命名)'}  chat_id=${c.chat_id}`).join('\n');
      return (
        `✅ 飞书连接正常\n身份：${who}\nApp ID：${APP_ID}\n` +
        `机器人所在群：${items.length} 个${items.length >= 20 ? '（仅列前 20）' : ''}\n` +
        (lines ? lines : '（机器人还没被拉进任何群）')
      );
    },
  },
  {
    name: 'feishu_list_chats',
    description: '列出机器人所在的群（chat_id、群名、人数）。要给某个群发消息时，先用它拿到 chat_id。',
    inputSchema: {
      type: 'object',
      properties: {
        page_size: { type: 'integer', description: '返回数量，默认 50，最大 100' },
      },
      additionalProperties: false,
    },
    handler: async (a) => {
      const j = await api('GET', '/open-apis/im/v1/chats', {
        query: { page_size: Math.min(Number(a.page_size) || 50, 100) },
      });
      const items = (j.data && j.data.items) || [];
      if (!items.length) return '机器人还没被拉进任何群。先在飞书里把机器人加进群。';
      return items
        .map((c) => `${c.name || '(未命名)'}  chat_id=${c.chat_id}  人数=${c.user_count ?? '?'}`)
        .join('\n');
    },
  },
  {
    name: 'feishu_send_message',
    description: '向群或个人发送文本消息。群用 chat_id；个人用 email 或 open_id（receive_id 二选一）。',
    inputSchema: {
      type: 'object',
      properties: {
        chat_id: { type: 'string', description: '群 chat_id（oc_ 开头）' },
        email: { type: 'string', description: '收件人邮箱（发给个人时用）' },
        open_id: { type: 'string', description: '收件人 open_id（ou_ 开头）' },
        text: { type: 'string', description: '消息正文' },
      },
      required: ['text'],
      additionalProperties: false,
    },
    handler: async (a) => {
      const text = String(a.text || '');
      if (!text) throw new Error('text 不能为空');
      let receiveIdType = '';
      let receiveId = '';
      if (a.chat_id) {
        receiveIdType = 'chat_id';
        receiveId = String(a.chat_id).trim();
      } else if (a.email) {
        receiveIdType = 'email';
        receiveId = String(a.email).trim();
      } else if (a.open_id) {
        receiveIdType = 'open_id';
        receiveId = String(a.open_id).trim();
      } else {
        throw new Error('需要提供 chat_id / email / open_id 其中之一');
      }
      const j = await api('POST', '/open-apis/im/v1/messages', {
        query: { receive_id_type: receiveIdType },
        body: {
          receive_id: receiveId,
          msg_type: 'text',
          content: JSON.stringify({ text }),
        },
      });
      const mid = (j.data && j.data.message_id) || '';
      return `✅ 已发送${mid ? '（message_id=' + mid + '）' : ''}`;
    },
  },
  {
    name: 'feishu_read_doc',
    description: '读取飞书云文档的纯文本正文。参数可直接给文档链接，或 docx 的 document_id。',
    inputSchema: {
      type: 'object',
      properties: {
        doc: { type: 'string', description: '文档链接或 document_id' },
        max_chars: { type: 'integer', description: '最多返回多少字符，默认 8000' },
      },
      required: ['doc'],
      additionalProperties: false,
    },
    handler: async (a) => {
      let { token } = extractToken(a.doc, ['docx', 'docs', 'wiki']);
      if (!token) throw new Error('无法从参数里解析出 document_id');
      const raw = String(a.doc);
      // wiki 链接要先换回 obj_token
      if (raw.includes('/wiki/') || token.startsWith('wik')) {
        const node = await api('GET', '/open-apis/wiki/v2/spaces/get_node', {
          query: { token },
        });
        const objToken = node.data && node.data.node && node.data.node.obj_token;
        if (objToken) token = objToken;
      }
      const j = await api('GET', `/open-apis/docx/v1/documents/${token}/raw_content`);
      const content = (j.data && j.data.content) || '';
      const max = Math.min(Number(a.max_chars) || 8000, 40000);
      return content.length > max
        ? content.slice(0, max) + `\n\n…（已截断，全文 ${content.length} 字）`
        : content || '（文档内容为空）';
    },
  },
  {
    name: 'feishu_search_wiki',
    description: '在飞书知识库里搜索文档（按关键词）。返回标题与链接。',
    inputSchema: {
      type: 'object',
      properties: {
        query: { type: 'string', description: '搜索关键词' },
        count: { type: 'integer', description: '返回条数，默认 10' },
      },
      required: ['query'],
      additionalProperties: false,
    },
    handler: async (a) => {
      const j = await api('POST', '/open-apis/suite/docs-api/search/object', {
        body: {
          search_key: String(a.query || ''),
          count: Math.min(Number(a.count) || 10, 30),
        },
      });
      const items =
        (j.data && (j.data.items || j.data.docs_entities)) || [];
      if (!items.length) return '没搜到相关文档。';
      return items
        .map((d) => {
          const title = d.title || d.name || '(无标题)';
          const tok = d.docs_token || d.token || d.obj_token || '';
          return `${title}  token=${tok}`;
        })
        .join('\n');
    },
  },
  {
    name: 'feishu_bitable_list_tables',
    description: '列出一个多维表格（Base）里的数据表。参数给 Base 链接或 app_token。',
    inputSchema: {
      type: 'object',
      properties: {
        base: { type: 'string', description: '多维表格链接或 app_token（bascn/ 或 /base/ 开头）' },
      },
      required: ['base'],
      additionalProperties: false,
    },
    handler: async (a) => {
      const { token } = extractToken(a.base, ['base', 'bitable']);
      const j = await api('GET', `/open-apis/bitable/v1/apps/${token}/tables`, {
        query: { page_size: 50 },
      });
      const items = (j.data && j.data.items) || [];
      if (!items.length) return '这个多维表格里没有数据表（或机器人无权限）。';
      return items.map((t) => `${t.name}  table_id=${t.table_id}`).join('\n');
    },
  },
  {
    name: 'feishu_bitable_list_records',
    description: '查询多维表格某个数据表的记录。返回每条记录的字段与 record_id。',
    inputSchema: {
      type: 'object',
      properties: {
        base: { type: 'string', description: '多维表格链接或 app_token' },
        table_id: { type: 'string', description: 'table_id（用 feishu_bitable_list_tables 查）' },
        page_size: { type: 'integer', description: '返回条数，默认 50，最大 500' },
        filter: { type: 'string', description: '可选，飞书筛选公式，如 CurrentValue.[状态]="进行中"' },
      },
      required: ['base', 'table_id'],
      additionalProperties: false,
    },
    handler: async (a) => {
      const { token } = extractToken(a.base, ['base', 'bitable']);
      const q = {
        page_size: Math.min(Number(a.page_size) || 50, 500),
      };
      if (a.filter) q.filter = String(a.filter);
      const j = await api('GET', `/open-apis/bitable/v1/apps/${token}/tables/${a.table_id}/records`, {
        query: q,
      });
      const items = (j.data && j.data.items) || [];
      if (!items.length) return '没有记录。';
      return items
        .map((r) => {
          const f = r.fields || {};
          const kv = Object.keys(f)
            .map((k) => {
              let v = f[k];
              if (Array.isArray(v)) {
                v = v
                  .map((x) => (x && (x.text || x.name || x.link)) || JSON.stringify(x))
                  .join('、');
              } else if (v && typeof v === 'object') {
                v = v.text || v.name || v.link || JSON.stringify(v);
              }
              return `${k}=${v}`;
            })
            .join('; ');
          return `record_id=${r.record_id}  ${kv}`;
        })
        .join('\n');
    },
  },
  {
    name: 'feishu_bitable_create_record',
    description: '在多维表格里新增一条记录。fields 是 JSON 对象，键为字段名。',
    inputSchema: {
      type: 'object',
      properties: {
        base: { type: 'string', description: '多维表格链接或 app_token' },
        table_id: { type: 'string', description: 'table_id' },
        fields: { type: 'object', description: '字段名到值的映射，如 {"姓名":"张三","状态":"进行中"}' },
      },
      required: ['base', 'table_id', 'fields'],
      additionalProperties: false,
    },
    handler: async (a) => {
      const { token } = extractToken(a.base, ['base', 'bitable']);
      const fields = a.fields && typeof a.fields === 'object' ? a.fields : {};
      if (!Object.keys(fields).length) throw new Error('fields 不能为空');
      const j = await api('POST', `/open-apis/bitable/v1/apps/${token}/tables/${a.table_id}/records`, {
        body: { fields },
      });
      const id = (j.data && j.data.record && j.data.record.record_id) || '';
      return `✅ 已新增记录${id ? '（record_id=' + id + '）' : ''}`;
    },
  },
  {
    name: 'feishu_chat_members',
    description: '列出某个群的成员（open_id、姓名）。',
    inputSchema: {
      type: 'object',
      properties: {
        chat_id: { type: 'string', description: '群 chat_id' },
        page_size: { type: 'integer', description: '数量，默认 50' },
      },
      required: ['chat_id'],
      additionalProperties: false,
    },
    handler: async (a) => {
      const j = await api('GET', `/open-apis/im/v1/chats/${a.chat_id}/members`, {
        query: { page_size: Math.min(Number(a.page_size) || 50, 100), member_id_type: 'open_id' },
      });
      const items = (j.data && j.data.items) || [];
      if (!items.length) return '没有成员（或机器人不在该群）。';
      return items.map((m) => `${m.name || '(未知)'}  open_id=${m.member_id}`).join('\n');
    },
  },
];

/* ---------------------------------------------------------- JSON-RPC 主体 */

const SERVER_INFO = { name: 'feishu-connector', version: '1.0.0' };

function send(obj) {
  process.stdout.write(JSON.stringify(obj) + '\n');
}

function reply(id, result) {
  send({ jsonrpc: '2.0', id, result });
}

function replyError(id, code, message) {
  send({ jsonrpc: '2.0', id, error: { code, message } });
}

async function handle(msg) {
  const { id, method, params } = msg || {};

  // 通知类消息不需要回复
  if (method === 'notifications/initialized' || method === 'initialized') return;

  if (method === 'initialize') {
    return reply(id, {
      protocolVersion: (params && params.protocolVersion) || '2024-11-05',
      capabilities: { tools: {} },
      serverInfo: SERVER_INFO,
    });
  }

  if (method === 'ping') return reply(id, {});

  if (method === 'tools/list') {
    return reply(id, {
      tools: TOOLS.map((t) => ({
        name: t.name,
        description: t.description,
        inputSchema: t.inputSchema,
      })),
    });
  }

  if (method === 'tools/call') {
    const name = params && params.name;
    const args = (params && params.arguments) || {};
    const tool = TOOLS.find((t) => t.name === name);
    if (!tool) {
      return reply(id, {
        content: [{ type: 'text', text: `未知工具：${name}` }],
        isError: true,
      });
    }
    try {
      const out = await tool.handler(args);
      return reply(id, {
        content: [{ type: 'text', text: String(out ?? '') }],
        isError: false,
      });
    } catch (e) {
      log('工具 ' + name + ' 失败：' + (e && e.message));
      return reply(id, {
        content: [{ type: 'text', text: '调用失败：' + ((e && e.message) || e) }],
        isError: true,
      });
    }
  }

  if (method === 'resources/list') return reply(id, { resources: [] });
  if (method === 'prompts/list') return reply(id, { prompts: [] });

  // 未知方法：MCP 规范要求返回 method not found，但不要崩
  if (id !== undefined) replyError(id, -32601, 'Method not found: ' + method);
}

/* ------------------------------------------------------------------ 入口 */

let buf = '';
process.stdin.setEncoding('utf8');
process.stdin.on('data', (chunk) => {
  buf += chunk;
  let idx;
  while ((idx = buf.indexOf('\n')) >= 0) {
    const line = buf.slice(0, idx).trim();
    buf = buf.slice(idx + 1);
    if (!line) continue;
    let msg;
    try {
      msg = JSON.parse(line);
    } catch (e) {
      log('无法解析的输入：' + line.slice(0, 120));
      continue;
    }
    handle(msg).catch((e) => {
      log('处理消息异常：' + (e && e.stack));
      if (msg && msg.id !== undefined) {
        replyError(msg.id, -32603, String((e && e.message) || e));
      }
    });
  }
});

process.stdin.on('end', () => process.exit(0));
process.on('uncaughtException', (e) => log('uncaught: ' + (e && e.stack)));
process.on('unhandledRejection', (e) => log('unhandled: ' + (e && e.stack)));

log('started, appId=' + (APP_ID ? APP_ID.slice(0, 8) + '…' : '(未配置)') +
    ', identity=' + (USER_TOKEN ? 'user' : 'tenant') + ', tools=' + TOOLS.length);
