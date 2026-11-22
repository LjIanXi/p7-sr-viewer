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
        startForegroundSafely();
        if (rx == null) {
            rx = new SrTcpReceiver(new SrTcpReceiver.Sink() {
                @Override
                public void onFrame(String json) {
                    latestFrame = json;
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
