package com.xiaopeng.chejisr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

/**
 * SR 帧接收的常驻宿主。
 *
 * 为什么要有它：仪表侧 srstream.sh 是"仪表主动连车机 7000"的长连接循环。
 * 如果接收端跟着 Activity 走，用户一退出、或车机重启没人拉起，
 * 仪表就连不上（连接被拒 → 100 帧的循环空转 → 反复重连），SR 画面永远不来。
 *
 * 现在的分工：
 *   - 本 Service 持唯一的 SrTcpReceiver，进程活着就一直监听（START_STICKY，被杀自动重启）；
 *   - BootReceiver 在开机时 ensureStarted()；
 *   - MainActivity 只 setListener/clearListener 订阅，不自己开 socket。
 * 这样端口不会出现"Activity 一个 7000、Service 一个 7001"的互相踩踏。
 *
 * 前台服务需要通知（系统强制），这里用最低重要性 + 不显示时间，尽量不干扰车机 UI。
 */
public final class SrReceiverService extends Service {

    private static final String TAG = "SrReceiver";
    private static final String CH_ID = "sr_rx";
    private static final int NID = 7000;

    private static volatile SrReceiverService inst;

    private SrTcpReceiver rx;
    private Thread thread;
    private static volatile SrTcpReceiver.Sink listener;

    /** 最近一帧/最近状态：Activity 重建后立刻能补上，不用干等下一个 0.25 s 周期 */
    private static volatile String latestFrame;
    /**
     * 最后一帧到达的时刻。
     * 必须用 SystemClock.elapsedRealtime()（开机以来毫秒数），**不能用墙钟**：
     * 车机的 RTC 会跳（休眠唤醒后 NTP 一校正就跳几分钟甚至回到 1970），
     * 用 System.currentTimeMillis() 的话 frameAgeMs() 会算出负数或几万秒，
     * 于是"到底有没有在推帧"永远判断错，自动拉起/巡检跟着一起失效。
     */
    private static volatile long lastFrameAt;
    private static volatile String latestStatus;

    /** 幂等拉起：Activity 和 BootReceiver 都可以调 */
    public static void ensureStarted(Context c) {
        Intent i = new Intent(c, SrReceiverService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable t) {
            Log.w(TAG, "拉起失败: " + t);
        }
    }

    /**
     * 订阅帧。传 null 取消订阅。
     * 注册时会立刻补发缓存的最新一帧与状态，避免页面刚起来时画面空白。
     */
    public static void setListener(SrTcpReceiver.Sink s) {
        listener = s;
        if (s != null) {
            String f = latestFrame;
            String st = latestStatus;
            if (f != null) s.onFrame(f);
            if (st != null) s.onStatus(st);
        }
    }

    /** 距最后一帧到达的毫秒数；从未收到过返回 Long.MAX_VALUE */
    public static long frameAgeMs() {
        long t = lastFrameAt;
        return t == 0 ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - t;
    }

    /**
     * 等仪表数据到达（车机收到帧即视为链路正常），最多等 ms 毫秒。
     * 部署流程 / 开机拉起 / 立即拉起共用这一判定，不再各自定义「成功」。
     */
    public static boolean waitForFrames(long ms) {
        long t0 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t0 < ms) {
            if (frameAgeMs() < 6000) return true;
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return false;
    }

    public static boolean running() {
        SrReceiverService s = inst;
        return s != null && s.rx != null;
    }

    public static int port() {
        SrReceiverService s = inst;
        return s != null && s.rx != null ? s.rx.port() : -1;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        try { SrTcpReceiver.captureFile = new java.io.File(getExternalFilesDir(null), "lane_cap.log"); } catch (Throwable ignored) {}
        startForegroundSafely();
        if (rx == null) {
            rx = new SrTcpReceiver(new SrTcpReceiver.Sink() {
                @Override
                public void onFrame(String json) {
                    latestFrame = json;
                    lastFrameAt = SystemClock.elapsedRealtime();
                    SrTcpReceiver.Sink s = listener;
                    if (s != null) s.onFrame(json);
                }

                @Override
                public void onStatus(String json) {
                    latestStatus = json;
                    SrTcpReceiver.Sink s = listener;
                    if (s != null) s.onStatus(json);
                }
            });
            thread = new Thread(rx, "sr-tcp-rx");
            thread.start();
            Log.i(TAG, "接收端已启动");

            /* 后台自愈：链路断了就自己去拉仪表端。
               只靠"打开 App 时拉起"不够 —— 车机上没人会主动点图标，
               开机广播又可能几天不来一次（车机大多是休眠唤醒）。
               每 60 s 看一眼帧龄，超过 60 s 没帧才试一次拉起（autoKick 内部还有防抖 + 有帧就跳过）。
               间隔不放太短：30510 对频繁连接也敏感，没必要为了几十秒的恢复速度去挤它。 */
            new Thread(new Runnable() {
                @Override
                public void run() {
                    while (inst != null) {
                        try { Thread.sleep(60000); } catch (InterruptedException e) { return; }
                        long age = frameAgeMs();
                        if (age > 60000) {
                            String why = age == Long.MAX_VALUE ? "从未收到帧" : (age / 1000) + "s 没帧";
                            SrAutoStart.autoKick(SrReceiverService.this, why);
                        }
                    }
                }
            }, "sr-selfheal").start();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 被系统杀掉后自动重建；接收端是"必须一直在"的东西
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "接收端销毁");
        if (rx != null) {
            rx.stop();
            rx = null;
        }
        inst = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** 前台通知：API 26+ 必须先建渠道；失败不能让服务起不来 */
    private void startForegroundSafely() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CH_ID, "SR 数据接收", NotificationManager.IMPORTANCE_MIN);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CH_ID)
                    : new Notification.Builder(this);
            b.setContentTitle("车机SR")
                    .setContentText("仪表数据接收中")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setOngoing(true)
                    .setShowWhen(false);
            startForeground(NID, b.build());
        } catch (Throwable t) {
            // 车机可能裁剪了通知服务；服务本身仍要活着，只是没有通知
            Log.w(TAG, "startForeground 失败: " + t);
        }
    }
}
