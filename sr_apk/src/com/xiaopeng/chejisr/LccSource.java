package com.xiaopeng.chejisr;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

/**
 * LCC 状态读取。
 *
 * 为什么不用 CarProperty：SCU_XPILOT_ST / SCU_ACC_ST 属于厂商权限 `SCU_XPI`，
 * 我们这个平台签名拿不到 —— 实车报：
 *   SecurityException: CarPermissionManager has not grated! ret:2
 *   CarPermissionManager SCU_XPI
 * 盲区那两个属性不需要这个权限，所以 CarBridge 能读、LCC 不能。
 *
 * 改走 adb shell 的 `dumpsys car_service`：它的 lastEvent 段带每个属性的当前值，
 * shell 身份能直接读，实测一次只要 0.35 s。每 2 s 轮询一次足够（LCC 不是高频状态）。
 */
public final class LccSource {

    private static final String TAG = "SrLcc";
    private static final String CMD =
            "dumpsys car_service 2>/dev/null | grep 'lastEvent' "
                    + "| grep -E 'SCU_(XPILOT_ST|ACC_ST)'";

    private static volatile int xp = Integer.MIN_VALUE;
    private static volatile int acc = Integer.MIN_VALUE;
    private static volatile String err = "未启动";
    private static volatile boolean running = false;
    private static volatile long lastPollAt = 0;

    private LccSource() {}

    public static void start(final Context c) {
        if (running) return;
        running = true;
        final Context app = c.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                // 等 Activity / adb 授权都就绪再开始，别在启动瞬间连着弹授权框
                SystemClock.sleep(4000);
                while (running) {
                    poll(app);
                    SystemClock.sleep(2000);
                }
            }
        }, "sr-lcc").start();
    }

    private static void poll(Context c) {
        String out = AdbShell.exec(c, CMD, 6000);
        if (out == null) {
            err = "adb 未授权";
            return;
        }
        int newXp = Integer.MIN_VALUE, newAcc = Integer.MIN_VALUE;
        for (String line : out.split("\n")) {
            int v = parseVal(line);
            if (v == Integer.MIN_VALUE) continue;
            if (line.contains("SCU_XPILOT_ST")) newXp = v;
            else if (line.contains("SCU_ACC_ST")) newAcc = v;
        }
        if (newXp == Integer.MIN_VALUE && newAcc == Integer.MIN_VALUE) {
            err = "dumpsys 未返回 XPILOT/ACC";
            return;
        }
        if (newXp != Integer.MIN_VALUE) xp = newXp;
        if (newAcc != Integer.MIN_VALUE) acc = newAcc;
        err = "";
        lastPollAt = System.currentTimeMillis();
    }

    /** 从 "...int32Values: [4], int64Values..." 里取第一个整数 */
    private static int parseVal(String s) {
        int p = s.indexOf("int32Values: [");
        if (p < 0) return Integer.MIN_VALUE;
        p += "int32Values: [".length();
        int e = s.indexOf(']', p);
        if (e <= p) return Integer.MIN_VALUE;
        String v = s.substring(p, e).trim();
        int comma = v.indexOf(',');
        if (comma > 0) v = v.substring(0, comma).trim();
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException ignored) {
            return Integer.MIN_VALUE;
        }
    }

    public static int xp() { return xp; }
    public static int acc() { return acc; }
    public static String err() { return err; }
    public static long lastPollAt() { return lastPollAt; }
}
