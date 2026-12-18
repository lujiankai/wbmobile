package com.ljk.wbmobile.adb;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;

/* loaded from: classes.dex */
final class AdbDiscovery {
    static final String CONNECT_SERVICE = "_adb-tls-connect._tcp";
    static final String PAIRING_SERVICE = "_adb-tls-pairing._tcp";
    private final Context app;
    private Listener connectListener;
    private volatile int connectPort;
    private final Handler main = new Handler(Looper.getMainLooper());
    private NsdManager nsd;
    private Listener pairingListener;
    private volatile int pairingPort;
    private volatile boolean running;
    /** mDNS 起不来的原因（有些 ROM 直接禁掉服务发现，什么都不报，只能自己记） */
    private volatile String lastError = "";
    /**
     * 发现到的服务地址（设备的 WLAN IP）。
     *
     * ★ 无线调试的配对/连接端口只监听设备自己的 WLAN 地址，**不监听 127.0.0.1**，
     *   所以连接时必须用这个地址，否则一定 ECONNREFUSED。
     */
    private volatile String pairingHost = "";
    private volatile String connectHost = "";

    AdbDiscovery(Context context) {
        this.app = context.getApplicationContext();
    }

    int pairingPort() {
        return this.pairingPort;
    }

    int connectPort() {
        return this.connectPort;
    }

    boolean isRunning() {
        return this.running;
    }

    String lastError() {
        return this.lastError;
    }

    /** 配对服务的地址（设备 WLAN IP） */
    String pairingHost() {
        return this.pairingHost;
    }

    /** 连接服务的地址（设备 WLAN IP） */
    String connectHost() {
        return this.connectHost;
    }

    /** 重置两个端口，准备新一轮发现（换弹窗后端口会变，旧值必须丢掉） */
    void resetPorts() {
        this.pairingPort = 0;
        this.connectPort = 0;
    }

    void start() {
        this.main.post(new Runnable() { // from class: com.ljk.wbmobile.adb.AdbDiscovery.1
            @Override // java.lang.Runnable
            public final void run() {
                AdbDiscovery.this.m7lambda$start$0$comljkwbmobileadbAdbDiscovery();
            }
        });
    }

    /* renamed from: lambda$start$0$com-ljk-wbmobile-adb-AdbDiscovery, reason: not valid java name */
    /* synthetic */ void m7lambda$start$0$comljkwbmobileadbAdbDiscovery() {
        if (this.running) {
            return;
        }
        try {
            this.lastError = "";
            this.nsd = (NsdManager) this.app.getSystemService("servicediscovery");
            if (this.nsd == null) {
                this.lastError = "系统没有服务发现能力（NsdManager 为空）";
                return;
            }
            this.running = true;
            this.pairingListener = new Listener(PAIRING_SERVICE, true);
            this.connectListener = new Listener(CONNECT_SERVICE, false);
            this.nsd.discoverServices(PAIRING_SERVICE, 1, this.pairingListener);
            this.nsd.discoverServices(CONNECT_SERVICE, 1, this.connectListener);
        } catch (Throwable th) {
            this.running = false;
            this.lastError = "服务发现启动失败：" + th.getClass().getSimpleName();
        }
    }

    void stop() {
        this.main.post(new Runnable() { // from class: com.ljk.wbmobile.adb.AdbDiscovery.0
            @Override // java.lang.Runnable
            public final void run() {
                AdbDiscovery.this.m8lambda$stop$1$comljkwbmobileadbAdbDiscovery();
            }
        });
    }

    /* renamed from: lambda$stop$1$com-ljk-wbmobile-adb-AdbDiscovery, reason: not valid java name */
    /* synthetic */ void m8lambda$stop$1$comljkwbmobileadbAdbDiscovery() {
        this.running = false;
        if (this.nsd == null) {
            return;
        }
        stopQuietly(this.pairingListener);
        stopQuietly(this.connectListener);
    }

    private void stopQuietly(Listener listener) {
        if (listener != null) {
            try {
                this.nsd.stopServiceDiscovery(listener);
            } catch (Throwable th) {
            }
        }
    }

    private final class Listener implements NsdManager.DiscoveryListener {
        /**
         * ★ 不要用 done 锁死。
         *   无线调试的配对/连接端口每次开关都变，
         *   锁死之后第二次配对永远拿到上一次的旧端口，表现就是"配对码对但一直失败"。
         */
        private volatile String lastHost;
        private final boolean isPairing;

        Listener(String str, boolean z) {
            this.isPairing = z;
        }

        @Override // android.net.nsd.NsdManager.DiscoveryListener
        public void onDiscoveryStarted(String str) {
        }

        @Override // android.net.nsd.NsdManager.DiscoveryListener
        public void onServiceFound(NsdServiceInfo nsdServiceInfo) {
            if (AdbDiscovery.this.running && AdbDiscovery.this.nsd != null) {
                try {
                    AdbDiscovery.this.nsd.resolveService(nsdServiceInfo, new NsdManager.ResolveListener() { // from class: com.ljk.wbmobile.adb.AdbDiscovery.Listener.1
                        @Override // android.net.nsd.NsdManager.ResolveListener
                        public void onResolveFailed(NsdServiceInfo nsdServiceInfo2, int i) {
                        }

                        @Override // android.net.nsd.NsdManager.ResolveListener
                        public void onServiceResolved(NsdServiceInfo nsdServiceInfo2) {
                            int port = nsdServiceInfo2.getPort();
                            if (port <= 0) return;
                            // 同一服务反复回调时不重复赋值，避免端口抖动
                            String addr = nsdServiceInfo2.getHost() == null
                                    ? "" : nsdServiceInfo2.getHost().getHostAddress();
                            String sig = addr + ":" + port;
                            if (sig.equals(Listener.this.lastHost)) return;
                            Listener.this.lastHost = sig;
                            if (Listener.this.isPairing) {
                                AdbDiscovery.this.pairingPort = port;
                                AdbDiscovery.this.pairingHost = addr;
                            } else {
                                AdbDiscovery.this.connectPort = port;
                                AdbDiscovery.this.connectHost = addr;
                            }
                        }
                    });
                } catch (Throwable th) {
                }
            }
        }

        @Override // android.net.nsd.NsdManager.DiscoveryListener
        public void onServiceLost(NsdServiceInfo nsdServiceInfo) {
        }

        @Override // android.net.nsd.NsdManager.DiscoveryListener
        public void onDiscoveryStopped(String str) {
            // 系统可能在无线调试开关、Wi-Fi 变化时把发现停掉。
            // 这里必须把 running 置否，AdbDaemon 的后台保活线程才会重新发起一轮，
            // 否则 running 一直是 true、实际早就不回调了 —— 表现就是"再也发现不到"。
            if (PAIRING_SERVICE.equals(str) || CONNECT_SERVICE.equals(str)) {
                AdbDiscovery.this.running = false;
            }
        }

        @Override // android.net.nsd.NsdManager.DiscoveryListener
        public void onStartDiscoveryFailed(String str, int i) {
            AdbDiscovery.this.lastError = "发现 " + str + " 失败（错误码 " + i + "）";
        }

        @Override // android.net.nsd.NsdManager.DiscoveryListener
        public void onStopDiscoveryFailed(String str, int i) {
        }
    }
}
