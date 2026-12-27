package com.ljk.wbmobile;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.SecureRandom;

/* loaded from: classes.dex */
final class Engine {
    // v3：随包补充 product.external.json（国际版登录域名），旧装机也需要重新解包一次
    private static final String ENGINE_VER = "3";
    static final int PORT = 8891;
    /** /v1 外部兼容接口的独立引擎端口：使用单独的中性系统提示词文件。 */
    static final int EXT_PORT = 8892;
    private static final String TAG = "WbEngine";
    private static volatile String lastError;
    private static Process proc;
    private static final String[][] LIBS = {new String[]{"libz_1.so", "libz.so.1"}, new String[]{"libcares.so", "libcares.so"}, new String[]{"libsqlite3.so", "libsqlite3.so"}, new String[]{"libffi.so", "libffi.so"}, new String[]{"libcrypto_3.so", "libcrypto.so.3"}, new String[]{"libssl_3.so", "libssl.so.3"}, new String[]{"libicui18n_78.so", "libicui18n.so.78"}, new String[]{"libicuuc_78.so", "libicuuc.so.78"}, new String[]{"libicudata_78.so", "libicudata.so.78"}, new String[]{"libcxx_shared.so", "libc++_shared.so"}};
    private static volatile boolean guardOn = false;
    private static volatile long lastStopAt = 0;
    private static volatile String cwdCache;

    private Engine() {
    }

    static String lastError() {
        return lastError;
    }

    static File libDir(Context context) {
        return new File(context.getFilesDir(), "lib");
    }

    static File engineDir(Context context) {
        return new File(context.getFilesDir(), "engine");
    }

    static File homeDir(Context context) {
        return homeDir(context, Priv.levelNoProbe(context));
    }

    static File homeDir(Context context, int i) {
        File primary = new File(context.getFilesDir(), "home");
        File alt = new File(context.getFilesDir(), "home2");
        // 老装机上 home 可能被 root 占住（引擎曾以 root 跑过），
        // 当前又没有 root 可修时改用一个干净的 HOME，否则会一直卡在未登录。
        if (primary.exists() && !primary.canWrite() && alt.exists() && alt.canWrite()) {
            return alt;
        }
        return primary;
    }

    static File settingsFile(Context context) {
        return settingsFile(context, Priv.levelNoProbe(context));
    }

    /** 仅显式开启时替换原生自动记忆，升级不改变原行为。 */
    static boolean memoryEnabled(Context context) {
        try {
            return "1".equals(context.getSharedPreferences("wb_ui", 0).getString("memory.enabled", "0"));
        } catch (Throwable th) {
            return false;
        }
    }

    static File settingsFile(Context context, int i) {
        return new File(homeDir(context, i), ".codebuddy/settings.json");
    }

    static synchronized String password(Context context) {
        Secrets vault = new Secrets(context, "engine");
        String value = vault.read("password");
        if (value.isEmpty()) {
            value = randomPassword();
            vault.save("password", value);
        }
        return value;
    }

    private static String randomPassword() {
        SecureRandom secureRandom = new SecureRandom();
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 32; i++) {
            sb.append("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".charAt(secureRandom.nextInt("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".length())));
        }
        return sb.toString();
    }

    static boolean healthy() {
        return healthAt(PORT);
    }

    static boolean externalHealthy() {
        return healthAt(EXT_PORT);
    }

    private static boolean healthAt(int port) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/v1/health").openConnection(java.net.Proxy.NO_PROXY);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(900);
            conn.setReadTimeout(1500);
            conn.setRequestProperty("x-codebuddy-request", "1");
            int code = conn.getResponseCode();
            return code > 0 && code < 500;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    static boolean ours(Context context) {
        return ours(password(context));
    }

    static boolean ours(String str) {
        return oursAt(PORT, str);
    }

    private static boolean oursAt(int port, String str) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/v1/auth/login").openConnection(java.net.Proxy.NO_PROXY);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(900);
            conn.setReadTimeout(1500);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("x-codebuddy-request", "1");
            byte[] bytes = new org.json.JSONObject().put("password", str).toString().getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(bytes.length);
            OutputStream out = conn.getOutputStream();
            out.write(bytes);
            out.close();
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    static synchronized String start(Context context) {
        synchronized (Engine.class) {
            lastError = null;
            String password = password(context);
            removeLegacyPasswords(context);
            File nodeBinary = new File(context.getApplicationInfo().nativeLibraryDir, "libnode.so");
            // 引擎已在运行时也要确认计划钩子脚本与 settings 条目就绪且版本正确；未就绪不当作已受保护。
            if (ours(password)) {
                boolean ready = PlanHooks.ensure(context, homeDir(context), nodeBinary);
                PlanGate.setProtectionReady(ready, ready ? "" : "计划保护未就绪，请点击重试");
                if (!ready) {
                    lastError = "计划保护未就绪，请点击重试";
                    return null;
                }
                return password(context);
            }
            if (healthy()) {
                Log.e(TAG, "端口 8891 已被其它进程占用，且密码不匹配");
                lastError = "端口 8891 被别的进程占用了，不是本应用的引擎。";
                return null;
            }
            if (proc != null && proc.isAlive()) {
                lastError = "引擎正在启动，请稍后重试";
                return null;
            }
            int level = Priv.level(context);
            File home = homeDir(context, level);
            try {
                unpackLibs(context);
                unpackEngine(context);
                // 老装机上 home/.codebuddy 可能被 root 占过，先把属主收回来；
                // 引擎自己固定以应用身份启动，不再随特权档位换 uid。
                Priv.repairHome(context, level, home);
                home = homeDir(context, level);
                if (home.exists() && !home.canWrite()) {
                    File alt = new File(context.getFilesDir(), "home2");
                    if (alt.exists() || alt.mkdirs()) {
                        Log.w(TAG, "home 不可写，改用 " + alt);
                        home = alt;
                    }
                }
                File file = new File(context.getApplicationInfo().nativeLibraryDir, "libnode.so");
                if (!file.exists()) {
                    lastError = "node 运行时不存在：" + file;
                    return null;
                }
                File file2 = new File(engineDir(context), "codebuddy-lite-wb.mjs");
                if (!file2.exists()) {
                    lastError = "引擎脚本不存在：" + file2;
                    return null;
                }
                boolean useMemory = memoryEnabled(context);
                // 启动前按当前环境/预设/记忆开关写入分层系统提示词文件；
                // 引擎通过 --system-prompt-file 读取，且每次模型请求会重新读文件。
                PromptManager.syncForEngineStart(context, home, useMemory);
                boolean hookReady = PlanHooks.ensure(context, home, file);
                PlanGate.setProtectionReady(hookReady, hookReady ? "" : "计划保护未就绪，请点击重试");
                if (!hookReady) {
                    lastError = "计划保护未就绪，请点击重试";
                    return null;
                }
                ProcessBuilder launch = new ProcessBuilder("/system/bin/sh", "-c",
                        buildScript(context, home, file, file2, useMemory));
                launch.redirectErrorStream(true);
                launch.environment().put("CODEBUDDY_GATEWAY_PASSWORD", password);
                launch.environment().put("WB_PRIV_TOKEN", LocalServer.keys().exec);
                launch.environment().put("WB_MCP_TOKEN", LocalServer.keys().mcp);
                String readProcess = readProcess(launch.start(), 8000L);
                if (readProcess != null && readProcess.contains("WBFAIL")) {
                    lastError = "引擎进程启动失败";
                    return null;
                }
                for (int i = 0; i < 160 && !healthy(); i++) {
                    Thread.sleep(250L);
                }
                if (!healthy()) {
                    lastError = "引擎 40 秒内没起来。";
                    Log.e(TAG, lastError);
                    return null;
                }
                if (!ours(password)) {
                    lastError = "引擎已启动，但本地认证失败。";
                    return null;
                }
                context.getSharedPreferences("wb_ui", 0).edit()
                        .putString("memory.active", useMemory ? "1" : "0")
                        .putString("memory.prompt", useMemory ? "79" : "").apply();
                return password;
            } catch (Exception e) {
                lastError = "启动失败：" + e;
                Log.e(TAG, "启动失败", e);
                return null;
            }
        }
    }

    /** 用户点击「重试」：重新安装并核验计划钩子，恢复就绪标记后刷新提示词环境。 */
    static synchronized boolean repairPlan(Context context) {
        if (context == null) return false;
        try {
            File node = new File(context.getApplicationInfo().nativeLibraryDir, "libnode.so");
            File home = homeDir(context);
            boolean ready = PlanHooks.ensure(context, home, node);
            PlanGate.setProtectionReady(ready, ready ? "" : "计划保护未就绪，请点击重试");
            if (ready) {
                lastError = null;
                PromptManager.refreshAsync(context);
            }
            return ready;
        } catch (Throwable th) {
            PlanGate.setProtectionReady(false, "计划保护未就绪，请点击重试");
            return false;
        }
    }

    /**
     * 按需启动 /v1 外部接口的独立引擎（端口 8892），只加载中性提示词文件，
     * 不读取个人预设/记忆，与主会话并发时不会轮流改写同一个提示词文件。
     */
    static synchronized boolean ensureExternal(Context context) {
        if (context == null) return false;
        try {
            String password = password(context);
            if (externalHealthy()) return oursAt(EXT_PORT, password);
            WbAcpClient.external().reset();
            File node = new File(context.getApplicationInfo().nativeLibraryDir, "libnode.so");
            File script = new File(engineDir(context), "codebuddy-lite-wb.mjs");
            if (!node.isFile() || !script.isFile()) return false;
            File home = homeDir(context);
            PromptManager.syncExternalForStart(context, home, memoryEnabled(context));
            ProcessBuilder launch = new ProcessBuilder("/system/bin/sh", "-c",
                    buildExternalScript(context, home, node, script));
            launch.redirectErrorStream(true);
            launch.environment().put("CODEBUDDY_GATEWAY_PASSWORD", password);
            launch.environment().put("WB_PRIV_TOKEN", LocalServer.keys().exec);
            launch.environment().put("WB_MCP_TOKEN", LocalServer.keys().mcp);
            readProcess(launch.start(), 2000L);
            for (int i = 0; i < 80 && !externalHealthy(); i++) {
                try {
                    Thread.sleep(250L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            boolean ok = externalHealthy() && oursAt(EXT_PORT, password);
            if (!ok) GwLog.i("external engine not ready on " + EXT_PORT);
            return ok;
        } catch (Throwable th) {
            GwLog.i("external engine start failed: " + th.getClass().getSimpleName());
            return false;
        }
    }

    private static String buildExternalScript(Context context, File home, File node, File script) {
        String absolutePath = home.getAbsolutePath();
        String tmp = new File(context.getCacheDir(), "tmp").getAbsolutePath();
        StringBuilder sb = new StringBuilder(2048);
        sb.append("exec 2>&1\n");
        sb.append("export HOME='").append(absolutePath).append("'\n");
        sb.append("export LD_LIBRARY_PATH='").append(libDir(context).getAbsolutePath()).append("'\n");
        sb.append("export TMPDIR='").append(tmp).append("'\n");
        sb.append("export OPENSSL_CONF=/dev/null\n");
        sb.append("export SSL_CERT_DIR=/system/etc/security/cacerts\n");
        sb.append("export SHELL=/system/bin/sh\n");
        sb.append("export NODE_ENV=production\n");
        sb.append("export BASH_DEFAULT_TIMEOUT_MS=600000\n");
        sb.append("export BASH_MAX_TIMEOUT_MS=1800000\n");
        sb.append("export PATH='/system/bin:/system/xbin'\n");
        // 外部接口引擎固定关闭引擎原生自动记忆，且提示词文件为独立中性版本。
        sb.append("export CODEBUDDY_DISABLE_AUTO_MEMORY=1\n");
        sb.append("export CODEBUDDY_MEMORY_RELEVANCE_DISABLED=1\n");
        sb.append("export CODEBUDDY_MEMORY_EXTRACTION_DISABLED=1\n");
        sb.append("export CODEBUDDY_CODE_DISABLE_AUTO_MEMORY=1\n");
        sb.append("export CODEBUDDY_TEAM_MEMORY_ENABLED=0\n");
        sb.append("export CODEBUDDY_TYPED_MEMORY_ENABLED=false\n");
        sb.append("umask 077\nmkdir -p \"$HOME/.codebuddy\" \"$TMPDIR\" || exit 1\n");
        sb.append(buildPrivBin(home, node, LocalServer.currentPort(), ".wb-bin-external"));
        sb.append("cd /sdcard 2>/dev/null || cd /\n");
        sb.append("NOHUP=nohup; command -v nohup >/dev/null 2>&1 || NOHUP=\n");
        sb.append("$NOHUP '").append(node.getAbsolutePath()).append("' '")
                .append(script.getAbsolutePath()).append("' --serve --host 127.0.0.1 --port ")
                .append(EXT_PORT).append(" --auth password")
                .append(PromptManager.externalLaunchArgs(home)).append(" >/dev/null 2>&1 &\n");
        sb.append("echo WBOk\n");
        return sb.toString();
    }

    private static String buildPrivBin(File file, File file2, int i, String binDir) {
        String absolutePath = new File(file, binDir).getAbsolutePath();
        StringBuilder sb = new StringBuilder(2048);
        sb.append("export WB_PRIV_PORT=").append(i).append("\n");
        sb.append("export WB_NODE='").append(file2.getAbsolutePath()).append("'\n");
        sb.append("export WB_BIN='").append(absolutePath).append("'\n");
        sb.append("mkdir -p \"$WB_BIN\" 2>/dev/null || true\n");
        sb.append("cat > \"$WB_BIN/priv.js\" <<'WBEOS'\n");
        sb.append("const http=require('http');\n");
        sb.append("const token=process.env.WB_PRIV_TOKEN||'';\n");
        sb.append("const port=parseInt(process.env.WB_PRIV_PORT||'0',10);\n");
        sb.append("const cmd=process.argv[2];\n");
        sb.append("if(!cmd){process.stderr.write('wbpriv: 缺少命令\\n');process.exit(2);}\n");
        sb.append("function shq(x){return \"'\"+String(x).replace(/'/g,\"'\\\\''\")+\"'\";}\n");
        sb.append("let script=cmd==='priv'?process.argv.slice(3).join(' '):[cmd].concat(process.argv.slice(3)).map(shq).join(' ');\n");
        sb.append("const body=Buffer.from(script,'utf8');\n");
        sb.append("const req=http.request({host:'127.0.0.1',port:port,path:'/_exec',method:'POST',headers:{'x-wb-token':token,'content-type':'text/plain','content-length':body.length}},res=>{const c=[];res.on('data',d=>c.push(d));res.on('end',()=>{process.stdout.write(Buffer.concat(c));const code=parseInt(res.headers['x-wb-code']||'0',10);process.exit(isNaN(code)?0:code);});});\n");
        sb.append("req.on('error',e=>{process.stderr.write('wbpriv: 连不上本地服务 ('+port+')：'+e.message+'\\n');process.exit(127);});\n");
        sb.append("req.end(body);\n");
        sb.append("WBEOS\n");
        sb.append("for c in am pm settings cmd dumpsys input screencap screenrecord wm svc content appops priv; do\n");
        sb.append("  printf '#!/system/bin/sh\\nexec \"$WB_NODE\" \"$WB_BIN/priv.js\" %s \"$@\"\\n' \"$c\" > \"$WB_BIN/$c\"\n");
        sb.append("  chmod 755 \"$WB_BIN/$c\"\n");
        sb.append("done\n");
        sb.append("export PATH=\"$WB_BIN:/system/bin:/system/xbin\"\n");
        return sb.toString();
    }

    private static String buildScript(Context context, File file, File file2, File file3, boolean useMemory) {
        String absolutePath = file.getAbsolutePath();
        String absolutePath2 = new File(context.getCacheDir(), "tmp").getAbsolutePath();
        StringBuilder sb = new StringBuilder(2048);
        sb.append("exec 2>&1\n");
        sb.append("export HOME='").append(absolutePath).append("'\n");
        sb.append("export LD_LIBRARY_PATH='").append(libDir(context).getAbsolutePath()).append("'\n");
        sb.append("export TMPDIR='").append(absolutePath2).append("'\n");
        sb.append("export OPENSSL_CONF=/dev/null\n");
        sb.append("export SSL_CERT_DIR=/system/etc/security/cacerts\n");
        sb.append("export SHELL=/system/bin/sh\n");
        sb.append("export NODE_ENV=production\n");
        sb.append("export BASH_DEFAULT_TIMEOUT_MS=600000\n");
        sb.append("export BASH_MAX_TIMEOUT_MS=1800000\n");
        sb.append("export PATH='/system/bin:/system/xbin'\n");
        // ★ 智能记忆开关：开启时用引擎受支持的启动环境变量，把原生自动记忆关掉，由 App 统一控制
        //   （否则两边会同时注入/自动提取，违反“不要同时运行两套自动记忆”）。
        //   · CODEBUDDY_DISABLE_AUTO_MEMORY=1      → MemoryContextInterceptor 直接短路（不注入 MEMORY.md，
        //                                            也不跑相关性辅助模型筛选）；MemoryExtractionService 同样读到它 → 不提取
        //   · CODEBUDDY_MEMORY_RELEVANCE_DISABLED=1 / CODEBUDDY_MEMORY_EXTRACTION_DISABLED=1 → 双保险
        //   · CODEBUDDY_CODE_DISABLE_AUTO_MEMORY=1 → agent 级 MEMORY.md 不再注入
        //   · CODEBUDDY_TEAM_MEMORY_ENABLED=0 / CODEBUDDY_TYPED_MEMORY_ENABLED=false
        //   关闭开关后这些变量不再注入 → 引擎回到旧行为（原生记忆照常工作），不改用户 settings.json。
        if (useMemory) {
            sb.append("export CODEBUDDY_DISABLE_AUTO_MEMORY=1\n");
            sb.append("export CODEBUDDY_MEMORY_RELEVANCE_DISABLED=1\n");
            sb.append("export CODEBUDDY_MEMORY_EXTRACTION_DISABLED=1\n");
            sb.append("export CODEBUDDY_CODE_DISABLE_AUTO_MEMORY=1\n");
            sb.append("export CODEBUDDY_TEAM_MEMORY_ENABLED=0\n");
            sb.append("export CODEBUDDY_TYPED_MEMORY_ENABLED=false\n");
        }
        sb.append("umask 077\nmkdir -p \"$HOME/.codebuddy\" \"$TMPDIR\" || exit 1\n");
        sb.append(buildPrivBin(file, file2, LocalServer.currentPort(), ".wb-bin"));
        sb.append("cd /sdcard 2>/dev/null || cd /\n");
        sb.append("NOHUP=nohup; command -v nohup >/dev/null 2>&1 || NOHUP=\n");
        sb.append("$NOHUP '").append(file2.getAbsolutePath()).append("' ").append("'").append(file3.getAbsolutePath()).append("' ").append("--serve --host 127.0.0.1 --port ").append(PORT).append(" --auth password")
                .append(PromptManager.launchArgs(file)).append(" >/dev/null 2>&1 &\n");
        sb.append("pid=$!\n");
        sb.append("sleep 1\n");
        sb.append("if kill -0 $pid 2>/dev/null; then\n");
        sb.append("  echo WBOk\n");
        sb.append("else\n");
        sb.append("  echo WBFAIL\n");
        sb.append("fi\n");
        return sb.toString();
    }

    /** 引擎优先读取 CODEBUDDY_GATEWAY_PASSWORD；保留用户设置，只移除旧口令。 */
    private static void removeLegacyPasswords(Context context) {
        for (String home : new String[]{"home", "home2"}) {
            for (String name : new String[]{"settings.json", "settings.json.wb.bak"}) {
                File f = new File(context.getFilesDir(), home + "/.codebuddy/" + name);
                if (!f.isFile()) continue;
                android.util.AtomicFile settings = new android.util.AtomicFile(f);
                FileOutputStream out = null;
                try {
                    org.json.JSONObject obj = new org.json.JSONObject(readAll(f));
                    org.json.JSONObject gw = obj.optJSONObject("gateway");
                    if (gw == null || !gw.has("password")) continue;
                    gw.remove("password");
                    out = settings.startWrite();
                    out.write(obj.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    settings.finishWrite(out);
                } catch (Exception failure) {
                    if (out != null) settings.failWrite(out);
                    GwLog.i("旧引擎配置迁移失败");
                }
            }
        }
    }

    /** 引擎启动脚本执行 `cd /sdcard 2>/dev/null || cd /`，这里用同样规则取实际工作目录（缓存）。 */
    static String engineCwd(Context context) {
        String cached = cwdCache;
        if (cached != null && !cached.isEmpty()) return cached;
        String result = "/sdcard";
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/sh", "-c", "cd /sdcard 2>/dev/null && pwd || (cd / && pwd)")
                    .redirectErrorStream(true).start();
            if (p.waitFor(800, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                InputStream in = p.getInputStream();
                byte[] buf = new byte[512];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                String out = new String(bos.toByteArray(), "UTF-8").trim();
                if (out.startsWith("/") && out.length() < 256 && out.indexOf('\n') < 0) result = out;
            } else {
                p.destroy();
            }
        } catch (Throwable ignored) {
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
        cwdCache = result;
        return result;
    }

    static void stop(Context context) {
        lastStopAt = System.currentTimeMillis();
        WbAcpClient.external().reset();
        if (proc != null) {
            try {
                proc.destroy();
            } catch (Throwable th) {
            }
            proc = null;
        }
        try {
            readProcess(Priv.execHighest(context, "pkill -f 'codebuddy-lite-wb[.]mjs'; sleep 1"), 6000L);
        } catch (Throwable th2) {
        }
    }

    static void startGuard(final Context context) {
        if (guardOn) {
            return;
        }
        guardOn = true;
        Thread thread = new Thread(new Runnable() { // from class: com.ljk.wbmobile.Engine.0
            @Override // java.lang.Runnable
            public final void run() {
                Engine.lambda$startGuard$0(context);
            }
        }, "wb-engine-guard");
        thread.setDaemon(true);
        thread.start();
    }

    static /* synthetic */ void lambda$startGuard$0(Context context) {
        int i = 0;
        while (guardOn) {
            try {
                Thread.sleep(20000L);
                if (healthy()) {
                    i = 0;
                } else if (System.currentTimeMillis() - lastStopAt < 90000) {
                    i = 0;
                } else {
                    i++;
                    if (i >= 2) {
                        try {
                            start(context);
                        } catch (Throwable th) {
                        }
                        i = 0;
                    }
                }
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static void unpackLibs(Context context) throws IOException {
        String str = context.getApplicationInfo().nativeLibraryDir;
        File libDir = libDir(context);
        if (!libDir.exists() && !libDir.mkdirs()) {
            throw new IOException("创建 lib 目录失败");
        }
        for (String[] strArr : LIBS) {
            File file = new File(str, strArr[0]);
            File file2 = new File(libDir, strArr[1]);
            if (!file.exists()) {
                Log.w(TAG, "缺库：" + strArr[0]);
            } else if (!file2.exists() || file2.length() != file.length()) {
                copyFile(file, file2);
            }
        }
    }

    private static void unpackEngine(Context context) throws IOException {
        File engineDir = engineDir(context);
        File file = new File(engineDir, ".ver");
        if (file.exists() && ENGINE_VER.equals(readAll(file).trim())) {
            return;
        }
        deleteTree(engineDir);
        if (!engineDir.mkdirs()) {
            throw new IOException("创建 engine 目录失败");
        }
        copyAsset(context.getAssets(), "engine", engineDir);
        writeAll(file, ENGINE_VER);
    }

    private static void copyAsset(AssetManager assetManager, String str, File file) throws IOException {
        String[] list = assetManager.list(str);
        if (list != null && list.length > 0) {
            if (!file.exists() && !file.mkdirs()) {
                throw new IOException("建目录失败 " + file);
            }
            for (String str2 : list) {
                copyAsset(assetManager, str + "/" + str2, new File(file, str2));
            }
            return;
        }
        InputStream open = assetManager.open(str);
        FileOutputStream fileOutputStream = new FileOutputStream(file);
        try {
            byte[] bArr = new byte[65536];
            while (true) {
                int read = open.read(bArr);
                if (read > 0) {
                    fileOutputStream.write(bArr, 0, read);
                } else {
                    return;
                }
            }
        } finally {
            open.close();
            fileOutputStream.close();
        }
    }

    private static String readProcess(final Process process, long j) {
        if (process == null) {
            return null;
        }
        final StringBuilder sb = new StringBuilder();
        Thread thread = new Thread(new Runnable() { // from class: com.ljk.wbmobile.Engine.1
            @Override // java.lang.Runnable
            public final void run() {
                Engine.lambda$readProcess$1(process, sb);
            }
        }, "wb-proc-out");
        thread.setDaemon(true);
        thread.start();
        try {
            Priv.waitFor(process, j);
        } catch (Exception e) {
        }
        try {
            thread.join(1500L);
        } catch (Exception e2) {
        }
        return sb.toString();
    }

    static /* synthetic */ void lambda$readProcess$1(Process process, StringBuilder sb) {
        try {
            BufferedReader bufferedReader = new BufferedReader(new InputStreamReader(process.getInputStream(), "UTF-8"));
            while (true) {
                try {
                    String readLine = bufferedReader.readLine();
                    if (readLine != null) {
                        if (sb.length() < 8000) {
                            sb.append(readLine).append('\n');
                        }
                    } else {
                        bufferedReader.close();
                        return;
                    }
                } finally {
                }
            }
        } catch (Exception e) {
        }
    }

    private static void copyFile(File file, File file2) throws IOException {
        FileInputStream fileInputStream = new FileInputStream(file);
        try {
            FileOutputStream fileOutputStream = new FileOutputStream(file2);
            try {
                byte[] bArr = new byte[65536];
                while (true) {
                    int read = fileInputStream.read(bArr);
                    if (read > 0) {
                        fileOutputStream.write(bArr, 0, read);
                    } else {
                        fileOutputStream.close();
                        fileInputStream.close();
                        return;
                    }
                }
            } finally {
            }
        } catch (Throwable th) {
            try {
                fileInputStream.close();
            } catch (Throwable th2) {
                th.addSuppressed(th2);
            }
            throw th;
        }
    }

    private static String readAll(File file) throws IOException {
        FileInputStream fileInputStream = new FileInputStream(file);
        try {
            ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
            byte[] bArr = new byte[8192];
            while (true) {
                int read = fileInputStream.read(bArr);
                if (read > 0) {
                    byteArrayOutputStream.write(bArr, 0, read);
                } else {
                    String str = new String(byteArrayOutputStream.toByteArray(), "UTF-8");
                    fileInputStream.close();
                    return str;
                }
            }
        } catch (Throwable th) {
            try {
                fileInputStream.close();
            } catch (Throwable th2) {
                th.addSuppressed(th2);
            }
            throw th;
        }
    }

    private static void writeAll(File file, String str) throws IOException {
        FileOutputStream fileOutputStream = new FileOutputStream(file);
        try {
            fileOutputStream.write(str.getBytes("UTF-8"));
            fileOutputStream.close();
        } catch (Throwable th) {
            try {
                fileOutputStream.close();
            } catch (Throwable th2) {
                th.addSuppressed(th2);
            }
            throw th;
        }
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] listFiles = file.listFiles();
        if (listFiles != null) {
            for (File file2 : listFiles) {
                deleteTree(file2);
            }
        }
        file.delete();
    }
}
