package com.vdesk;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import com.sanbuff.ai.diagnostic.DiagMqtt;

/**
 * 后台保活：主进程持有前台服务，避免没有可见界面时被系统判为 cached 后冻结
 * MQTT/agent 线程（冻结后既不回调断线，也不会自动重连）。
 *
 * 需要保活的模式：PC 控制台；VIP 脱离 AI 控制台之后。
 * 不需要：AI 控制台在前台；端侧浮窗（本身是可见 FGS，能自保活）。
 */
public final class CloudLinkService extends Service {
    private static final String CHANNEL = "vdesk_cloud";
    private static final int NOTI_ID = 0x5644;
    private static volatile boolean sConsoleVisible;

    public static void ensure(Context ctx) {
        try {
            Intent i = new Intent(ctx, CloudLinkService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Throwable ignored) {
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, CloudLinkService.class));
        } catch (Throwable ignored) {
        }
    }

    /** AI 控制台（AgentBrowserActivity）可见性；离开时按需转存保活。 */
    public static void setConsoleVisible(Context ctx, boolean visible) {
        sConsoleVisible = visible;
        refresh(ctx);
    }

    public static void refresh(Context ctx) {
        if (ctx == null) return;
        if (shouldKeepAlive(ctx)) ensure(ctx);
        else stop(ctx);
    }

    public static boolean shouldKeepAlive(Context ctx) {
        if (AgentOverlayService.RUNNING) return false;   /* 浮窗可见即自保活 */
        if (WorkbenchMode.isPc()) return true;           /* PC 控制台 */
        return DiagMqtt.shouldStart(ctx) && !sConsoleVisible;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "云端连接", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTI_ID, buildNotification());
        return START_STICKY;
    }

    private Notification buildNotification() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        int icon = getApplicationInfo().icon;
        b.setSmallIcon(icon != 0 ? icon : android.R.drawable.stat_notify_sync)
                .setContentTitle("vdesk 后台连接")
                .setContentText("PC 控制台 / VIP 后台保活中")
                .setOngoing(true);
        return b.build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
