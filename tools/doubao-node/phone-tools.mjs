// Local stdio MCP adapter. The host supplies the same environment as Engine.java.
// Only expose virtual display status. No shell, raw network proxy or arbitrary paths.
import { createInterface } from 'node:readline';

const port = Number(process.env.WB_PRIV_PORT);
const token = process.env.WB_PRIV_TOKEN;
const name = 'phone_vscreen_status';
const versions = ['2024-11-05', '2025-03-26', '2025-06-18', '2025-11-25'];

async function status() {
  if (!Number.isInteger(port) || port < 1 || port > 65535 || !token) {
    throw Error('未连接手机工具服务');
  }
  const res = await fetch('http://127.0.0.1:' + port + '/_vscreen', {
    headers: { 'x-wb-token': token },
    redirect: 'error',
    signal: AbortSignal.timeout(5000)
  });
  if (!res.ok) throw Error('手机工具服务未就绪');
  const s = await res.json();
  if (s.ok === false || typeof s.running !== 'boolean') throw Error('虚拟屏状态无效');
  const out = { running: s.running };
  for (const key of ['width', 'height', 'dpi']) {
    if (Number.isSafeInteger(s[key]) && s[key] > 0) out[key] = s[key];
  }
  return JSON.stringify(out);
}

function write(obj) {
  process.stdout.write(JSON.stringify({ jsonrpc: '2.0', ...obj }) + '\n');
}
const lines = createInterface({ input: process.stdin, crlfDelay: Infinity });
for await (const line of lines) {
  let request;
  try { request = JSON.parse(line); }
  catch { write({ id:null, error:{ code:-32700, message:'Parse error' } }); continue; }
  if (request?.jsonrpc !== '2.0' || typeof request.method !== 'string') {
    write({ id:null, error:{ code:-32600, message:'Invalid request' } });
    continue;
  }
  const {id, method, params} = request;
  if (id == null) continue;
  const result = data => write({ id, result:data });
  if (method === 'initialize') {
    result({
      protocolVersion: versions.includes(params?.protocolVersion) ? params.protocolVersion : versions.at(-1),
      capabilities: { tools:{} },
      serverInfo: { name:'wb-phone-probe', version:'0.1.0' }
    });
  } else if (method === 'ping') result({});
  else if (method === 'tools/list') {
    result({ tools:[{
      name, description:'读取安卓虚拟屏运行状态和分辨率',
      inputSchema:{ type:'object', properties:{}, additionalProperties:false },
      annotations:{readOnlyHint:true}
    }] });
  } else if (method === 'tools/call') {
    if (params?.name !== name || Object.keys(params.arguments ?? {}).length) {
      write({id, error:{code:-32602, message:'未提供此工具或参数'}});
      continue;
    }
    try { result({ content:[{type:'text', text:await status()}] }); }
    catch { result({ isError:true, content:[{type:'text', text:'无法读取虚拟屏，请检查本机服务和授权'}] }); }
  } else write({id, error:{code:-32601, message:'Method not found'}});
}
