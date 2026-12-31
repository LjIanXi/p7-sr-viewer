package com.xiaopeng.chejisr;

import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

/**
 * 网页设置面板 ↔ 原生部署能力的桥。
 *
 * 页面侧调用 window.SRNative.xxx()；原生日志通过
 * window.__SRDeploy.onLog(text) / onDone(json) / onStatus(text) 回推。
 * 所有网络动作都在独立线程执行，不阻塞 UI。
 */
public final class SrNative {

    private static final String PREF = "sr_deploy";

    private final Context ctx;
    private final WebView web;

    SrNative(Context ctx, WebView web) {
        this.ctx = ctx.getApplicationContext();
        this.web = web;
    }

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 读取保存的配置（JSON） */
    @JavascriptInterface
    public String getConfig() {
        SharedPreferences p = prefs();
        return "{\"host\":\"" + esc(p.getString("host", "172.20.1.40")) + "\""
                + ",\"port\":" + p.getInt("port", 2221)
                + ",\"user\":\"" + esc(p.getString("user", "root")) + "\""
                + ",\"pass\":\"" + esc(p.getString("pass", "")) + "\""
                + ",\"mode\":" + p.getInt("mode", 0)
                + ",\"recvPort\":" + p.getInt("recvPort", 7000)
                + ",\"ip\":\"" + esc(String.valueOf(FtpClient.localEthIp())) + "\"}";
    }

    /** 导航数据（车机 logcat，经本地 adb；无引导数据时 guide=false，前端淡出卡片） */
    @JavascriptInterface
    public String getNav() {
        return NavSource.json();
    }

    /**
     * 辅助驾驶状态（LCC/ACC），给「自车车道线染蓝」用。
     * 走车机 CarProperty，不走仪表；-2147483648 表示这一项读不到。
     * 命名：lcc = SCU_LCC_SW，acc = SCU_ACC_ST，xp = SCU_XPILOT_ST。
     */
    @JavascriptInterface
    public String getAdas() {
        // CarProperty 需要厂商权限 SCU_XPI，我们拿不到；改读 LccSource（adb dumpsys）。
        // lcc 这一个字段保留但恒为 MIN_VALUE：SCU_LCC_SW 实车全程不产生事件，没用。
        int xp = LccSource.xp();
        int acc = LccSource.acc();
        return "{\"ok\":1"
                + ",\"lcc\":" + Integer.MIN_VALUE
                + ",\"acc\":" + acc
                + ",\"xp\":" + xp
                + ",\"avail\":" + (xp != Integer.MIN_VALUE ? 1 : 0)
                + ",\"err\":\"" + esc(LccSource.err()) + "\"}";
    }

    /**
     * 导航引导卡片上的原始文字（无障碍读到的）。
     * 这是**用户眼睛看到的那个**，比日志更权威：距离、路名直接照抄，
     * 转向优先用箭头 ImageView 的 contentDescription。
     * fresh=false 表示最近 5 秒没收到事件（导航没开 / 无障碍没启用 / 没在引导）。
     */
    @JavascriptInterface
    public String getNavUI() {
        boolean fresh = SrA11yService.fresh(5000);
        return "{\"ok\":true"
                + ",\"connected\":" + (SrA11yService.connected ? 1 : 0)
                + ",\"enabled\":" + (SrA11yService.isEnabled(ctx) ? 1 : 0)
                + ",\"fresh\":" + (fresh ? 1 : 0)
                + ",\"dist\":" + SrA11yService.turnDist
                + ",\"distText\":\"" + esc(SrA11yService.turnDistText) + "\""
                + ",\"unit\":\"" + esc(SrA11yService.turnUnit) + "\""
                + ",\"road\":\"" + esc(SrA11yService.roadName) + "\""
                + ",\"curRoad\":\"" + esc(SrA11yService.curRoad) + "\""
                + ",\"nextDist\":" + SrA11yService.nextDist
                + ",\"nextText\":\"" + esc(SrA11yService.nextDistText) + "\""
                + ",\"turnDesc\":\"" + esc(SrA11yService.turnDesc) + "\""
                + ",\"nextDesc\":\"" + esc(SrA11yService.nextTurnDesc) + "\""
                + ",\"events\":" + SrA11yService.events
                + "}";
    }

    /**
     * 把本 App 的无障碍服务追加到系统列表里（保留已有的，不覆盖）。
     * 车机上没有可跳转的无障碍设置页，所以只能走本地 adb 的 settings put。
     * 返回一行结果，界面直接显示。
     */
    @JavascriptInterface
    public void ensureA11y() {
        run("a11y");
    }

    /**
     * 车机性能采样（左上角实时数据用）：CPU 使用率（需两次调用差值）、内存、SoC 温度、负载。
     * 每次调用读 /proc/stat（与上次比）、/proc/meminfo、thermal_zone 的 temp、/proc/loadavg。
     */
    private static long lastCpuTot = 0, lastCpuIdle = 0;

    private static volatile String perfCache = "{\"cpu\":-1,\"memUsed\":0,\"memTotal\":0,\"temp\":-1,\"load\":\"-1\"}";
    private static volatile long perfAt = 0;
    private static volatile boolean perfBusy = false;

    /** 给页面：立即返回上次采样缓存，采样在后台线程做（不在 JS 线程读 sysfs，避免每 2s 一卡） */
    @JavascriptInterface
    public String getPerf() {
        if (!perfBusy && System.currentTimeMillis() - perfAt > 1500) {
            perfBusy = true;
            try {
                new Thread(new Runnable() {
                    @Override public void run() {
                        try { perfCache = perfSample(); } catch (Throwable t) { }
                        perfAt = System.currentTimeMillis();
                        perfBusy = false;
                    }
                }, "sr-perf").start();
            } catch (Throwable t) { perfBusy = false; }
        }
        return perfCache;
    }

    private static String perfSample() {
        long cpu = -1, memUsed = 0, memTotal = 0, temp = -1;
        String load = "-1";
        try {
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader("/proc/stat"));
            String ln = br.readLine(); br.close();
            if (ln != null) {
                String[] p = ln.trim().split("\\s+");
                long tot = 0, idle = 0;
                for (int i = 1; i < p.length; i++) {
                    long v = 0;
                    try { v = Long.parseLong(p[i]); } catch (Exception e) { }
                    tot += v;
                    if (i == 4 || i == 5) idle += v;      // idle + iowait
                }
                if (lastCpuTot > 0 && tot > lastCpuTot) {
                    long dt = tot - lastCpuTot, di = idle - lastCpuIdle;
                    cpu = Math.round(100.0 * (dt - di) / dt);
                    if (cpu < 0) cpu = 0;
                    if (cpu > 100) cpu = 100;
                }
                lastCpuTot = tot; lastCpuIdle = idle;
            }
        } catch (Throwable t) { }
        try {
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader("/proc/meminfo"));
            String s;
            while ((s = br.readLine()) != null) {
                if (s.startsWith("MemTotal:")) memTotal = parseKb(s);
                else if (s.startsWith("MemAvailable:")) memUsed = parseKb(s);
            }
            br.close();
            memUsed = memTotal > memUsed ? (memTotal - memUsed) : 0;   // 已用 = 总 - 可用（kB）
        } catch (Throwable t) { }
        try {
            java.io.File[] zs = new java.io.File("/sys/class/thermal").listFiles();
            if (zs != null) {
                for (java.io.File z : zs) {
                    if (z.getName().indexOf("thermal_zone") != 0) continue;
                    long v = readLong(new java.io.File(z, "temp"), -1);
                    if (v > 5000 && v < 120000) {              // 5~120℃（毫度）
                        long c = Math.round(v / 1000.0);
                        if (c > temp) temp = c;
                    }
                }
            }
        } catch (Throwable t) { }
        try {
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader("/proc/loadavg"));
            String ln = br.readLine(); br.close();
            if (ln != null) {
                load = String.format(java.util.Locale.US, "%.2f",
                        Double.parseDouble(ln.trim().split("\\s+")[0]));
            }
        } catch (Throwable t) { }
        return "{\"cpu\":" + cpu + ",\"memUsed\":" + memUsed + ",\"memTotal\":" + memTotal
                + ",\"temp\":" + temp + ",\"load\":" + load + "}";
    }

    private static long parseKb(String line) {
        try {
            String[] p = line.trim().split("\\s+");
            return Long.parseLong(p[1]);
        } catch (Throwable t) { return 0; }
    }

    private static long readLong(java.io.File f, long def) {
        try {
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f));
            String s = br.readLine(); br.close();
            return Long.parseLong(s.trim());
        } catch (Throwable t) { return def; }
    }

    /** 车机 GPS 经纬度（天气用），返回 JSON：ok=1 时带 lat/lon/acc/provider/ageMs */
    @JavascriptInterface
    public String getLocation() {
        return LocationSource.json();
    }

    private String locGrantJs() {
        return "window.__SRDeploy&&window.__SRDeploy.onLocGrant&&window.__SRDeploy.onLocGrant(";
    }

    /** 天气模块拉定位失败时，手动触发一次权限自授权 + 重注册 */
    @JavascriptInterface
    public void refreshLocation() {
        LocationSource.init(ctx);
        LocationSource.grantAsync(new Runnable() {
            @Override public void run() {
                js(locGrantJs() + quote(LocationSource.json()) + ")");
            }
        });
        new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(1500); } catch (Throwable ignored) {}
                LocationSource.keepAlive();
                js(locGrantJs() + quote(LocationSource.json()) + ")");
            }
        }, "sr-loc-refresh").start();
    }

    /**
     * 手动重新授权定位权限（本车必须走本地 adb：appops + pm grant）。
     * 结果通过 window.__SRDeploy.onLocGrant 回推到设置面板诊断区。
     */
    @JavascriptInterface
    public void grantLocation() {
        LocationSource.init(ctx);
        LocationSource.grantAsync(new Runnable() {
            @Override public void run() {
                js(locGrantJs() + quote(LocationSource.json()) + ")");
            }
        });
    }

    /** 歌词框的控制按钮：prev / next / toggle（播放暂停） */
    @JavascriptInterface
    public boolean lyricControl(String what) {
        return LyricSource.control(what);
    }

    @JavascriptInterface
    public void saveConfig(String host, int port, String user, String pass) {
        prefs().edit()
                .putString("host", host)
                .putInt("port", port)
                .putString("user", user)
                .putString("pass", pass)
                .apply();
    }

    @JavascriptInterface
    public void deploy() {
        run("deploy");
    }

    /** 数据通道切换：0=AUTO（PASV 优先）/ 1=强制 PASV / 2=强制 PORT */
    @JavascriptInterface
    public void saveMode(int mode) {
        prefs().edit().putInt("mode", mode).apply();
    }

    @JavascriptInterface
    public void restore() {
        run("restore");
    }

    @JavascriptInterface
    public void status() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String txt;
                try {
                    SrDeployer d = new SrDeployer(ctx);
                    txt = d.status(host(), port(), user(), pass(), mode());
                } catch (Throwable t) {
                    txt = "检测失败｜" + t;
                }
                final String s = txt;
                js("window.__SRDeploy&&window.__SRDeploy.onStatus(" + quote(s) + ")");
            }
        }, "sr-status").start();
    }

    /**
     * 把本 App 的无障碍服务**追加**进系统列表（不覆盖已有的）。
     *
     * 车机上没有可跳转的无障碍设置页（仪表助手那边也是这个结论），只能走本地 adb 的
     * settings put —— 而我们的 App 已经有本地 adb 通道，所以用户不用做任何手动操作。
     * 追加而不是覆盖：列表里原本有语音助手（com.xiaopeng.carspeechservice），
     * 覆盖掉它会把人家的语音唤醒弄坏。
     */
    private void enableA11y() {
        final String svc = ctx.getPackageName() + "/" + SrA11yService.class.getName();
        try {
            String cur = AdbShell.exec(ctx, "settings get secure enabled_accessibility_services", 6000);
            cur = (cur == null) ? "" : cur.trim();
            if (cur.isEmpty() || "null".equals(cur)) {
                // 读不到（adb 没连上）就别瞎写，免得把系统列表清空
                js("window.__SRDeploy&&window.__SRDeploy.onLog("
                        + quote("读不到无障碍服务列表（adb 未授权？），请先授权 adb") + ")");
                js("window.__SRDeploy&&window.__SRDeploy.onDone({\"ok\":false,"
                        + "\"summary\":" + quote("无障碍未启用：adb 不可用") + ",\"needReboot\":false})");
                return;
            }
            if (cur.contains(svc)) {
                js("window.__SRDeploy&&window.__SRDeploy.onLog(" + quote("无障碍已在启用列表中，无需改动") + ")");
            } else {
                String next = cur + ":" + svc;
                String r = AdbShell.exec(ctx,
                        "settings put secure enabled_accessibility_services " + next, 6000);
                AdbShell.exec(ctx, "settings put secure accessibility_enabled 1", 6000);
                js("window.__SRDeploy&&window.__SRDeploy.onLog("
                        + quote("已追加无障碍服务" + (r == null ? "" : "")) + ")");
            }
            // 回读确认
            String now = AdbShell.exec(ctx, "settings get secure enabled_accessibility_services", 6000);
            boolean ok = now != null && now.contains(svc);
            js("window.__SRDeploy&&window.__SRDeploy.onLog(" + quote("当前列表：" + (now == null ? "?" : now.trim())) + ")");
            js("window.__SRDeploy&&window.__SRDeploy.onDone({\"ok\":" + ok
                    + ",\"summary\":" + quote(ok ? "无障碍已启用（导航文字可读）" : "无障碍启用失败")
                    + ",\"needReboot\":false})");
        } catch (Throwable t) {
            js("window.__SRDeploy&&window.__SRDeploy.onLog(" + quote("启用无障碍异常：" + t) + ")");
        }
    }

    private void run(final String what) {
        if ("a11y".equals(what)) {
            new Thread(new Runnable() {
                @Override
                public void run() { enableA11y(); }
            }, "sr-a11y").start();
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                SrDeployer d = new SrDeployer(ctx);
                SrDeployer.Sink sink = new SrDeployer.Sink() {
                    @Override
                    public void log(String line) {
                        js("window.__SRDeploy&&window.__SRDeploy.onLog(" + quote(line) + ")");
                    }
                };
                SrDeployer.Result r;
                try {
                    if ("deploy".equals(what)) {
                        r = d.deploy(host(), port(), user(), pass(), mode(), recvPort(), allowRc(), sink);
                    } else {
                        r = d.restore(host(), port(), user(), pass(), mode(), sink);
                    }
                } catch (Throwable t) {
                    r = null;
                    sink.log("异常：" + t);
                    js("window.__SRDeploy&&window.__SRDeploy.onDone({\"ok\":false,"
                            + "\"summary\":" + quote("异常：" + t) + ",\"needReboot\":false})");
                }
                // 部署成功就顺手拉起一次。以前部署完什么都不做：仪表端脚本落好了但不运行，
                // 用户看到的就是「30510 没有自动拉起」，还得自己去点「立即拉起」。
                if (r != null && r.ok && "deploy".equals(what)) {
                    try {
                        boolean sent = SrAutoStart.tryStart(ctx);
                        sink.log(sent ? "已通过 30510 自动下发拉起命令"
                                : "自动拉起未成功：30510 不可用，请点「立即拉起」重试");
                    } catch (Throwable t) {
                        sink.log("自动拉起异常：" + t);
                    }
                }
                if (r != null) {
                    js("window.__SRDeploy&&window.__SRDeploy.onDone({\"ok\":" + r.ok
                            + ",\"summary\":" + quote(r.summary)
                            + ",\"needReboot\":" + r.needReboot + "})");
                }
            }
        }, "sr-" + what).start();
    }

    private String host() {
        return prefs().getString("host", "172.20.1.40");
    }

    private int port() {
        return prefs().getInt("port", 2221);
    }

    private String user() {
        return prefs().getString("user", "root");
    }

    private String pass() {
        return prefs().getString("pass", "");
    }

    /** 开机后由车机侧拉起仪表端（默认开） */
    @JavascriptInterface
    public boolean getAutoStart() {
        return SrAutoStart.enabled(ctx);
    }

    @JavascriptInterface
    public void setAutoStart(boolean v) {
        SrAutoStart.setEnabled(ctx, v);
    }

    /** 立即通过 30510 拉起一次仪表端（部署/调试用） */
    @JavascriptInterface
    public void startDashboardNow() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean sent = SrAutoStart.tryStart(ctx);
                // 命令下发成功 ≠ 已经收到数据：srfwd 起来后要自检约 20 秒才开始推帧。
                // 这里额外等一小段时间看帧，把「已下发」和「已收到数据」分开显示。
                boolean live = sent && SrReceiverService.waitForFrames(12000);
                js("window.__SRDeploy&&window.__SRDeploy.onAutoStart(" + sent + "," + live + ")");
            }
        }, "sr-start-now").start();
    }

    /** 是否允许在 p7boot.sh 不存在时写 rc.local 兜底（默认关，避免碰系统分区） */
    private boolean allowRc() {
        return prefs().getBoolean("allowRc", false);
    }

    @JavascriptInterface
    public boolean getAllowRc() {
        return allowRc();
    }

    /**
     * 开启 rc.local 兜底前的二次确认。
     *
     * 写 rc.local 需要把系统分区临时挂成可写；写入被打断（掉电/进程被杀）就可能留下半行，
     * 开机执行到坏行会中断后续自启项，严重时仪表黑屏。这个开关必须让用户看清代价再开。
     */
    @JavascriptInterface
    public void askAllowRc() {
        if (!(ctx instanceof android.app.Activity)) return;
        final android.app.Activity act = (android.app.Activity) ctx;
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                new android.app.AlertDialog.Builder(act)
                        .setTitle("开启 rc.local 兜底？")
                        .setMessage("开启后，部署时会把开机自启写入 /etc/rc.d/rc.local，"
                                + "需要把系统分区临时挂载为可写。\n\n"
                                + "如果写入过程被打断（断电、进程被杀），可能留下半行脚本，"
                                + "导致仪表启动异常，严重时黑屏无法开机。\n\n"
                                + "只有在「仪表没装助手（无 p7boot.sh）」并且确实需要开机自启时才开启。"
                                + "已装仪表助手的车不需要这个开关。")
                        .setPositiveButton("我已了解，开启", new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int w) {
                                setAllowRc(true);
                                js("window.__SRDeploy&&window.__SRDeploy.onAllowRc(true)");
                            }
                        })
                        .setNegativeButton("取消", new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int w) {
                                js("window.__SRDeploy&&window.__SRDeploy.onAllowRc(false)");
                            }
                        })
                        .setCancelable(false)
                        .show();
            }
        });
    }

    @JavascriptInterface
    public void setAllowRc(boolean v) {
        prefs().edit().putBoolean("allowRc", v).commit();
    }

    /** 本地 adb 通道状态（用于面板显示；不会触发连接） */
    @JavascriptInterface
    public String adbState() {
        return AdbShell.state();
    }

    /**
     * 申请本地 adb 授权：首次会在车机屏幕弹「允许 USB 调试」，用户点允许后写入 adb_keys。
     * 私钥在本机生成，APK 里不带任何密钥。
     */
    @JavascriptInterface
    public void adbAuthorize() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = AdbShell.requestAuth(ctx, 120000);
                String msg = ok ? "已授权（本地 adb 已连接）" : "失败｜" + AdbShell.state();
                js("window.__SRDeploy&&window.__SRDeploy.onAdb(" + quote(msg) + ")");
            }
        }, "sr-adb-auth").start();
    }

    /** 重新授权：丢弃本机密钥，下次连接生成新钥匙并重新弹框 */
    @JavascriptInterface
    public void adbReset() {
        AdbShell.resetKey(ctx);
        js("window.__SRDeploy&&window.__SRDeploy.onAdb("
                + quote("已清除本地密钥，下次申请会重新弹框") + ")");
    }

    /** 车机实际监听端口，部署时下发给仪表（7000 被占则填 7001/7002） */
    private int recvPort() {
        return prefs().getInt("recvPort", 7000);
    }

    @JavascriptInterface
    public void saveRecvPort(int p) {
        prefs().edit().putInt("recvPort", p).apply();
    }

    /** 数据通道：0=AUTO（默认，PASV 优先）/ 1=强制 PASV / 2=强制 PORT */
    private int mode() {
        return prefs().getInt("mode", 0);
    }

    private void js(final String code) {
        web.post(new Runnable() {
            @Override
            public void run() {
                try {
                    web.evaluateJavascript(code, null);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static String quote(String s) {
        return "\"" + esc(s == null ? "" : s) + "\"";
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.toString();
    }
}
