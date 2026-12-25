package com.zcode.remote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;
import android.content.pm.ServiceInfo;

/**
 * 后台保活服务
 *
 * 没有它，App 一切到后台就是个"后台应用"，系统随手就能把它冻住或杀掉 ——
 * 网页跟电脑的连接跟着断，回来就得重新"连接 Win"。
 * 挂一个常驻通知把进程标成"前台服务"，网页自己维持着连接。
 *
 * 它只能让系统"不轻易"动这个进程。各品牌手机自己的省电管家（比如荣耀的"应用启动管理"）
 * 要不要放行，是机主在手机设置里决定的，App 管不了，也不再去猜、去提醒。
 */
public class KeepAliveService extends Service {

    static final String ACTION_EXIT = "com.zcode.remote.EXIT";

    private static final String CHANNEL = "keep_alive";
    private static final int NOTIFY_ID = 1001;

    /** 服务现在是否活着（避免重复起、也避免在不该起的时候去起） */
    static boolean running = false;
    private static KeepAliveService inst;
    private boolean busy;              // 网页里 GLM 正在干活

    // 保活永远是开着的（网页加载完就起服务），所以没有"开/关"这个设置，直接用 start / stop。

    static void start(Context c) {
        if (running) return;
        try {
            c.startForegroundService(new Intent(c, KeepAliveService.class));
        } catch (Exception e) {
            // 系统不让起（比如刚被用户划掉）就算了，不影响 App 正常用
        }
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, KeepAliveService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        inst = this;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            // 最低一档：不响、不震动、不在状态栏挂图标，只在通知栏里安静躺着
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "保持连接", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            ch.setDescription("切后台时保持与电脑的连接");
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_EXIT.equals(intent.getAction())) {
            MainActivity.exitApp();      // 关掉界面（任务被移除时服务也会跟着停）
            stopSelf();
            return START_NOT_STICKY;
        }
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFY_ID, n);
        }
        return START_NOT_STICKY;
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent exit = new Intent(this, KeepAliveService.class).setAction(ACTION_EXIT);
        PendingIntent pe = PendingIntent.getService(this, 1, exit,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("ZCode 正在后台保持连接")
                .setContentText(busy ? "GLM 正在执行任务…" : "回到 ZCode 可以直接继续")
                .setContentIntent(pi)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_notify), "退出 ZCode", pe).build());
        return b.build();
    }

    /** 网页里 GLM 开始干活 / 干完了：常驻通知上的文字跟着变，拉下通知栏一眼能看出 */
    static void setBusy(Context c, boolean b) {
        if (inst == null || inst.busy == b) return;
        inst.busy = b;
        Notification n = inst.buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            inst.startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            inst.startForeground(NOTIFY_ID, n);
        }
    }

    /** 用户在最近任务里把 App 划掉了：这是明确的"我要关掉"，跟着停 */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        inst = null;
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
