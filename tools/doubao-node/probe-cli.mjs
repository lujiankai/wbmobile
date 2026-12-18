// Inspect an integrity-checked official router with no account, network fetch or real device.
import { spawnSync } from 'node:child_process';
import { resolve } from 'node:path';
const file = resolve(process.argv[2]);
for (const args of [null, ['acp','--help'], ['acp','serve']]) {
  const probe = "global.fetch=undefined;" + (args ? (
    "const io={isTerminal:()=>false,write:s=>{console.log(Buffer.from(s).toString());return Buffer.byteLength(s)}};"+
    "global.Aha={args:"+JSON.stringify(args)+",stdin:io,stdout:io,stderr:io,"+
    "workerHost:{invokeWithoutResponse(n){console.log('host',n)},invoke(n){throw Error('missing:'+n)}}};"
  ) : "") + "require(process.argv[1])";
  const r=spawnSync(process.execPath,["--permission","--allow-fs-read="+file,"-e",probe,file],{
    env:{SystemRoot:process.env.SystemRoot},encoding:'utf8',timeout:3000,maxBuffer:1000000
  });
  if (r.error) throw r.error;
  console.log(args, r.status, r.stdout.slice(0,1400),r.stderr.slice(-300));
}
