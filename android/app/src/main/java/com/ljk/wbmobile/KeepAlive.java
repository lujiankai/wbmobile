package com.ljk.wbmobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.util.Log;

import com.ljk.wbmobile.TaskProgress.Snapshot;
import com.ljk.wbmobile.TaskProgress.Stage;

/** 用已有前台服务通知展示任务进度。任务结束后恢复保活通知。 */
public class KeepAlive extends Service {
    private static final String CH = "wb_alive";
    private static final String ALERT = "wb_attention";
    private static final String RESULT = "wb_result";
    private static final String STOP = "com.ljk.wbmobile.STOP_TURN";
    private static final int NID = 4101, REMINDER = 4102;

    // 生命周期和 ACP 的快照回调都在主线程。服务重建时保留同进程中仍在执行的任务。
    private static KeepAlive service;
    private static Snapshot task;
    private static boolean chatVisible;
    private android.content.res.Resources words;
    private NotificationManager notifications;
    private Handler handler;
    private boolean refreshScheduled;
    private final Runnable refresh = this::refreshProgress;

    static void start(Context context) {
        if (context == null) return;
        try {
            context.startForegroundService(new Intent(context, KeepAlive.class));
        } catch (RuntimeException e) {
            Log.w("KeepAlive", "前台服务未启动：" + e.getClass().getSimpleName());
        }
    }

    static void stop(Context context) {
        try {
            context.stopService(new Intent(context, KeepAlive.class));
        } catch (RuntimeException ignored) {
        }
    }

    static void setChatVisible(boolean visible) {
        if (chatVisible == visible) return;
        chatVisible = visible;
        if (service != null) service.remind(task);
    }

    static void onProgress(Snapshot next) {
        Snapshot previous = task;
        task = next == null || next.stage.terminal() ? null : next;
        if (service == null) return;
        // 合并快速交替的工具/文本事件，授权和停止等操作状态立即刷新。
        if (task != null && previous != null && previous.actionId.equals(task.actionId)
                && !previous.stage.waiting() && !task.stage.waiting() && task.stage != Stage.STOPPING) {
            if (!service.refreshScheduled) {
                service.refreshScheduled = true;
                service.handler.postDelayed(service.refresh, 500L);
            }
            return;
        }
        service.handler.removeCallbacks(service.refresh);
        service.refreshProgress();
        service.remind(next);
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(getMainLooper());
        notifications = getSystemService(NotificationManager.class);
        updateLanguage();
        startForeground(NID, build());
        service = this;
        remind(task);
    }

    static void languageChanged() {
        if (service == null) return;
        service.updateLanguage();
        service.refreshProgress();
        if (task != null && task.stage.waiting()) service.remind(task);
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        if (words != null && !words.getConfiguration().getLocales().equals(
                UiLanguage.resources(this).getConfiguration().getLocales())) languageChanged();
    }

    private void updateLanguage() {
        words = UiLanguage.resources(this);
        NotificationChannel channel = new NotificationChannel(CH, ui(R.string.channel_progress), NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        channel.setSound(null, null);
        notifications.createNotificationChannel(channel);
        notifications.createNotificationChannel(new NotificationChannel(ALERT, ui(R.string.channel_attention), NotificationManager.IMPORTANCE_HIGH));
        notifications.createNotificationChannel(new NotificationChannel(RESULT, ui(R.string.channel_result), NotificationManager.IMPORTANCE_DEFAULT));
    }

    private String stageName(Stage stage) {
        return words.getString(switch (stage) {
            case STARTING -> R.string.stage_starting;
            case THINKING -> R.string.stage_thinking;
            case REPLYING -> R.string.stage_replying;
            case TOOL -> R.string.stage_tool;
            case PERMISSION -> R.string.stage_permission;
            case QUESTION -> R.string.stage_question;
            case STOPPING -> R.string.stage_stopping;
            case DONE -> R.string.stage_done;
            case FAILED -> R.string.stage_failed;
            case STOPPED -> R.string.stage_stopped;
            case AUTO_PAUSED -> R.string.stage_auto_paused;
        });
    }

    @Override
    public void onDestroy() {
        if (service == this) service = null;
        handler.removeCallbacks(refresh);
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            Uri data = intent.getData();
            if (data != null && "wb-stop".equals(data.getScheme())) {
                String actionId = data.getSchemeSpecificPart();
                new Thread(() -> WbAcpClient.get().cancelFromNotification(actionId), "wb-notify-stop").start();
            }
            return START_STICKY;
        }
        // 前台服务被系统重建时（Activity 没起来），网关也要在
        try {
            LocalServer.ensure(getApplicationContext(), new Config(this));
        } catch (Throwable ignored) {
        }
        return START_STICKY;
    }

    private void refreshProgress() {
        refreshScheduled = false;
        try {
            notifications.notify(NID, build());
        } catch (RuntimeException e) {
            Log.w("KeepAlive", "进度通知不可用：" + e.getClass().getSimpleName());
        }
    }

    private Notification.Builder base(String channel) {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        return new Notification.Builder(this, channel)
                .setSmallIcon(R.drawable.ic_workbuddy_status)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE));
    }

    private Notification build() {
        Notification.Builder b = base(CH).setOngoing(true).setOnlyAlertOnce(true)
                // 显式分组，避免 ColorOS 自动折叠 Shizuku 配对通知的输入框。
                .setGroup("wb_keepalive");
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if (task == null) {
            return b.setGroupSummary(true).setShowWhen(false).setContentTitle(ui(R.string.service_title))
                    .setContentText(ui(R.string.service_hint)).build();
        }
        Stage stage = task.stage;
        String detail = stage.waiting() ? ui(R.string.show_request) : ui(R.string.show_progress);
        if (!stage.waiting() && task.contextPercent >= 70) detail = ui(R.string.context_used, task.contextPercent);
        if (task.steps > 0) detail = ui(R.string.tools_used, task.steps, detail);
        b.setContentTitle(stageName(stage)).setContentText(detail).setWhen(task.started)
                .setShowWhen(true).setUsesChronometer(true);
        if (!stage.waiting()) b.setProgress(0, 0, true);
        if (stage != Stage.STOPPING) {
            // data 参与 PendingIntent 身份匹配。旧通知上的停止按钮永远不会被更新成新一轮。
            Intent stop = new Intent(this, KeepAlive.class).setAction(STOP)
                    .setData(Uri.fromParts("wb-stop", task.actionId, null));
            PendingIntent action = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE);
            Notification.Action.Builder button = new Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_delete), ui(R.string.stop_turn), action);
            if (Build.VERSION.SDK_INT >= 31) button.setAuthenticationRequired(true);
            b.addAction(button.build());
        }
        return b.build();
    }

    /** 单独的提醒只在后台出现。授权只能回到对话内确认。 */
    private void remind(Snapshot state) {
        Stage stage = state == null ? null : state.stage;
        try {
            notifications.cancel(REMINDER);
            if (stage == null || !stage.remind(chatVisible) || !notifications.areNotificationsEnabled()) return;
            String detail = stage.waiting() ? ui(R.string.show_request) : ui(R.string.show_result);
            if (!stage.waiting() && state.contextPercent >= 70) {
                detail = ui(R.string.context_used, state.contextPercent) + " · " + detail;
            }
            Notification.Builder notice = base(stage.waiting() ? ALERT : RESULT)
                    .setContentTitle(stageName(stage))
                    .setContentText(detail)
                    .setGroup("wb_reminder").setAutoCancel(true);
            notifications.notify(REMINDER, notice.build());
        } catch (RuntimeException e) {
            Log.w("KeepAlive", "任务提醒不可用：" + e.getClass().getSimpleName());
        }
    }

    private String ui(int id, Object... args) {
        return words.getString(id, args);
    }
}
