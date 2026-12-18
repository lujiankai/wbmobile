package com.ljk.wbmobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;

import com.ljk.wbmobile.adb.AdbDaemon;

/**
 * 在通知栏输入无线调试配对码。
 *
 * <h3>实现方式是照抄 Shizuku（moe.shizuku.manager.adb.AdbPairingService）</h3>
 * 反编译 Shizuku 后对照出来的几个关键点，全是踩坑才有的结论，别改：
 *
 * <ol>
 *   <li><b>必须是前台服务（startForeground），不能用普通 notify()</b>：
 *       普通通知在 ColorOS 上会被"折叠成一行"，action 按钮整条不渲染
 *       （dumpsys 里 actions=1 却点不到）。前台服务通知才完整展示。</li>
 *   <li><b>RemoteInput 承载的 PendingIntent 要用 getForegroundService</b>，
 *       不是 getBroadcast —— 用 broadcast 提交后收不到输入内容。</li>
 *   <li><b>FLAG_MUTABLE</b>（SDK≥31 必须有），否则 RemoteInput 拿不到文本。</li>
 *   <li>RemoteInput 的 key 用 {@code "paring_code"}，和 Shizuku 保持一致
 *       （它原版就是这个拼写，少一个 i；这里不纠正，避免对不上）。</li>
 *   <li>配对连的是 <b>127.0.0.1</b>，不是局域网 IP —— 本机配对服务就在本机。</li>
 * </ol>
 *
 * 流程：App 触发 start → mDNS 发现配对端口 → 挂出带输入框的前台通知
 * → 用户下拉输入 6 位码 → action=reply 回到本服务 → 配对 → 更新通知。
 */
public class PairInputService extends Service {

    static final String CH = "pair_input";
    static final int NID = 4201;

    /** RemoteInput 的 key，同时也是 Intent 里端口的 extra key（照 Shizuku） */
    static final String KEY_CODE = "paring_code";

    static final String ACTION_START = "start";
    static final String ACTION_REPLY = "reply";
    static final String ACTION_STOP = "stop";

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
                NotificationChannel ch = new NotificationChannel(CH, "无线调试配对", 4);
                ch.setDescription("在通知栏直接输入无线调试的 6 位配对码");
                ch.setSound(null, null);
                ch.setShowBadge(false);
                ch.setAllowBubbles(false);
                nm.createNotificationChannel(ch);
            }
        } catch (Throwable th) {
            GwLog.i("pair svc onCreate: " + th);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) return START_NOT_STICKY;
        GwLog.i("pair svc action=" + action);

        if (ACTION_START.equals(action)) {
            // 先挂一个"正在发现端口"的前台通知占位（不占位就不能后台活着）
            try {
                startForeground(NID, waitingNotification());
            } catch (Throwable th) {
                GwLog.i("pair svc startForeground failed: " + th);
            }
            new Thread(() -> {
                int port = 0;
                String err = "";
                try {
                    AdbDaemon d = AdbDaemon.get(getApplicationContext());
                    d.discover(5000L);
                    port = d.pairingPort();
                    if (port <= 0) err = "没发现配对端口：先把系统那个「使用配对码配对设备」弹窗打开，再点一次按钮";
                } catch (Throwable th) {
                    err = String.valueOf(th);
                }
                GwLog.i("pair svc discovered port=" + port + " err=" + err);
                try {
                    startForeground(NID, inputNotification(port, err));
                } catch (Throwable th) {
                    GwLog.i("pair svc show input failed: " + th);
                }
            }, "wb-pair-discover").start();
            return START_NOT_STICKY;
        }

        if (ACTION_REPLY.equals(action)) {
            Bundle res = RemoteInput.getResultsFromIntent(intent);
            CharSequence cs = res == null ? null : res.getCharSequence(KEY_CODE);
            final String code = cs == null ? "" : cs.toString().replaceAll("\\s+", "").trim();
            final int port = intent.getIntExtra(KEY_CODE, 0);

            if (!code.matches("\\d{6}")) {
                try {
                    startForeground(NID, inputNotification(port,
                            "要 6 位数字，刚才收到的是「" + (code.isEmpty() ? "空" : code) + "」，再输一次"));
                } catch (Throwable ignored) {
                }
                return START_NOT_STICKY;
            }

            try {
                startForeground(NID, busyNotification(code));
            } catch (Throwable ignored) {
            }

            new Thread(() -> {
                String r = null;
                try {
                    r = AdbDaemon.get(getApplicationContext()).pair(code, port, 0);
                } catch (Throwable th) {
                    r = "{\"ok\":false,\"error\":\"" + th + "\"}";
                }
                boolean ok = r != null && r.contains("\"ok\":true");
                GwLog.i("pair svc pair result ok=" + ok);
                resultNotification(ok, ok ? "无线调试已就绪，可以回 App 用命令通道了" : extractError(r));
                // 通知留在栏里给用户看结果，服务自己退
                stopForeground(false);
                stopSelf();
            }, "wb-pair-do").start();
            return START_NOT_STICKY;
        }

        if (ACTION_STOP.equals(action)) {
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_NOT_STICKY;
    }

    // ------------------------------------------------------------ 通知

    private Notification.Builder base() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH)
                : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setColor(0xff1a73e8)
                .setPriority(Notification.PRIORITY_HIGH)
                .setCategory(Notification.CATEGORY_STATUS)
                .setOngoing(true);
        // ★ 这里**故意不设 group**，两个都试过，结论是：
        //   · 不设 group + 同 App 还有别的通知 → ColorOS 自动聚合成 GROUP_SUMMARY，
        //     flags 里出现 AUTOGROUP_SUMMARY，action 被折叠（输入框消失）；
        //   · 设 group + setGroupSummary(true) → summary 是"分组标题"，
        //     系统 UI 本来就不给它渲染 action，同样没有输入框。
        //   所以正确做法是：让 KeepAlive 那条自己成组（它已设 wb_keepalive），
        //   本通知保持"无 group"，系统的自动聚合条件（App 的通知全部无 group）就不成立。
    }

    private Notification waitingNotification() {
        return base()
                .setContentTitle("无线调试 · 正在发现配对端口")
                .setContentText("约 5 秒，请保持「使用配对码配对设备」弹窗开着")
                .build();
    }

    /** 带输入框的通知 —— 核心就是这个 action */
    private Notification inputNotification(int port, String err) {
        Intent reply = new Intent(this, PairInputService.class)
                .setAction(ACTION_REPLY)
                .putExtra(KEY_CODE, port == 0 ? -1 : port);
        // ★ 必须 getForegroundService + FLAG_MUTABLE，否则 RemoteInput 收不到输入
        int piFlags = Build.VERSION.SDK_INT >= 31
                ? (PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE)
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getForegroundService(this, 1, reply, piFlags);

        RemoteInput ri = new RemoteInput.Builder(KEY_CODE)
                .setLabel("6 位配对码")
                .setAllowFreeFormInput(true)
                .build();

        Icon ic = Icon.createWithResource(this, getApplicationInfo().icon);
        Notification.Action act = new Notification.Action.Builder(ic, "配对", pi)
                .addRemoteInput(ri)
                .build();

        // 兜底：万一 ROM 还是不给输入框，点通知能回 App
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent piOpen = PendingIntent.getActivity(this, 2, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String tip = err == null || err.isEmpty()
                ? (port > 0
                    ? "端口 " + port + " 已发现 · 在下面的输入框敲 6 位码，发送后自动配对并连接"
                    : "在下面的输入框敲 6 位配对码")
                : err;

        return base()
                .setContentTitle("无线调试 · 输入配对码")
                .setContentText(tip)
                .setStyle(new Notification.BigTextStyle().bigText(tip
                        + "\n\n配对、发现、连接全自动，不用切回 App。"))
                .setContentIntent(piOpen)
                .addAction(act)
                .build();
    }

    private Notification busyNotification(String code) {
        return base()
                .setContentTitle("配对中…")
                .setContentText("配对码 " + code + " · 正在交换密钥，约 5~20 秒")
                .setStyle(new Notification.BigTextStyle()
                        .bigText("配对码 " + code + "\n正在和本机 adbd 做 SPAKE2 密钥交换，请稍等。"))
                .build();
    }

    private void resultNotification(boolean ok, String msg) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CH)
                    : new Notification.Builder(this);
            nm.notify(NID, b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setContentTitle(ok ? "✅ 已配对并连接" : "❌ 配对失败")
                    .setContentText(msg)
                    .setStyle(new Notification.BigTextStyle().bigText(msg))
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .build());
        } catch (Throwable th) {
            GwLog.i("pair svc result notify: " + th);
        }
    }

    private static String extractError(String json) {
        if (json == null || json.isEmpty()) return "没有任何返回（可能端口没发现）";
        try {
            org.json.JSONObject j = new org.json.JSONObject(json);
            String e = j.optString("error", "");
            if (!e.isEmpty()) return e;
        } catch (Throwable ignored) {
        }
        return json.length() > 300 ? json.substring(0, 300) + "…" : json;
    }

    /** 由 App 侧调用：把输入框挂到通知栏 */
    static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, PairInputService.class).setAction(ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable th) {
            GwLog.i("pair svc start failed: " + th);
        }
    }

    static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, PairInputService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
