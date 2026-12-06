package com.xiaopeng.chejisr;

import android.service.notification.NotificationListenerService;
import android.util.Log;

/**
 * 只为两件事存在：
 *   1. 作为 {@code MediaSessionManager.getActiveSessions(listener)} 的凭证 ——
 *      没有这个（且没被用户授权）就拿不到任何 MediaController，歌词无从取起；
 *   2. 记录授权/连接状态，供设置页提示「是否已开启通知使用权」。
 *
 * 真正的取数在 {@link LyricSource#poll}，由 Activity 的 1 s 定时器驱动，
 * 这样即使本 Service 被系统回收，只要授权还在，Activity 一回来就能继续取。
 */
public class LyricListenerService extends NotificationListenerService {

    private static final String TAG = "SrLyricSvc";
    private static volatile boolean connected;

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        connected = true;
        Log.i(TAG, "通知使用权已连接");
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        connected = false;
        Log.w(TAG, "通知使用权断开");
    }

    public static boolean connected() {
        return connected;
    }
}
