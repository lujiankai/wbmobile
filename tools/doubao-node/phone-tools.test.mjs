import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { once } from 'node:events';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';

test('stdio MCP → 手机本地网关，限制工具范围及回传字段', async t => {
  let calls = 0;
  const server = http.createServer((req, res) => {
    calls++;
    assert.equal(req.url, '/_vscreen');
    assert.equal(req.method, 'GET');
    assert.equal(req.headers['x-wb-token'], 'local-test-key');
    if (calls === 2) res.writeHead(403);
    res.end(JSON.stringify({ok:true,running:true,width:1080,height:2340,jar:'private-path'}));
  });
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  t.after(() => server.close());
  const child = spawn(process.execPath,[fileURLToPath(new URL('./phone-tools.mjs',import.meta.url))],{
    env:{...process.env,WB_PRIV_PORT:String(server.address().port),WB_PRIV_TOKEN:'local-test-key'}
  });
  let data='';
  child.stdout.on('data',chunk=>data+=chunk);
  const send=(id,method,params={})=>child.stdin.write(JSON.stringify({jsonrpc:'2.0',id,method,params})+'\n');
  send(1,'initialize',{protocolVersion:'2025-06-18'});
  send(undefined,'notifications/initialized');
  send(2,'tools/list');
  send(3,'tools/call',{name:'phone_vscreen_status'});
  send(4,'tools/call',{name:'phone_vscreen_status'});
  send(5,'tools/call',{name:'arbitrary_command'});
  child.stdin.end();
  assert.equal((await once(child,'close'))[0],0);
  const rows=data.trim().split('\n').map(x=>JSON.parse(x));
  assert.deepEqual(rows.map(r=>r.id),[1,2,3,4,5]);
  assert.equal(rows[0].result.protocolVersion,'2025-06-18');
  assert.equal(rows[1].result.tools[0].name,'phone_vscreen_status');
  assert.deepEqual(JSON.parse(rows[2].result.content[0].text),{running:true,width:1080,height:2340});
  assert.equal(rows[3].result.isError,true);
  assert.equal(rows[4].error.code,-32602);
  assert.equal(calls,2);
  assert.doesNotMatch(data,/local-test-key|private-path/);
});
