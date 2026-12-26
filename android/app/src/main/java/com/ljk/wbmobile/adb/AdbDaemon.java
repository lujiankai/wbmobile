package com.ljk.wbmobile.adb;

import com.ljk.wbmobile.GwLog;
import com.ljk.wbmobile.Priv;
import com.ljk.wbmobile.PromptManager;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.nio.charset.StandardCharsets;

/* loaded from: classes.dex */
public final class AdbDaemon {
    /**
     * ★ 无线调试的配对/连接端口**只监听设备自己的 WLAN 地址，不监听 127.0.0.1**。
     *   原来写死 127.0.0.1，配对时必然
     *   "ConnectException: failed to connect to /127.0.0.1 (port xxxx) ECONNREFUSED"。
     *   现在改成：优先用 mDNS 发现到的服务地址，其次用本机 WLAN IP。
     */
    private String hostFor(boolean pairing) {
        String h = pairing ? this.discovery.pairingHost() : this.discovery.connectHost();
        if (h != null && !h.isEmpty()) return h;
        String ip = localIpv4();
        return ip.isEmpty() ? "127.0.0.1" : ip;
    }

    /** 取本机第一个非回环 IPv4 地址（一般是 WLAN IP） */
    private static String localIpv4() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()
                            && !a.isLinkLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable th) {
        }
        return "";
    }
    private static final String K_LAST_CONNECT_PORT = "last_connect_port";
    private static final String SP = "adb";
    private static AdbDaemon instance;
    private final Context app;
    private volatile AdbClient client;
    private final AdbDiscovery discovery;
    private volatile String state = "未配对";
    private volatile String lastError = "";
    private volatile int uid = -1;
    /**
     * ★ 这里必须给字面量初值。
     *   原先写的是 `= sp().getInt(...)`：字段初始化器在构造函数体之前执行，
     *   那时 this.app 还是 null，sp() 直接抛
     *   "Attempt to invoke ... Context.getSharedPreferences(...) on a null object reference"，
     *   而 AdbDaemon 是单例 —— 构造一次失败，之后每次 get() 都重建失败，
     *   于是整个无线调试（状态/发现/配对/连接）全部 500，等于功能不存在。
     */
    private volatile int lastConnectPort = 0;
    private volatile long lastAliveAt = 0;
    private volatile boolean lastAliveOk = false;

    private AdbDaemon(Context context) {
        this.app = context.getApplicationContext();
        // app 就绪之后再读偏好，顺序不能反
        this.lastConnectPort = sp().getInt(K_LAST_CONNECT_PORT, 0);
        this.discovery = new AdbDiscovery(this.app);
        startAutoDiscover();
    }

    public static synchronized AdbDaemon get(Context context) {
        AdbDaemon adbDaemon;
        synchronized (AdbDaemon.class) {
            if (instance == null) {
                if (context == null) {
                    throw new IllegalArgumentException("AdbDaemon.get 需要 Context");
                }
                instance = new AdbDaemon(context);
            }
            adbDaemon = instance;
        }
        return adbDaemon;
    }

    private SharedPreferences sp() {
        return this.app.getSharedPreferences(SP, 0);
    }

    private AdbKey key() throws Exception {
        return AdbKey.loadOrCreate(new File(this.app.getFilesDir(), SP));
    }

    public String statusJson() {
        int pairingPort = this.discovery.pairingPort();
        int connectPort = this.discovery.connectPort();
        boolean z = this.client != null && this.client.isConnected();
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"ok\":true").append(",\"state\":\"").append(jesc(this.state)).append('\"').append(",\"connected\":").append(z).append(",\"discovering\":").append(this.discovery.isRunning()).append(",\"pairingPort\":").append(pairingPort).append(",\"connectPort\":").append(connectPort).append(",\"lastConnectPort\":").append(this.lastConnectPort).append(",\"uid\":").append(this.uid).append(",\"channel\":\"ADB 无线调试（uid 2000 shell）\"").append(",\"error\":\"").append(jesc(this.lastError)).append('\"').append(",\"discoveryError\":\"").append(jesc(this.discovery.lastError())).append('\"').append('}');
        return sb.toString();
    }

    /**
     * 开始 mDNS 发现，并等一会儿让结果落地。
     *
     * 以前这里 start 完立刻返回 status —— 那时回调还没来，端口永远是 0，
     * 用户点「重新发现」看到的是"什么都没发生"，自然会认为功能坏了。
     */
    /** 当前发现的配对端口（0 = 还没发现）。通知栏输入配对时要用它。 */
    public int pairingPort() {
        try {
            return this.discovery.pairingPort();
        } catch (Throwable th) {
            return 0;
        }
    }

    public synchronized String discover(long waitMs) {
        // ★ 发现是"持续"的：NsdManager 一直挂着，服务一广播就会回调。
        //   所以已经有端口时不要去 stop/start 打断它 —— 打断会把刚拿到的端口也作废。
        //   只有"在跑但一个端口都没有"（比如配对弹窗当时没开）才强制重来一轮，
        //   否则用户点多少次"重新发现"都是空转。
        boolean havePort = this.discovery.pairingPort() > 0 || this.discovery.connectPort() > 0;
        if (!havePort) {
            this.discovery.stop();
            try {
                Thread.sleep(180); // 让 stop 的 Runnable 先跑完
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        this.discovery.start();
        // 等发现真正跑起来（start 是 post 到主线程的，这里立刻判断会误判）
        long spin = System.currentTimeMillis() + 600;
        while (!this.discovery.isRunning() && System.currentTimeMillis() < spin) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        long deadline = System.currentTimeMillis() + Math.max(0, Math.min(waitMs, 8000));
        while (System.currentTimeMillis() < deadline) {
            if (this.discovery.pairingPort() > 0 && this.discovery.connectPort() > 0) {
                break;
            }
            if (!this.discovery.isRunning() && this.discovery.lastError().length() > 0) {
                break; // 系统不支持发现，别在这儿干等
            }
            try {
                Thread.sleep(120);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return statusJson();
    }

    public synchronized String discover() {
        return discover(3000);
    }

    /**
     * 后台自动发现。
     *
     * 无线调试的端口每次开关都会变，靠用户手点"重新发现"永远慢一拍，
     * 所以这里常驻一个守护线程轮询：面板打开后端口会自动跟上，
     * 系统那边开着配对弹窗的话，配对端口也会自己冒出来。
     */
    private void startAutoDiscover() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(3000);
                    // 只保证发现常驻，不去 stop 也不占主锁：
                    // 端口由 NsdManager 的持续回调更新，这里断掉反而会把端口作废。
                    if (!this.discovery.isRunning()) {
                        this.discovery.start();
                    }
                    // ★ 掉线自动重连。
                    //   App 进程被杀再拉起（很常见：用户划掉重开、系统回收）后，
                    //   client 会是 null，但密钥和端口都持久化了 —— 不重连就等于
                    //   白配对：面板显示「应用自身」，实际也用不上 shell 特权。
                    //   这里拿记忆中的端口试一次；端口变了就等下一轮发现再试。
                    tryAutoReconnect();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Throwable th) {
                    // 单轮失败不致命，下一轮继续
                }
            }
        }, "wb-adb-auto-discover");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 掉线后自动重连一次。
     *
     * <p>只在「曾经连成功过」时才尝试（lastConnectPort > 0），不主动去连没配对过的设备。
     * 连接失败不刷错误提示 —— 端口本来就每次开关都会变，静默重试即可，
     * 真连不上时用户从面板上手动「仅连接」会看到明确原因。
     */
    private void tryAutoReconnect() {
        if (isConnected()) return;
        if (this.lastConnectPort <= 0) return;
        // 正在连接/配对中就别掺和
        if ("配对中".equals(this.state) || "已连接".equals(this.state)) return;
        int port = this.discovery.connectPort() > 0 ? this.discovery.connectPort() : this.lastConnectPort;
        if (port <= 0) return;
        try {
            if (this.client != null) {
                this.client.close();
                this.client = null;
            }
            AdbClient c = new AdbClient(hostFor(false), port, key());
            c.connect();
            this.client = c;
            this.lastConnectPort = port;
            this.state = "已连接";
            this.uid = probeUid();
            this.lastAliveAt = System.currentTimeMillis();
            this.lastAliveOk = true;
            Priv.reset();
            try { PromptManager.refreshAsync(app); } catch (Throwable ignored) {}
            GwLog.i("adb auto-reconnected on port " + port + " uid=" + this.uid);
        } catch (Throwable th) {
            // 连不上很正常（端口变了 / 设备关了无线调试），下一轮继续
            this.client = null;
            this.uid = -1;
        }
    }

    public synchronized String pair(String str, int i, int i2) {
        this.lastError = "";
        if (str == null || !str.matches("\\d{6}")) {
            return fail("配对码必须是 6 位数字");
        }
        if (i <= 0) {
            i = this.discovery.pairingPort();
        }
        if (i <= 0) {
            return fail("还没发现配对端口：请确认开发者选项里「无线调试 → 使用配对码配对设备」的弹窗开着，或手动填配对端口");
        }
        this.state = "配对中";
        try {
            if (!new PairingClient(hostFor(true), i, str, key()).pair()) {
                return fail("配对失败（SPAKE2 交换没成功），检查配对码和端口");
            }
            this.state = "已配对";
            // ★ 配对成功后必须重新发现一次连接端口：
            //   无线调试的端口每次开关都会变，配对前看到的那个大概率已经失效，
            //   拿着旧端口去连必然是 TLS 被拒或超时，用户会以为"配对成功了却连不上"。
            discover(2500);
            int fresh = this.discovery.connectPort();
            String r = connect(fresh > 0 ? fresh : i2);
            if (r != null && r.contains("\"ok\":false") && this.discovery.connectPort() <= 0) {
                return fail("已配对成功，但没拿到连接端口：到「无线调试」主页面看「IP 地址和端口」，把端口填进上面的连接端口再点「仅连接」");
            }
            return r;
        } catch (Throwable th) {
            return fail("配对异常：" + th.getClass().getSimpleName() + ": " + th.getMessage());
        }
    }

    public synchronized String connect(int i) {
        if (i <= 0) {
            i = this.discovery.connectPort() > 0 ? this.discovery.connectPort() : this.lastConnectPort;
        }
        if (i <= 0) {
            return fail("还没有连接端口：无线调试主页面上有「IP 地址和端口」，或点「自动发现」");
        }
        try {
            if (this.client != null) {
                this.client.close();
            }
            AdbClient adbClient = new AdbClient(hostFor(false), i, key());
            adbClient.connect();
            this.client = adbClient;
            this.lastConnectPort = i;
            sp().edit().putInt(K_LAST_CONNECT_PORT, i).commit();
            this.state = "已连接";
            this.uid = probeUid();
            this.lastAliveAt = System.currentTimeMillis();
            this.lastAliveOk = true;
            // ★ 连上后必须让特权探测重新算一次。
            //   Priv.level() 的结果是缓存的（cachedLevel），不重置的话
            //   面板会一直显示连之前的「应用自身」，主人明明拿到了
            //   shell 特权却看着像没有。
            Priv.reset();
            return statusJson();
        } catch (Throwable th) {
            if (this.client != null) {
                this.client.close();
                this.client = null;
            }
            this.uid = -1;
            String raw = th.getClass().getSimpleName() + ": " + th.getMessage();
            String low = raw.toLowerCase();
            // 把 TLS 那串 OpenSSL 报错翻译成一句人话：绝大多数情况就是"还没配对"
            if (low.contains("certificate_unknown") || low.contains("certificate") || low.contains("ssl")) {
                return fail("连接被拒：设备的 TLS 证书不认这把密钥 —— 也就是还没配对（或配对时用的不是现在这把）。"
                        + "去开发者选项点「使用配对码配对设备」，把 6 位码填进来，点「配对并连接」。", "未配对");
            }
            if (low.contains("timeout") || low.contains("timed out")) {
                return fail("连接超时：无线调试的端口每次开关都会变，点「重新发现」拿新端口再连。", "未连接");
            }
            return fail("连接失败：" + raw);
        }
    }

    public synchronized String stop() {
        if (this.client != null) {
            this.client.close();
            this.client = null;
        }
        this.discovery.stop();
        this.uid = -1;
        this.state = "未连接";
        this.lastError = "";
        this.lastAliveOk = false;
        this.lastAliveAt = 0;
        // 断开后同样要重算特权 —— 不然面板还显示着「无线ADB（shell）」，
        // 实际已经用不了了。
        Priv.reset();
        return statusJson();
    }

    public String shell(String str) {
        if (str == null || str.trim().isEmpty()) {
            return "{\"ok\":false,\"error\":\"命令为空\"}";
        }
        Result execRaw = execRaw(str);
        return "{\"ok\":true,\"output\":\"" + jesc(new String(execRaw.output, StandardCharsets.UTF_8)) + "\",\"code\":" + execRaw.code + "}";
    }

    /**
     * 真实连接判定：除了缓存标记，还要周期性发短命令探测；
     * 断网 / 关闭无线调试 / 对端断开时及时把连接清掉并通知特权缓存刷新，
     * 避免面板和系统提示词继续显示已经失效的「无线ADB（shell）」。
     */
    public boolean isConnected() {
        AdbClient c = this.client;
        if (c == null) return false;
        long now = System.currentTimeMillis();
        if (lastAliveOk && now - lastAliveAt < 1500 && c.isConnected()) return true;
        boolean ok = c.probe(1200);
        lastAliveAt = now;
        lastAliveOk = ok;
        if (!ok) {
            if (this.client == c) {
                try { c.close(); } catch (Throwable ignored) {}
                this.client = null;
                this.uid = -1;
                this.lastError = "";
                if (!"配对中".equals(this.state)) this.state = "未连接";
                Priv.reset();
                try { PromptManager.refreshAsync(app); } catch (Throwable ignored) {}
            }
        }
        return ok;
    }

    /** 给 /_env 用的简短状态：未配对 / 已配对 / 已连接 … */
    public String stateName() {
        String str = this.state;
        if (isConnected()) {
            return "已连接";
        }
        return str == null ? "" : str;
    }

    public Process exec(String str) {
        Result execRaw = execRaw(str);
        return new AdbShellProcess(execRaw.output, execRaw.code);
    }

    private Result execRaw(String str) {
        if (!isConnected()) {
            return new Result("wb: 无线 ADB 未连接".getBytes(StandardCharsets.UTF_8), 126);
        }
        AdbClient adbClient = this.client;
        if (adbClient == null) {
            return new Result("wb: 无线 ADB 未连接".getBytes(StandardCharsets.UTF_8), 126);
        }
        int i = 126;
        String str2 = "__WBEXIT_" + System.nanoTime() + "_END";
        try {
            String shell = adbClient.shell("sh -c " + shellQuote(str + "\n__wb_rc=$?\necho \"" + str2 + "$__wb_rc\"\n"));
            int lastIndexOf = shell.lastIndexOf(str2);
            if (lastIndexOf < 0) {
                return new Result(shell.getBytes(StandardCharsets.UTF_8), 126);
            }
            int length = str2.length() + lastIndexOf;
            int i2 = length;
            while (i2 < shell.length() && (Character.isDigit(shell.charAt(i2)) || shell.charAt(i2) == '-')) {
                i2++;
            }
            try {
                i = Integer.parseInt(shell.substring(length, i2).trim());
            } catch (NumberFormatException e) {
            }
            String substring = shell.substring(0, lastIndexOf);
            if (substring.endsWith("\r")) {
                substring = substring.substring(0, substring.length() - 1);
            }
            if (substring.endsWith("\n")) {
                substring = substring.substring(0, substring.length() - 1);
            }
            return new Result(substring.getBytes(StandardCharsets.UTF_8), i);
        } catch (Exception e2) {
            // 执行中出错通常就是断连：立即收尾并通知提示词/面板刷新
            try { adbClient.close(); } catch (Throwable ignored) {}
            if (this.client == adbClient) {
                this.client = null;
                this.uid = -1;
                this.state = "未连接";
                this.lastAliveOk = false;
                this.lastAliveAt = System.currentTimeMillis();
                Priv.reset();
                try { PromptManager.refreshAsync(app); } catch (Throwable ignored) {}
            }
            return new Result(("wb: adb shell 失败：" + e2).getBytes(StandardCharsets.UTF_8), 126);
        }
    }

    private int probeUid() {
        try {
            return Integer.parseInt(this.client.shell("id -u").trim().replaceAll("[^0-9-].*", ""));
        } catch (Throwable th) {
            return -1;
        }
    }

    private String fail(String str) {
        return fail(str, "错误");
    }

    /** 失败但不该显示成"错误"时用这个：比如没配对，状态仍应是「未配对」 */
    private String fail(String str, String state) {
        this.lastError = str;
        this.state = state;
        return "{\"ok\":false,\"error\":\"" + jesc(str) + "\"}";
    }

    private static String shellQuote(String str) {
        return "'" + str.replace("'", "'\\''") + "'";
    }

    private static String jesc(String str) {
        if (str == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(str.length() + 8);
        for (int i = 0; i < str.length(); i++) {
            char charAt = str.charAt(i);
            switch (charAt) {
                case '\t':
                    sb.append("\\t");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                default:
                    if (charAt < ' ') {
                        sb.append(String.format("\\u%04x", Integer.valueOf(charAt)));
                        break;
                    } else {
                        sb.append(charAt);
                        break;
                    }
            }
        }
        return sb.toString();
    }

    private static final class Result {
        final int code;
        final byte[] output;

        Result(byte[] bArr, int i) {
            this.output = bArr;
            this.code = i;
        }
    }
}
