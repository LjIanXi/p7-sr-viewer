package com.xiaopeng.chejisr;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 导航数据源：车机导航（com.xiaopeng.montecarlo）把导航状态写进 logcat，
 * 普通 App 读不到系统日志（logd 按 uid 过滤），必须走本地 adb shell —— 复用 AdbShell。
 *
 * 实测日志（2026-12-01 实车）：
 *   NAV_XUINavigationInfoUpload: updateNaviInfo data={"navi":{
 *     "curRouteName":"无名道路","segmentRemainDist":132,
 *     "nextManeuverID":2,"nextManeuverDist":48,
 *     "routeRemainDist":4119,"routeRemainTime":509,
 *     "routeRemainTimeStr":"上午01:07到", ...}}
 *   约 20 s 刷一次；读一次日志 ~0.7 s，2 s 轮询开销可忽略。
 *
 * 失效判定按用户要求：**没有引导数据就消失**。
 * 即 segmentRemainDist / nextManeuverID 拿不到时 guideFresh=false，前端淡出引导卡；
 * 里程卡同理（routeRemainDist/routeRemainTime 拿不到就淡出）。
 */
public final class NavSource {

    private static final String TAG = "SrNav";

    /** 车机导航进程：日志都是它打的 */
    private static final String NAV_PKG = "com.xiaopeng.montecarlo";

    /* 读法上有两个必须遵守的点：
       1) 不能加 -t：logcat 的 -t 是"先截原始日志流的最后 N 行，再套 tag 过滤"。
          车机日志量极大（几秒刷掉 3000 行），导航又约 60 秒才推一条，
          加 -t 3000 之后匹配行一条不剩 —— 现场表现就是卡片永远不出现。
       2) 要按 pid 过滤：`logcat -d -s TAG` 要扫完整个缓冲区，实测 1.94 s；
          `logcat -d --pid=<nav pid>` 只要 0.25 s（快 8 倍）。
          读取快了才敢把轮询压到 1 s，卡片的更新延迟才跟得上。
       pid 取不到（导航没启动/进程名变了）就退回按 tag 过滤的慢路径。 */
    private static final String CMD =
            "P=$(pidof " + NAV_PKG + "); P=${P%% *}; "
                    + "if [ -n \"$P\" ]; then "
                    + "/system/bin/logcat -v epoch -d --pid=$P -t 2500"
                    // 结束关键字必须和下面 handleLine 里判断的那几个**对齐**。
                    // onStopNavi 已移除：它是停车场辅助的日志，用户点"开始导航"时也会打，
                    // 会把刚拉起来的数据清掉。改用 exitNavi / isByUser: true / updateNaviStop。
                    + " | /system/bin/grep -E 'updateNaviInfo data=|updateNaviStop|exitNavi|byUser: true"
                    + "|link left distance|playTTS:|onUpdateTurnIcon'"
                    + " | /system/bin/tail -n 20; "
                    + "else "
                    + "/system/bin/logcat -v epoch -d -s NAV_XUINavigationInfoUpload NAV_BaseGuidePanel"
                    + " | /system/bin/tail -n 60; "
                    + "fi";

    /** 常驻流式读用：**不带 -d**，先吐完历史缓冲，然后一直跟着新行输出 */
    /* 流式读也必须带 --pid：不带的话 logcat 输出的是**整个系统**的日志，
       三个 tag 的过滤在管道里做，量一大就积压，实时行反而更晚到（用户反馈"更慢了"就是这个）。
       加上 pid 只读导航进程，量级小一个数量级。导航重启（pid 变）会让流自然结束，重连即可。 */
    private static final String STREAM_CMD =
            "P=$(pidof " + NAV_PKG + "); P=${P%% *}; "
                    + "if [ -n \"$P\" ]; then "
                    + "exec /system/bin/logcat -v epoch --pid=$P"
                    + " -s NAV_BaseNaviSceneView NAV_XUINavigationInfoUpload NAV_GuideManager; "
                    + "else "
                    + "exec /system/bin/logcat -v epoch"
                    + " -s NAV_BaseNaviSceneView NAV_XUINavigationInfoUpload NAV_GuideManager; "
                    + "fi";

    /** 引导卡（上卡） */
    public static volatile int maneuverId = -1;
    public static volatile int segmentM = -1;
    public static volatile int nextManeuverM = -1;
    public static volatile String road = "";
    /** 里程卡（下卡） */
    public static volatile int routeM = -1;
    public static volatile int routeSec = -1;
    public static volatile String arrive = "";
    public static volatile long at = 0;
    /** 最近一次读到「有引导数据」的时刻 */
    private static volatile long guideAt = 0;

    private static Thread thread;

    private NavSource() {
    }

    /** 只在应用启动时调一次；重复调用无副作用 */
    public static synchronized void start(final Context ctx) {
        if (thread != null) return;
        final Context app = ctx.getApplicationContext();
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                // 轮询模式。流式（streamLoop）留在这儿备用，但默认不用：
                // 实测流式在这台车上并不比"短间隔轮询"更快，反而因为常驻进程 + pty 缓冲
                // 容易积压，实时行到得更晚。
                while (true) {
                    try {
                        poll(app);
                    } catch (Throwable ignored) {
                    }
                    try {
                        // 200 ms 间隔（单次读取约 0.28 s，实际周期 ≈ 0.5 s）
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "sr-nav");
        thread.setDaemon(true);
        thread.start();
    }

    /** 常驻读日志：日志一落盘就处理，没有轮询间隔带来的那截延迟 */
    private static void streamLoop(AdbClient cl) {
        AdbClient.ShellStream st;
        try {
            st = cl.openShell(STREAM_CMD);
        } catch (Throwable t) {
            Log.w(TAG, "openShell 失败: " + t);
            return;
        }
        while (true) {
            String line;
            try {
                line = st.readLine(30000);
            } catch (Throwable t) {
                return;
            }
            if (line == null) {
                // 读超时 ≠ 断线：车停着时导航可能一分多钟才打一行
                if (cl.isConnected()) continue;
                return;
            }
            try { handleLine(line); } catch (Throwable ignored) { }
        }
    }

    /* 有效期：车机导航实测约 60 秒才推一条 updateNaviInfo，原来取 45 秒比推送间隔还短，
       于是每分钟都有十几秒被判"数据过期"，卡片周期性闪没。放宽到 3 分钟，
       真正的结束由 updateNaviStop 走 clear() 处理，不依赖超时。 */
    private static final long HOLD_MS = 90000;

    /** 引导数据是否有效：拿到过、且没有明确结束 */
    /** 是否已经开始引导（收到"准备出发"播报）。箭头卡的唯一启动信号。 */
    private static volatile boolean guideArmed = false;

    public static boolean guideFresh() {
        // 箭头卡：**只听"准备出发"这一句**，其余数据类判据全部去掉（用户明确要求）。
        // 结束则完全跟随里程卡（routeFresh），两卡同进同出。
        return guideArmed && routeFresh();
    }

    public static boolean routeFresh() {
        return at > 0 && System.currentTimeMillis() - at < HOLD_MS
                && routeM >= 0 && routeSec >= 0;
    }

    /** 取导航 pid（60 s 才重查一次，失效时立刻重查） */
    private static int ensurePid(Context ctx) {
        long now = System.currentTimeMillis();
        if (navPid > 0 && now - navPidAt < 60000) return navPid;
        String s = AdbShell.exec(ctx, "pidof " + NAV_PKG, 3000);
        if (s != null) {
            s = s.trim();
            int sp = s.indexOf(' ');
            if (sp > 0) s = s.substring(0, sp);
            try {
                navPid = Integer.parseInt(s);
                navPidAt = now;
            } catch (Exception e) {
                navPid = -1;
            }
        }
        return navPid;
    }

    /** 轮询读取：pid 命中缓存时单次只要 logcat 的 ~0.23 s */
    public static void poll(Context ctx) {
        int pid = ensurePid(ctx);
        if (pid <= 0) {
            // 导航进程都没了（退出导航/被杀）：立刻清空，不能等超时慢慢过期。
            // 用户反馈的"退出导航后数据一直不灭"就是这里——以前直接 return，字段停在旧值。
            clear();
            return;
        }
        /* ⚠ 窗口必须够大：这段日志实测 **155 行/秒**（导航开着时疯狂刷屏），
           原来 -t 400 只覆盖 2.6 秒。exitNavi 是一次性事件，轮询时刻一旦错过
           那两三秒就永远读不到 —— 表现就是"退出了卡片还挂着，要等 90 秒超时"。
           -t 2500 ≈ 16 秒，足够容忍偶发的慢轮询。grep 在设备端做，只回 20 行，传输量不变。 */
        String out = AdbShell.exec(ctx,
                "/system/bin/logcat -v epoch -d --pid=" + pid + " -t 2500"
                        + " | /system/bin/grep -E 'updateNaviInfo data=|updateNaviStop"
                        + "|link left distance|playTTS:|onUpdateTurnIcon|exitNavi|byUser: true'"
                        + " | /system/bin/tail -n 20", 6000);
        if (out == null) return;
        if (out.length() == 0) { navPid = -1; return; }   // 可能导航重启了，下次重查 pid
        for (String ln : out.split("\n")) {
            try { handleLine(ln); } catch (Throwable ignored) { }
        }
    }

    /** 最近一次"实时行"的时刻，用来避免 60 s 的旧广播覆盖掉 3 s 的新值 */
    private static volatile long lastLiveAt = 0;
    /** 最近一次的播报原文（诊断用） */
    public static volatile String lastTts = "";
    /**
     * 最近一次转向图标资源名，例如 vector_ic_xlarge_normal_ic_sou8。
     * onUpdateTurnIcon 是**实时**的（实测比 60 s 广播早 24 秒），
     * 但导航没给箭头 ImageView 设 contentDescription，无障碍也读不到语义，
     * 所以只能靠这个名字 + 一张自学习的映射表来判转向（表在前端）。
     */
    public static volatile String lastResName = "";
    /** 当前转向是从哪来的：tts=语音播报 / cast=60s 广播。前端靠它决定能不能当"标签"去学习图标名 */
    public static volatile String maneuverSrc = "";
    private static volatile long lastResNameAt = 0;
    /** 最近一次收到播报的时刻：播报比广播准，5 分钟内不让广播把箭头改回去 */
    private static volatile long lastTtsAt = 0;
    /** 缓存导航进程 pid：pidof 每次要 ~0.1 s，而 pid 只在导航重启时才变 */
    private static volatile int navPid = -1;
    private static volatile long navPidAt = 0;

    /* 播报文本 → maneuverId，取值与车机 nextManeuverID 同一套：
       0=直行 1=左转 2=右转 3=掉头（2、3 已由实车确认；0、1 按此规律推得）。
       一句话里可能同时出现两个动作（"掉头,随后六十米右转"），取**最先出现**的那个，
       那才是当前要执行的。 */
    private static Integer ttsManeuver(String txt) {
        if (txt == null) return null;
        /* 关键词表。原来只认"左转/右转/掉头/直行"四个词，实测大量播报根本不出现这几种说法，
           于是一条都匹配不上、箭头就停在上一个路口的值不动 —— 这才是"箭头不准"的根因。
           真实播报样本（01:50~01:52 一段路）：
             右转,随后六十米右转
             五十米后向右前方行驶
             前方向右前方行驶,不上坡
             四百米后掉头
             请走左侧车道,即将掉头,随后立即左转
             沿当前道路继续行驶二点二公里,当前道路限速六十
             您已偏航,已重新规划路线
           规则两条：
           1) 取**最先出现**的转向词（"掉头,随后立即左转"要取掉头）；
           2) "请走左侧车道"是**车道提示**不是转向，不能算 —— 所以不给"左侧/右侧"单独建词条，
              只认"左前方/右前方"这种带"前方"的表述。 */
        final String[][] KEYS = {
                {"掉头", "3"},
                {"左前方", "5"},
                {"右前方", "6"},
                {"靠左", "5"},
                {"靠右", "6"},
                {"左转", "1"},
                {"右转", "2"},
                {"直行", "0"},
                {"继续行驶", "0"},
                {"沿当前道路", "0"},
        };
        int best = -1, id = -1;
        for (String[] kv : KEYS) {
            int p = txt.indexOf(kv[0]);
            if (p >= 0 && (best < 0 || p < best)) {
                best = p;
                id = Integer.parseInt(kv[1]);
            }
        }
        return id < 0 ? null : Integer.valueOf(id);
    }

    /** 已处理过的最后一条日志的时间戳（epoch 秒）。
     *  轮询窗口从 2.6 秒放大到 16 秒后，每次都会**重复读到**十几秒前的老行，
     *  不做去重就会用旧值覆盖新值（距离从 30 m 跳回 90 m、路名退回上一段）。
     *  logcat -v epoch 每行以 "1701530112.345" 开头，单调递增，直接比大小。 */
    private static volatile double lastLineTs = 0;
    /** 上一次上报的卡片状态，只在翻转时打日志 */
    private static volatile boolean lastGuide = false, lastRoute = false;

    /** 逐行处理。流式与轮询共用；按时间顺序处理，后到的自然覆盖先到的。 */
    private static void handleLine(String line) {
        if (line == null || line.isEmpty()) return;
        /* 时间戳去重。⚠ logcat -v epoch 的行首是**带前导空格右对齐**的：
                 "         1796224959.513  4858  6689 W TAG: msg"
           之前直接 line.indexOf(' ') 拿到 0，判断永远不成立，去重等于没写 ——
           16 秒窗口里那条 exitNavi 每轮都被重新处理一次，卡片就反复灭/亮。
           所以先跳过前导空白再取第一个空格。 */
        int p0 = 0;
        while (p0 < line.length() && (line.charAt(p0) == ' ' || line.charAt(p0) == '\t')) p0++;
        int cut = line.indexOf(' ', p0);
        if (cut - p0 >= 10) {                       // epoch 秒是 10 位
            double ts = -1;
            try { ts = Double.parseDouble(line.substring(p0, cut)); } catch (Throwable ignored) { }
            if (ts > 0) {
                if (ts <= lastLineTs) return;       // 老行，跳过
                lastLineTs = ts;
            }
        }
        /* 退出引导的判据（2026-12-02 抓了 5 次完整「开→关」循环定型）：
             23:08:50.168 exitNavi ---------                        ← ScenePanelBtnLayout
             23:08:50.168 >>>> stopNavi, isByUser: true             ← GuideManager，唯一可靠的"用户主动退出"
             23:08:50.182 updateNaviStop data={"msgType":0,...}
           三条同时出现，任一条都够。
           **不能再用 `onStopNavi`**：那是 NAV_RecommendParkingHelper 的日志，
           用户**点开始导航时**也会打（23:08:41.074 就打了），会把刚拉起来的数据立刻清掉 ——
           这就是"拉起识别不准"的来源。
           同理 `>>>> startNavi` 也不能当"导航已开始"用：退出后回巡航模式时它还会再打一次。 */
        if (line.contains("exitNavi") || line.contains("isByUser: true")
                || line.contains("updateNaviStop")) {
            String why = line.contains("exitNavi") ? "exitNavi"
                    : (line.contains("updateNaviStop") ? "updateNaviStop" : "isByUser:true");
            Log.i(TAG, "结束引导[" + why + "] seg=" + segmentM + " dist=" + routeM);
            clear();
            return;
        }

        long now = System.currentTimeMillis();

        // 实时行（导航 UI 自己刷新用的，行驶中约 3 s 一条）：
        //   updateInfo: link left distance 84 ,mCurRouteName:无名道路 ,...,total distance: 16968.0
        if (line.contains("link left distance")) {
            int p1 = line.indexOf("link left distance ");
            if (p1 >= 0) {
                int v = leadingInt(line.substring(p1 + 19));
                if (v >= 0 && v < 100000) { segmentM = v; lastLiveAt = now; }
            }
            int p2 = line.indexOf("mCurRouteName:");
            if (p2 >= 0) {
                int e2 = line.indexOf(" ,mNaviInfo", p2);
                if (e2 > p2) {
                    String nm = line.substring(p2 + 14, e2).trim();
                    if (nm.length() > 0) road = nm;
                }
            }
            int p3 = line.indexOf("total distance:");
            if (p3 >= 0) {
                int td = leadingInt(line.substring(p3 + 15).trim());
                if (td >= 0 && td < 2000000) { routeM = td; at = now; }
            }
            if (segmentM >= 0) guideAt = now;
            return;
        }

        // 转向图标的实时事件：每次换图标都会打一行
        //   Maneuver>>>> onUpdateTurnIcon resId:2131233015,  resName:vector_ic_xlarge_normal_ic_sou8
        // 只有资源名、没有语义，映射表由前端用播报名当标签自学习（见 sr_live.html 的 resMap）。
        if (line.contains("onUpdateTurnIcon")) {
            int p = line.indexOf("resName:");
            if (p >= 0) {
                String rn = line.substring(p + 8).trim();
                int sp = rn.indexOf(' ');
                if (sp > 0) rn = rn.substring(0, sp);
                if (rn.length() > 0 && !rn.equals(lastResName)) {
                    lastResName = rn;
                    lastResNameAt = now;
                }
            }
            return;
        }

        // 转向的实时来源：导航自己的语音播报文本
        //   NAV_GuideManager: ===>playTTS:-----------onPlayTTS:前方左转,新路线慢一分钟
        //   XpTts_Service: speak 掉头,随后六十米右转
        // nextManeuverID 只在 60 s 的 updateNaviInfo 里，换路口时明显滞后
        // （用户看到"导航已左转、卡片还是右转"），而播报文字说的就是"下一个动作"，
        // 和导航界面显示的完全一致，且随路口立刻更新。
        if (line.contains("playTTS:")) {
            int p = line.indexOf("playTTS:");
            if (p >= 0) {
                String txt = line.substring(p);
                Integer id = ttsManeuver(txt);
                /* 箭头卡的启动信号：只有真的开始引导才亮卡。
                   以前靠 updateNaviInfo 一来就 guide=true，用户还在选路线的界面里
                   （导航已经把候选路线的数据推过来了）箭头卡就提前冒出来了。
                   判据两条，都只可能出现在"已经开始引导"之后：
                     1) 播报"准备出发"（高德的开始引导提示）
                     2) 第一条转向播报（"前方左转"这类）—— 选路线阶段不会有，
                        留它兜底是为了防止某些导航设置/静音下听不到"准备出发"导致卡永不出现
                   退出时 clear() 解除。 */
                if (!guideArmed) {
                    if (txt.contains("准备出发")) {
                        guideArmed = true;
                        Log.i(TAG, "箭头引导启动（播报：准备出发）");
                    } else if (id != null) {
                        guideArmed = true;
                        Log.i(TAG, "箭头引导启动（首条转向播报：" + txt + "）");
                    }
                }
                if (id != null) {
                    maneuverId = id; lastTts = txt; lastTtsAt = now; maneuverSrc = "tts";
                    // 每一条命中的转向播报都留痕：路测时把它和导航界面箭头对着看，
                    // 就知道是"词表漏了"还是"播报本身没说方向"。低频（每路口一条）。
                    Log.i(TAG, "转向播报[" + id + "] " + txt);
                }
            }
            return;
        }

        int i = line.indexOf("updateNaviInfo data=");
        if (i < 0) return;
        String json = line.substring(i + "updateNaviInfo data=".length()).trim();
        int j = json.indexOf("{");
        if (j < 0) return;
        json = json.substring(j);
        try {
            JSONObject root = new JSONObject(json);
            JSONObject navi = root.optJSONObject("navi");
            if (navi == null) return;

            // 每个字段"有才写"：以前是整体覆盖，某条缺 nextManeuverID 就会把好值抹成 -1，
            // 引导卡随即消失，要等下一次推送（约 60 s）才回来。
            int v = navi.optInt("segmentRemainDist", -1);
            if (v >= 0 && v < 100000 && now - lastLiveAt > 10000) segmentM = v;
            /* 转向**只认语音播报**，这条广播里的 nextManeuverID 完全不参与。
               理由（都是实车对照出来的）：
                 1) 它 60 秒才推一次，换路口时严重滞后；
                 2) 会混进状态码 —— 偏航重算时推 id=15，当转向用会让箭头乱跳；
                 3) 即使过滤到 0~6，仍会和播报打架：播报说"掉头"，它可能还是上一个路口的 2，
                    两个源抢同一个字段，箭头就会来回弹（用户看到的"箭头跳"就是这个）。
               播报的覆盖率和准确率已在 13 分钟标定里逐条验证过，所以直接单源。
               代价：导航静音时没有新播报，箭头会停在最后一个播报值 —— 比乱跳好。 */
            v = navi.optInt("nextManeuverDist", -1);
            if (v >= 0 && v < 100000) nextManeuverM = v;
            String s = navi.optString("curRouteName", "");
            if (s != null && !s.isEmpty()) road = s;

            boolean gotRoute = false;
            v = navi.optInt("routeRemainDist", -1);
            if (v >= 0 && v < 2000000 && now - lastLiveAt > 10000) { routeM = v; gotRoute = true; }
            v = navi.optInt("routeRemainTime", -1);
            if (v >= 0 && v < 86400) {
                routeSec = v;
                gotRoute = true;
                // 到达时刻由剩余秒数推算：比解析 routeRemainTimeStr（中文"上午/下午"）
                // 稳得多，且永远和剩余时间同步
                arrive = hhmm(System.currentTimeMillis() + v * 1000L);
            }
            s = navi.optString("routeRemainTimeStr", "");
            if (s != null && !s.isEmpty()) {
                String hm = extractHM(s);
                if (hm.length() > 0) arrive = hm;
            }
            if (gotRoute) at = now;
            if (segmentM >= 0) guideAt = now;
        } catch (Throwable ignored) {
        }
    }

    /** 毫秒时间戳 → "HH:mm"（单线程调用，复用同一个 formatter） */
    private static final java.text.SimpleDateFormat HHMM =
            new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA);

    private static String hhmm(long ms) {
        return HHMM.format(new java.util.Date(ms));
    }

    /** 取字符串开头的连续数字（"84 ,mCur..." → 84；"16968.0" → 16968），没有则 -1 */
    private static int leadingInt(String s) {
        if (s == null) return -1;
        int n = 0, i = 0;
        // 限制的是"位数"(i<9)，不是"数值 < 9"。原来写成 n<9 的话，
        // 读到一半 n 到 9 就停了："91" 只剩 9、"16968" 只剩 1 → 里程卡显示 0.0 公里。
        while (i < s.length() && i < 9 && Character.isDigit(s.charAt(i))) {
            n = n * 10 + (s.charAt(i) - '0');
            i++;
        }
        return i == 0 ? -1 : n;
    }

    /** "上午01:07到" / "下午3:40" → "01:07" / "15:40"（简化：只取 HH:MM） */
    private static String extractHM(String s) {
        Matcher m = Pattern.compile("(\\d{1,2}):(\\d{2})").matcher(s);
        if (!m.find()) return "";
        int h, mi;
        try {
            h = Integer.parseInt(m.group(1));
            mi = Integer.parseInt(m.group(2));
        } catch (NumberFormatException e) {
            return "";
        }
        if (s.contains("下午") && h < 12) h += 12;
        return String.format(java.util.Locale.ROOT, "%02d:%02d", h, mi);
    }

    public static void clear() {
        guideAt = 0;
        at = 0;
        guideArmed = false;       // 退出后必须重新听到"准备出发"才再亮箭头卡
        maneuverId = -1;
        segmentM = -1;
        nextManeuverM = -1;
        road = "";
        routeM = -1;
        routeSec = -1;
        arrive = "";
    }

    /** 给 WebView 的 JSON */
    public static String json() {
        // guideFresh() 内部已经是 "已 armed（听到准备出发） && 里程卡有效"，
        // 两卡同进同出，所以这里不再额外与一次 route。
        boolean g = guideFresh();
        boolean r = routeFresh();
        // 只在卡片状态翻转时打一行：排查"拉起/关闭时机不对"时，凭这行能对齐到毫秒
        if (g != lastGuide || r != lastRoute) {
            Log.i(TAG, "卡片 guide=" + g + " route=" + r + " armed=" + guideArmed
                    + " seg=" + segmentM + " dist=" + routeM + " time=" + routeSec);
            lastGuide = g; lastRoute = r;
        }
        return "{\"ok\":" + (g || r)
                + ",\"turnIcon\":\"" + esc(lastTts) + "\""
                + ",\"resName\":\"" + esc(lastResName) + "\""
                + ",\"resAge\":" + (lastResNameAt > 0 ? (System.currentTimeMillis() - lastResNameAt) : -1)
                + ",\"manSrc\":\"" + esc(maneuverSrc) + "\""
                + ",\"guide\":" + g
                + ",\"armed\":" + guideArmed
                + ",\"route\":" + r
                + ",\"maneuver\":" + (g ? maneuverId : -1)
                + ",\"segment\":" + (g ? segmentM : -1)
                + ",\"nextManeuverDist\":" + (g ? nextManeuverM : -1)
                + ",\"road\":\"" + esc(g ? road : "") + "\""
                + ",\"dist\":" + (r ? routeM : -1)
                + ",\"time\":" + (r ? routeSec : -1)
                + ",\"arrive\":\"" + esc(r ? arrive : "") + "\""
                + "}";
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "/").replace("\"", "'").replace("\n", " ");
    }
}
