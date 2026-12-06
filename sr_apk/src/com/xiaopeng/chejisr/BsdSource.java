package com.xiaopeng.chejisr;

import android.content.Context;
import android.util.Log;

/**
 * 盲区（BSD）数据源：车机侧只读，不经过仪表端。
 *
 * 两条路径，按可靠性排序：
 *   1. adb shell → `dumpsys car_service | grep SCU_BSD_*`：读的是 CarPropertyService
 *      自己缓存的 lastEvent，不受 getProperty 冻结影响，最可靠（需要一次授权）。
 *   2. 反射 CarProperty.getProperty：免授权，但小鹏的 CarPermissionManager 会拦普通应用，
 *      而且实测"读到 1 之后服务端再变 0 收不到"，只能当补充。
 *
 * 采信规则：dumpsys 3 秒内的值优先；否则用反射值；都没有就返回"未知"，
 * 前端据此保持上一次显示，不要因为读不到就把正在亮的警告灭掉。
 */
public final class BsdSource {

    private static final String TAG = "SrBsd";

    private static volatile int left = -1, right = -1;
    private static volatile long adbAt = 0;
    private static volatile int refL = -1, refR = -1;
    private static volatile long refAt = 0;
    private static volatile String src = "未启动";
    private static Thread thread;

    private BsdSource() {
    }

    /** 只在应用启动时调一次；重复调用无副作用 */
    public static synchronized void start(final Context ctx) {
        if (thread != null) return;
        final Context app = ctx.getApplicationContext();
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                // 全量 dump 才有 lastEvent 段（--services CarPropertyService 不含），
                // 设备侧 grep 后只回传两行，实测约 30 ms。
                final String cmd = "dumpsys car_service 2>/dev/null"
                        + " | grep -oE 'SCU_BSD_(LEFT|RIGHT)_WARNING.*int32Values: \\[[0-9-]+\\]'";
                int refRound = 0;
                while (true) {
                    try {
                        String out = AdbShell.execSecondary(app, cmd, 3000);
                        if (out != null && out.length() > 0) {
                            int l = -1, r = -1;
                            for (String ln : out.split("\n")) {
                                int p = ln.indexOf("int32Values: [");
                                int q = p < 0 ? -1 : ln.indexOf(']', p);
                                if (p < 0 || q < 0) continue;
                                int v;
                                try {
                                    v = Integer.parseInt(ln.substring(p + 14, q).trim());
                                } catch (NumberFormatException e) {
                                    continue;
                                }
                                if (ln.contains("SCU_BSD_LEFT_WARNING")) l = v;
                                else if (ln.contains("SCU_BSD_RIGHT_WARNING")) r = v;
                            }
                            // 两侧都要有才采信：某一侧从未产生过事件时 dumpsys 没有对应行，
                            // 用它去覆盖会把已知状态抹掉。
                            if (l >= 0 && r >= 0) {
                                left = l;
                                right = r;
                                adbAt = System.currentTimeMillis();
                                src = "adb";
                            }
                        } else if (adbAt == 0) {
                            src = "adb:" + AdbShell.state();
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "dumpsys 轮询异常: " + t);
                    }

                    // 反射通道：每 5 轮试一次即可（它要么一直可用，要么一直没权限）
                    if (++refRound % 5 == 0) {
                        try {
                            Boolean a = CarBridge.readBsdLeft();
                            Boolean b = CarBridge.readBsdRight();
                            if (a != null && b != null) {
                                refL = a ? 1 : 0;
                                refR = b ? 1 : 0;
                                refAt = System.currentTimeMillis();
                                if (adbAt == 0) src = "property";
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    try {
                        // 200 ms 轮询（走独立的第二条 adb 连接，避免和导航轮询抢锁）
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "sr-bsd");
        thread.setDaemon(true);
        thread.start();
    }

    /** 前端轮询用：JSON 很小，一次字符串拼接，无对象分配压力 */
    public static String json() {
        long now = System.currentTimeMillis();
        int l = -1, r = -1;
        String s;
        if (adbAt > 0 && now - adbAt <= 5000) {
            l = left;
            r = right;
            s = "adb";
        } else if (refAt > 0 && now - refAt <= 5000) {
            l = refL;
            r = refR;
            s = "property";
        } else {
            s = src;
        }
        return "{\"l\":" + l + ",\"r\":" + r + ",\"ok\":" + (l >= 0 && r >= 0)
                + ",\"src\":\"" + s.replace("\"", "'") + "\",\"adb\":\"" + AdbShell.state().replace("\"", "'")
                + "\"}";
    }
}
