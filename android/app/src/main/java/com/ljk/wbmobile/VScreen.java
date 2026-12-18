package com.ljk.wbmobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/* loaded from: classes.dex */
final class VScreen {
    private static final String ASSET = "vscreen/vscreen.jar";
    private static final String DIR = "/data/local/tmp";
    private static final String JAR = "/data/local/tmp/wb-vscreen.jar";
    private static final String K_PORT = "vscreen_port";
    private static final String K_TOKEN = "vscreen_token";
    private static final Object LOCK = new Object();
    private static final String LOG = "/data/local/tmp/wb-vscreen.log";
    private static final String PID = "/data/local/tmp/wb-vscreen.pid";
    /**
     * 虚拟屏相对真机的缩放比。
     *
     * ★ 1.0 = 与真机同尺寸（1272×2772@560）。
     *   之前是 0.75，屏比真机小一圈，窗口布局和真机不一致，
     *   在虚拟屏里调出来的 UI 拿到真机上看会偏，所以改成 1:1。
     */
    private static final double SCALE = 1.0d;
    private static final String STOP = "/data/local/tmp/wb-vscreen.stop";
    private static final String TAG = "WbVScreen";

    private VScreen() {
    }

    static SharedPreferences sp(Context context) {
        return context.getSharedPreferences("vscreen", 0);
    }

    static int port(Context context) {
        return sp(context).getInt(K_PORT, 8899);
    }

    static String token(Context context) {
        return new Secrets(context, "vscreen").read(K_TOKEN);
    }

    static boolean alive(Context context) {
        try {
            String http = http(context, "GET", "/health", null, 1500);
            if (http != null) {
                return http.contains("\"ok\":true");
            }
            return false;
        } catch (Throwable th) {
            return false;
        }
    }

    static int displayId(Context context) {
        int indexOf;
        try {
            String http = http(context, "GET", "/vscreen/status", null, 1500);
            if (http == null || (indexOf = http.indexOf("\"displayId\":")) < 0) {
                return -1;
            }
            int i = indexOf + 12;
            int i2 = i;
            while (i2 < http.length() && (http.charAt(i2) == '-' || Character.isDigit(http.charAt(i2)))) {
                i2++;
            }
            return Integer.parseInt(http.substring(i, i2));
        } catch (Throwable th) {
            return -1;
        }
    }

    private static int[] targetSize(Context context) {
        try {
            // ★ 必须用真实物理尺寸（getRealMetrics），不能用 getResources().getDisplayMetrics()：
            //   后者拿到的是 App 窗口可用区域，会被状态栏 / 导航栏 / 手势条 / 分屏裁掉一部分，
            //   导致虚拟屏比真机矮一截（实测真机 1272×2772，窗口 metrics 只有 1272×2629）。
            DisplayMetrics displayMetrics = new DisplayMetrics();
            boolean gotReal = false;
            try {
                DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
                Display d = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
                if (d != null) {
                    d.getRealMetrics(displayMetrics);
                    gotReal = true;
                }
            } catch (Throwable ignored) {
            }
            if (!gotReal) {
                // 兜底：老办法（窗口 metrics），至少能用
                displayMetrics = context.getResources().getDisplayMetrics();
            }
            int min = Math.min(displayMetrics.widthPixels, displayMetrics.heightPixels);
            int max = Math.max(displayMetrics.widthPixels, displayMetrics.heightPixels);
            int i = displayMetrics.densityDpi;
            if (min >= 320 && max >= 320 && i > 0) {
                int round = (int) Math.round(min * SCALE);
                int round2 = (int) Math.round(max * SCALE);
                int round3 = (int) Math.round(i * SCALE);
                if ((round & 1) == 1) {
                    round--;
                }
                if ((round2 & 1) == 1) {
                    round2--;
                }
                return new int[]{round, round2, round3};
            }
        } catch (Throwable th) {
        }
        return new int[]{1008, 1792, 320};
    }

    static String start(Context context) {
        synchronized (LOCK) {
            int[] targetSize = targetSize(context);
            int i = targetSize[0];
            boolean z = true;
            int i2 = targetSize[1];
            int i3 = targetSize[2];
            if (alive(context)) {
                if (sp(context).getInt("w", 0) != i || sp(context).getInt("h", 0) != i2 || sp(context).getInt("dpi", 0) != i3) {
                    z = false;
                }
                if (z) {
                    int displayId = displayId(context);
                    if (displayId < 0) {
                        http(context, "POST", "/vscreen/create", null, 20000);
                        displayId = displayId(context);
                    }
                    return "{\"ok\":true,\"running\":true,\"reused\":true,\"displayId\":" + displayId + ",\"port\":" + port(context) + "}";
                }
                stop(context);
            }
            GwLog.i("vscreen start: channel=root:" + Priv.probeRoot()
                    + " adb:" + Priv.adbConnected(context)
                    + " shizuku:" + (Priv.shizukuAlive() && Priv.shizukuGranted()));
            if (!Priv.canSystem(context)) {
                return "{\"ok\":false,\"error\":\"虚拟屏需要特权通道：root、Shizuku（root 模式）或已连上的无线 ADB，任选其一即可\"}";
            }
            try {
                if (!ensureJar(context)) {
                    return "{\"ok\":false,\"error\":\"释放 vscreen.jar 失败\"}";
                }
                int port = port(context);
                sp(context).edit().putInt("w", i).putInt("h", i2).putInt("dpi", i3).commit();
                try {
                    // ★★ 启动命令的四个坑，全在这里（手机端逐条实测出来的，别改回去）：
                    //
                    //  ① 不能出现 pkill -f '...vscreen[.]Main'：
                    //     那条正则虽然给点号加了方括号，但仍会匹配到**执行这条命令行的父 shell**
                    //     （cmdline 里带着未转义的字面量）→ shell 还没跑到 ( ... & ) 就被自己杀了，
                    //     表现为「无日志、无 pid、无进程，只回『服务起不来』」。
                    //     改成按 pidfile 精确 kill：不碰任何正则，绝不误伤自己。
                    //
                    //  ② app_process 必须带上 ART 环境变量：
                    //     Shizuku 的 newProcess 给的 shell 环境几乎是空的（只有 6 个变量），
                    //     缺 BOOTCLASSPATH / DEX2OATBOOTCLASSPATH / ANDROID_ART_ROOT /
                    //     ANDROID_I18N_ROOT / ANDROID_TZDATA_ROOT 这 5 个 → app_process 进不了 ART，
                    //     会 **rc=0 静默退出**（不报错、不写日志）。这 5 个是最小必需集，少一个都 abort。
                    //     从 zygote 的 /proc/<pid>/environ 取；取不到就扫 /proc/[0-9]*/environ 兜底
                    //     （只装 Shizuku、没 root 的用户，自己进程的 environ 里也有这套变量）。
                    //
                    //  ③ 用 nohup 而不是 setsid：Shizuku newProcess 下 setsid 起的后台会被回收。
                    //
                    //  ④ 路径别写重复（曾出现 /system/bin//system/bin/rm），否则 .stop 标记清不掉，
                    //     supervisor 一进来就 break。
                    String artEnv =
                            "unset LD_LIBRARY_PATH; "
                          + "Z=$(pgrep -f '[z]ygote64'|head -1); "
                          + "E=$(xargs -0 -n1 < /proc/$Z/environ 2>/dev/null | grep -E '^(BOOTCLASSPATH|DEX2OATBOOTCLASSPATH|ANDROID_ART_ROOT|ANDROID_I18N_ROOT|ANDROID_TZDATA_ROOT)='); "
                          + "if [ ${#E} -lt 100 ]; then for f in /proc/[0-9]*/environ; do "
                          + "E=$(xargs -0 -n1 < $f 2>/dev/null | grep -E '^(BOOTCLASSPATH|DEX2OATBOOTCLASSPATH|ANDROID_ART_ROOT|ANDROID_I18N_ROOT|ANDROID_TZDATA_ROOT)='); "
                          + "[ ${#E} -gt 100 ] && break; done; fi; "
                          + "[ -z \"$E\" ] || export $E; ";
                    // 引导类在本应用 APK，服务实现仍来自随包 jar。
                    String classPath = shQuote(context.getApplicationInfo().sourceDir + ":" + JAR);
                    String loop = "while :; do "
                          + "/system/bin/app_process -Djava.class.path=" + classPath + " /system/bin --nice-name=wb-vscreen"
                          + " com.ljk.wbmobile.VScreenBootstrap --port " + port
                          + " --pidfile " + PID + " --width " + i + " --height " + i2 + " --dpi " + i3
                          + "; rc=$?; echo wb_vscreen_supervisor_rc=$rc; "
                          + "[ -f " + STOP + " ] && break; [ $rc -eq 0 ] && break; /system/bin/sleep 5; "
                          + "[ -f " + STOP + " ] && break; [ -f " + JAR + " ] || break; done";
                    // 无线 ADB 不提供 stdin。由启动 shell 生成本次凭证，经私有返回流交给 App。
                    // 子进程继承环境变量，命令文本、日志和系统 argv 均不拼入口令。
                    String cmd = "cd /data/local/tmp || exit 1; umask 077; "
                          + "[ -s " + PID + " ] && /system/bin/kill -9 $(cat " + PID + ") 2>/dev/null; "
                          + artEnv
                          + "/system/bin/rm -f " + PID + " " + LOG + " " + STOP + "; "
                          + "WB_VSCREEN_KEY=$(/system/bin/head -c 32 /dev/urandom | /system/bin/base64); "
                          + "[ ${#WB_VSCREEN_KEY} -eq 44 ] || exit 1; export WB_VSCREEN_KEY; "
                          + "echo \"WBKEY=$WB_VSCREEN_KEY\"; "
                          + "(/system/bin/nohup /system/bin/sh -c " + shQuote(loop)
                          + " </dev/null >>" + LOG + " 2>&1 &); "
                          // 在一次性 ADB 会话退出前等到新 PID 和监听成功信号，慢设备最多等 5 秒。
                          + "n=0; while [ $n -lt 20 ]; do [ -s " + PID + " ] && "
                          + "/system/bin/grep -qF 'HTTP listening on 127.0.0.1:" + port + "' " + LOG
                          + " 2>/dev/null && break; /system/bin/sleep 0.25; n=$((n+1)); done";
                    Process launch = Priv.execSystem(context, cmd);
                    if (!Priv.waitFor(launch, 8000L)) {
                        launch.destroy();
                        return "{\"ok\":false,\"error\":\"虚拟屏启动超时\"}";
                    }
                    String key = null;
                    try (InputStream result = launch.getInputStream()) {
                        for (String line : new String(readAll(result), StandardCharsets.UTF_8).split("\\r?\\n")) {
                            if (line.matches("WBKEY=[A-Za-z0-9+/]{43}=")) key = line.substring(6);
                        }
                    }
                    if (key == null) return "{\"ok\":false,\"error\":\"未收到虚拟屏启动凭证\"}";
                    new Secrets(context, "vscreen").save(K_TOKEN, key);
                    for (int i4 = 0; i4 < 24; i4++) {
                        if (alive(context)) {
                            http(context, "POST", "/vscreen/create", null, 20000);
                            return "{\"ok\":true,\"running\":true,\"reused\":false,\"displayId\":" + displayId(context) + ",\"port\":" + port + "}";
                        }
                        try {
                            Thread.sleep(250L);
                        } catch (InterruptedException e) {
                        }
                    }
                    GwLog.i("vscreen readiness timeout");
                    return "{\"ok\":false,\"error\":\"服务起不来\",\"log\":\"" + esc(tail(context)) + "\"}";
                } catch (Throwable th) {
                    return "{\"ok\":false,\"error\":\"启动失败：" + esc(String.valueOf(th)) + "\"}";
                }
            } catch (Throwable th2) {
                return "{\"ok\":false,\"error\":\"释放 vscreen.jar 失败：" + esc(String.valueOf(th2)) + "\"}";
            }
        }
    }

    static String stop(Context context) {
        String str;
        synchronized (LOCK) {
            try {
                http(context, "POST", "/vscreen/kill", null, 2500);
            } catch (Throwable th) {
            }
            try {
                Priv.waitFor(Priv.execSystem(context, ": > /data/local/tmp/wb-vscreen.stop; /system/bin/pkill -f 'com[.]ljk[.]wbmobile[.]vscreen[.]Main' 2>/dev/null; /system/bin/rm -f /data/local/tmp/wb-vscreen.pid"), 4000L);
            } catch (Throwable th2) {
            }
            str = "{\"ok\":true,\"running\":" + alive(context) + "}";
        }
        return str;
    }

    static String status(Context context) {
        boolean alive = alive(context);
        int displayId = alive ? displayId(context) : -1;
        int levelNoProbe = Priv.levelNoProbe(context);
        int[] targetSize = targetSize(context);
        return "{\"ok\":true,\"running\":" + alive + ",\"displayId\":" + displayId + ",\"port\":" + port(context) + ",\"width\":" + sp(context).getInt("w", targetSize[0]) + ",\"height\":" + sp(context).getInt("h", targetSize[1]) + ",\"dpi\":" + sp(context).getInt("dpi", targetSize[2]) + ",\"level\":\"" + esc(Priv.name(levelNoProbe)) + "\",\"priv\":" + Priv.hasPrivileged(context) + ",\"jar\":\"" + JAR + "\"}";
    }

    static byte[] call(Context context, String str, String str2, String[] strArr, int i) {
        return call(context, str, str2, null, strArr, i);
    }

    /**
     * 带 body 的调用。
     *
     * ★ vscreen 服务端**只认 querystring 和 form-urlencoded**，不解析 JSON。
     *   所以 body 传进来的内容一律按 form-urlencoded 发，
     *   Content-Type 也写 form-urlencoded —— 服务端两边都能收。
     */
    static byte[] call(Context context, String str, String str2, byte[] body, String[] strArr, int i) {
        try {
            HttpURLConnection open = open(context, str, str2, i);
            if (open == null) {
                return null;
            }
            if (body != null && body.length > 0) {
                open.setDoOutput(true);
                open.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8");
                OutputStream outputStream = open.getOutputStream();
                outputStream.write(body);
                outputStream.flush();
                outputStream.close();
            }
            InputStream errorStream = open.getResponseCode() >= 400 ? open.getErrorStream() : open.getInputStream();
            if (strArr != null && strArr.length > 0) {
                strArr[0] = open.getContentType();
            }
            return errorStream == null ? new byte[0] : readAll(errorStream);
        } catch (Throwable th) {
            return null;
        }
    }

    private static String http(Context context, String str, String str2, String str3, int i) {
        try {
            HttpURLConnection open = open(context, str, str2, i);
            if (open == null) {
                return null;
            }
            if (str3 != null) {
                open.setDoOutput(true);
                OutputStream outputStream = open.getOutputStream();
                outputStream.write(str3.getBytes("UTF-8"));
                outputStream.close();
            }
            InputStream errorStream = open.getResponseCode() >= 400 ? open.getErrorStream() : open.getInputStream();
            return errorStream == null ? "" : new String(readAll(errorStream), "UTF-8");
        } catch (Throwable th) {
            return null;
        }
    }

    private static HttpURLConnection open(Context context, String str, String str2, int i) throws Exception {
        HttpURLConnection httpURLConnection = (HttpURLConnection) new URL("http://127.0.0.1:" + port(context) + str2)
                .openConnection(java.net.Proxy.NO_PROXY);
        httpURLConnection.setInstanceFollowRedirects(false);
        httpURLConnection.setRequestMethod(str);
        httpURLConnection.setConnectTimeout(Math.min(3000, i));
        httpURLConnection.setReadTimeout(i);
        String key = token(context);
        if (key.isEmpty()) return null;
        httpURLConnection.setRequestProperty("x-wb-token", key);
        return httpURLConnection;
    }

    private static boolean ensureJar(Context context) throws Exception {
        byte[] jar;
        try (InputStream in = context.getAssets().open(ASSET)) { jar = readAll(in); }
        if (verifiedJar(context, jar)) return true;
        if (Priv.level(context) == Priv.ADB) {
            pushJarByBase64(context, jar);
        } else {
            Process install = Priv.execSystem(context, "umask 077; /system/bin/rm -f " + JAR
                    + " && cat > " + JAR + " && /system/bin/chmod 444 " + JAR);
            try (OutputStream out = install.getOutputStream()) { out.write(jar); }
            if (!Priv.waitFor(install, 20000L)) return false;
        }
        return verifiedJar(context, jar);
    }

    private static boolean verifiedJar(Context context, byte[] jar) throws Exception {
        // 旧版只比较文件大小且文件可写。校验只读权限和摘要，旧 ROM 缺 sha256sum 时逐字节核对。
        Process verify = Priv.execSystem(context, "[ ! -L " + JAR + " ] && [ -f " + JAR + " ]"
                + " && [ \"$(/system/bin/stat -c %s " + JAR + ")\" = " + jar.length + " ]"
                + " && ( [ \"$(/system/bin/stat -c %a " + JAR + ")\" = 444 ] || /system/bin/chmod 444 " + JAR + " )"
                + " && if [ -x /system/bin/sha256sum ]; then /system/bin/sha256sum " + JAR
                + "; else echo WB64; /system/bin/base64 " + JAR + "; fi");
        String output;
        try (InputStream in = verify.getInputStream()) {
            output = new String(readAll(in), StandardCharsets.UTF_8).trim();
        }
        if (!Priv.waitFor(verify, 4000L) || verify.exitValue() != 0) return false;
        if (output.startsWith("WB64")) {
            return java.util.Arrays.equals(jar, android.util.Base64.decode(output.substring(4), android.util.Base64.DEFAULT));
        }
        StringBuilder expected = new StringBuilder();
        for (byte value : java.security.MessageDigest.getInstance("SHA-256").digest(jar)) {
            expected.append(Character.forDigit((value & 255) >>> 4, 16))
                    .append(Character.forDigit(value & 15, 16));
        }
        return output.startsWith(expected + " ");
    }

    /** 无线 ADB 通道：数据只能走命令行参数，base64 分段追加后解码 */
    private static void pushJarByBase64(Context context, byte[] jar) throws Exception {
        String b64 = android.util.Base64.encodeToString(jar, android.util.Base64.NO_WRAP);
        String tmp = "/data/local/tmp/wb-vscreen-" + java.util.UUID.randomUUID() + ".b64";
        int step = 4096;
        for (int i = 0; i < b64.length(); i += step) {
            String chunk = b64.substring(i, Math.min(b64.length(), i + step));
            String op = i == 0 ? ">" : ">>";
            Priv.waitFor(Priv.execSystem(context, "umask 077; printf '%s' '" + chunk + "' " + op + " " + tmp), 8000L);
        }
        Priv.waitFor(Priv.execSystem(context, "/system/bin/rm -f " + JAR + " && /system/bin/base64 -d " + tmp + " > " + JAR + " ; /system/bin/rm -f " + tmp + " ; /system/bin/chmod 444 " + JAR), 15000L);
    }

    private static String tail(Context context) {
        try {
            Process execPriv = Priv.execSystem(context, "/system/bin/tail -n 6 /data/local/tmp/wb-vscreen.log 2>/dev/null");
            String trim = new String(readAll(execPriv.getInputStream()), "UTF-8").trim();
            Priv.waitFor(execPriv, 4000L);
            return trim.replace("\n", " | ");
        } catch (Throwable th) {
            return "";
        }
    }

    static byte[] readAll(InputStream inputStream) throws Exception {
        ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
        byte[] bArr = new byte[8192];
        while (true) {
            int read = inputStream.read(bArr);
            if (read > 0) {
                byteArrayOutputStream.write(bArr, 0, read);
            } else {
                return byteArrayOutputStream.toByteArray();
            }
        }
    }

    static String esc(String str) {
        return LocalServer.esc(str);
    }

    private static String shQuote(String str) {
        return "'" + str.replace("'", "'\\''") + "'";
    }
}
