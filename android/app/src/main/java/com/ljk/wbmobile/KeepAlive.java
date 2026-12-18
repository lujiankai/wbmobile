package com.ljk.wbmobile;

import android.R;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/* loaded from: classes.dex */
public class KeepAlive extends Service {
    private static final String CH = "wb_alive";
    private static final int NID = 4101;

    static void start(Context context) {
        if (context == null) {
            return;
        }
        try {
            Intent intent = new Intent(context, (Class<?>) KeepAlive.class);
            int i = Build.VERSION.SDK_INT;
            context.startForegroundService(intent);
        } catch (Throwable th) {
        }
    }

    static void stop(Context context) {
        try {
            context.stopService(new Intent(context, (Class<?>) KeepAlive.class));
        } catch (Throwable th) {
        }
    }

    @Override // android.app.Service
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override // android.app.Service
    public void onCreate() {
        super.onCreate();
        try {
            startForeground(NID, build());
        } catch (Throwable th) {
        }
    }

    @Override // android.app.Service
    public int onStartCommand(Intent intent, int i, int i2) {
        try {
            startForeground(NID, build());
        } catch (Throwable th) {
        }
        // 前台服务被系统重建时（Activity 没起来），网关也要在
        try {
            LocalServer.ensure(getApplicationContext(), new Config(this));
        } catch (Throwable th) {
        }
        return 1;
    }

    private Notification build() {
        int i = Build.VERSION.SDK_INT;
        NotificationManager notificationManager = (NotificationManager) getSystemService("notification");
        if (notificationManager != null && notificationManager.getNotificationChannel(CH) == null) {
            NotificationChannel notificationChannel = new NotificationChannel(CH, "后台运行", 2);
            notificationChannel.setShowBadge(false);
            notificationChannel.setSound(null, null);
            notificationManager.createNotificationChannel(notificationChannel);
        }
        Intent intent = new Intent(this, (Class<?>) MainActivity.class);
        intent.addFlags(805306368);
        int i2 = Build.VERSION.SDK_INT;
        PendingIntent activity = PendingIntent.getActivity(this, 0, intent, 201326592);
        int i3 = Build.VERSION.SDK_INT;
        Notification.Builder builder = new Notification.Builder(this, CH);
        builder.setSmallIcon(R.drawable.stat_notify_sync).setContentTitle("wb 在后台运行").setContentText("引擎保持连接，切到后台也不会断").setOngoing(true).setShowWhen(false).setContentIntent(activity)
                // ★ 显式分组：不设 group 时，同一 App 有 2 条以上通知会被 ColorOS
                //   自动聚合成 GROUP_SUMMARY，配对通知的 action（输入框）就被折叠没了。
                .setGroup("wb_keepalive").setGroupSummary(true);
        int i4 = Build.VERSION.SDK_INT;
        return builder.build();
    }
}
