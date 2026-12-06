package com.xiaopeng.chejisr;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;

/**
 * 车机侧开机拉起仪表端取数脚本。
 *
 * 仪表端不再装任何自启（不写 p7boot.sh、不写 rc.local）：
 *   - 部署时脚本已经落在仪表 /data/sr（重启不丢）；
 *   - 车机开机广播里延迟一段时间，用仪表管理通道（30510）执行 /data/sr/srboot.sh。
 *
 * 好处是把"改别人的启动脚本"这件事彻底去掉，风险只在车机侧；
 * 代价是车机 APK 必须保持安装（它才是拉起方）。
 *
 * 仪表系统比车机慢，所以用"延迟 + 轮询"：先等 45 s，之后每 30 s 试一次，
 * 最多 10 分钟。探测就是一次 TCP 连接，开销可以忽略。
 */
public final class SrAutoStart {

    private static final String TAG = "SrBoot";
    private static final String PREF = "sr_deploy";
    private static final String K_ENABLED = "autoStart";

    private static volatile boolean running;

    private SrAutoStart() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 是否允许开机自动拉起（默认开） */
    public static boolean enabled(Context c) {
        return prefs(c).getBoolean(K_ENABLED, true);
    }

    public static void setEnabled(Context c, boolean v) {
        prefs(c).edit().putBoolean(K_ENABLED, v).commit();
    }

    /** 开机广播里调用：延迟后开始轮询，不阻塞广播线程 */
    public static void schedule(final Context ctx) {
        if (running) return;
        if (!enabled(ctx)) {
            Log.i(TAG, "开机拉起已关闭（设置里关掉了）");
            return;
        }
        running = true;
        final Context app = ctx.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    sleep(45000);                 // 等仪表系统起来
                    for (int i = 0; i < 20; i++) {
                        // 已经收到帧就别碰 30510：仪表端可能自己在跑（或上一个车机进程拉过），
                        // 这里再去 probe 一次纯属给管理通道加压力。保活帧也算数。
                        if (SrReceiverService.frameAgeMs() < 30000) {
                            Log.i(TAG, "开机已有帧流，跳过拉起");
                            return;
                        }
                        if (tryStart(app)) return;
                        if (i < 19) sleep(30000); // 再每 30 s 试一次
                    }
                    Log.w(TAG, "开机拉起仪表端超时（30510 一直不可用）");
                } finally {
                    running = false;
                }
            }
        }, "sr-autostart").start();
    }

    /**
     * 立刻试一次。返回是否成功发起。
     * 命令放后台执行（setsid + &），30510 只需要把命令下过去，不用等脚本跑完——
     * srboot.sh 在 fwd 模式下会阻塞 20 s 做健康检查，同步等会超时。
     */
    public static boolean tryStart(Context ctx) {
        String host = prefs(ctx).getString("host", "172.20.1.40");
        if (host == null || host.trim().isEmpty()) {
            Log.w(TAG, "仪表地址为空，跳过拉起");
            return false;
        }
        IcRpc rpc = new IcRpc(host.trim());
        if (!rpc.probe()) return false;
        try {
            // 命令必须短：30510 对单条命令长度有限制。
            // srboot.sh 内部自己 setsid + 日志重定向，这里只发 25 个字符。
            // 后台命令没有 stdout，30510 回「合法帧头 + 空 body」是正常的，
            // 命令其实已经下发。以前用 exec() 把空响应一律抛异常 → 误报「拉起失败」。
            rpc.execFireAndForget("sh /data/sr/srboot.sh &");
            Log.i(TAG, "已通过 30510 下发拉起命令 srboot.sh（" + host + "）");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "拉起命令下发失败：" + t);
            return false;
        }
    }

    /**
     * 上次真正下发拉起命令的时刻（elapsedRealtime，只放内存）。
     *
     * 这里原来是 SharedPreferences 里的墙钟时间戳 + 5 分钟冷却，是个真 bug：
     * 车机 RTC 会跳（休眠唤醒后一联网就校时，往回跳很常见），
     * 一旦存进去的 lastTryAt 比当前时间还大，`now - last < 5min` 就永远成立，
     * **自动拉起从此静默失效，只能手动点「立即拉起」** —— 用户报的就是这个。
     * 改成 elapsedRealtime（开机以来单调递增，不受对时影响）+ 不持久化：
     * 进程重启就归零，正好允许新进程重新拉一次。
     */
    private static volatile long lastKickAt = 0;
    /** 连续失败次数，用来做退避（成功或有帧就清零） */
    private static volatile int failCount = 0;

    /**
     * 状态驱动的自动拉起：**没数据才拉，有数据什么都不做**。
     * 打开 App、回到前台、后台自愈都走这一个入口，判据只有"帧龄"，不看时间间隔。
     *
     * 「有帧」包含 srfwd 的静止保活帧（500 ms 一帧重复当前快照）—— 这是**有意为之**：
     * 只要链路上还有帧在流，就说明仪表端进程活着，没必要再去碰 30510。
     * 30510 是单会话管理通道，能不碰就不碰。
     */
    public static boolean autoKick(Context c, String why) {
        if (!enabled(c)) return false;
        if (SrReceiverService.frameAgeMs() < 15000) {       // 正在推帧（含保活），别去干扰
            failCount = 0;                                  // 链路恢复了，退避清零
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        // 冷却按连续失败次数递增（30 s → 60 → 90 → 120 … 封顶 180 s）：
        // 没部署过 / 仪表端长期不通的车，原来每 30 s 就去 probe 一次，纯属白耗。
        long gap = Math.min(30000L * Math.max(1, failCount), 180000L);
        if (lastKickAt != 0 && now - lastKickAt < gap) return false;
        lastKickAt = now;
        boolean ok = tryStart(c);
        if (ok) {
            failCount = 0;
        } else {
            if (failCount < 6) failCount++;
        }
        Log.i(TAG, "自动拉起[" + why + "] → " + (ok ? "已下发" : "30510 不可用，退避 " + gap / 1000 + "s"));
        return ok;
    }

    /**
     * 旧签名保留（MainActivity 在用）。语义已等同于 autoKick：
     * 冷却由"30 秒防抖 + 有帧跳过"接管，minIntervalMs 不再使用。
     */
    public static boolean tryStartIfDue(Context c, long minIntervalMs) {
        return autoKick(c, "app");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
