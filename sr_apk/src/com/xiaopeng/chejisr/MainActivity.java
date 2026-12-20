package com.xiaopeng.chejisr;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * SR 渲染测试壳：全屏 WebView 加载 assets 内的 three.js 场景，
 * 通过虚拟源 https://appassets.androidplatform.net 提供 assets，
 * 使 ES module / importmap 等能力在 WebView 里按同源正常加载。
 *
 * 启动参数（可选）：
 *   adb shell am start -n com.xiaopeng.chejisr/.MainActivity --ei stress 30
 *   adb shell am start -n com.xiaopeng.chejisr/.MainActivity --es env night
 */
public class MainActivity extends Activity {

    private static final String ORIGIN = "https://appassets.androidplatform.net";
    private WebView web;
    private ScreenBridge screenBridge;

    private final Handler ui = new Handler(Looper.getMainLooper());
    // 接收端在 SrReceiverService 里，Activity 不再持有
    private volatile String pendingFrame;      // 页面未就绪时缓存最新一帧
    // 帧投递合并：待执行的投递最多一个（见 onFrame），避免主线程忙碌时队列堆积
    private final Object frameLock = new Object();
    private String queuedFrame;
    private boolean framePosted;
    private volatile String lastStatus;
    private volatile boolean pageReady;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        Intent it = getIntent();
        int stress = (it != null) ? it.getIntExtra("stress", 0) : 0;
        String env = (it != null) ? it.getStringExtra("env") : null;
        final String win = (it != null) ? it.getStringExtra("win") : null;

        StringBuilder q = new StringBuilder();
        if (stress > 0) {
            q.append("stress=").append(stress);
        }
        if (env != null && env.length() > 0) {
            if (q.length() > 0) {
                q.append('&');
            }
            q.append("env=").append(env);
        }
        String url = ORIGIN + "/assets/index.html" + ((q.length() > 0) ? ("?" + q) : "");

        web = new WebView(this);
        WebSettings st = web.getSettings();
        st.setJavaScriptEnabled(true);
        st.setDomStorageEnabled(true);
        st.setMediaPlaybackRequiresUserGesture(false);
        st.setAllowFileAccess(false);
        // 2K / 宽屏适配：按页面 viewport 的 device-width 布局（CSS 视口 = 屏幕宽度 / dpr），
        // 禁用双击缩放手势与系统字体缩放，避免车机上 HUD 被系统设置放大或页面被挤成 980px 虚拟视口。
        st.setUseWideViewPort(true);
        st.setLoadWithOverviewMode(true);
        st.setSupportZoom(false);
        st.setBuiltInZoomControls(false);
        st.setDisplayZoomControls(false);
        st.setTextZoom(100);
        st.setLayoutAlgorithm(WebSettings.LayoutAlgorithm.NORMAL);
        if (Build.VERSION.SDK_INT >= 26) {
            st.setSafeBrowsingEnabled(false);
        }

        web.setBackgroundColor(Color.BLACK);
        web.setWebViewClient(new WebViewClient() {
            /**
             * 渲染进程被系统回收或崩溃时，默认行为是把整个 WebView 变成白屏且不可恢复。
             * 这里返回 true 表示"我自己处理"：延迟重建 Activity，几秒后画面自动回来，
             * 不需要用户手动杀进程重开。
             */
            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                Log.w("sr-web", "renderer gone crash=" + (detail != null && detail.didCrash())
                        + " -> recreate in 300ms");
                pageReady = false;
                view.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            recreate();
                        } catch (Throwable t) {
                            Log.w("sr-web", "recreate failed: " + t);
                        }
                    }
                }, 300L);
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                String path = req.getUrl().getPath();
                if (path == null || !path.startsWith("/assets/")) {
                    return null;
                }
                String name = path.substring("/assets/".length());
                try {
                    InputStream in = getAssets().open(name);
                    WebResourceResponse r = new WebResourceResponse(mimeOf(name), "utf-8", in);
                    r.setStatusCodeAndReasonPhrase(200, "OK");
                    Map<String, String> h = new HashMap<String, String>();
                    h.put("Cache-Control", "no-store");
                    r.setResponseHeaders(h);
                    return r;
                } catch (IOException e) {
                    WebResourceResponse r = new WebResourceResponse("text/plain", "utf-8",
                            new ByteArrayInputStream(("404 " + name).getBytes()));
                    r.setStatusCodeAndReasonPhrase(404, "Not Found");
                    return r;
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                // 页面就绪后补发缓存的最新帧与状态
                if (pendingFrame != null) {
                    injectFrame(pendingFrame);
                    pendingFrame = null;
                }
                if (lastStatus != null) injectStatus(lastStatus);
                // 页面就绪后补推一次日夜模式（首帧页面自己也会同步读一次）
                pushTheme(getResources().getConfiguration());
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.i("sr-web", m.message() + " @" + m.lineNumber());
                return true;
            }
        });
        setContentView(web);
        // 第二层：窗口与区域绑定（照《小鹏车机三分屏适配技术文档》第 2 节）
        // 只做沉浸（状态栏透明 + 布局延展）；区域不做反射钉住，那个会被系统拦掉，
        // 1/3 屏靠的是 manifest 的 task.areas 声明（详见 applyImmersiveMode 上方注释）。
        applyImmersiveMode();
        // 仪表部署桥：页面设置面板通过 window.SRNative 调起部署/还原
        web.addJavascriptInterface(new SrNative(MainActivity.this, web), "SRNative");
        screenBridge = new ScreenBridge();
        web.addJavascriptInterface(screenBridge, "SRScreen");
        // 车机 GPS 定位（天气模块取经纬度；权限走本地 adb 自授权）
        try { LocationSource.init(MainActivity.this); } catch (Throwable ignored) {}
        // adb 验证用：am start --es win third  （或 full）
        if ("third".equals(win) || "full".equals(win)) {
            web.postDelayed(new Runnable() {
                @Override
                public void run() {
                    screenBridge.setWindowFraction(win);
                }
            }, 700L);
        }
        web.loadUrl(url);

        // 接收端由常驻 Service 持有（切后台/开机都在听 7000），Activity 只订阅。
        // 之前是 Activity 自己开 socket，一退出就没人监听，仪表连 7000 会被拒。
        SrReceiverService.ensureStarted(this);
        // 车机侧数据源（都不经过仪表端）：歌词走 MediaSession，盲区走 adb/CarProperty
        LyricSource.startPolling(this);
        BsdSource.start(this);
        LccSource.start(this);   // LCC 状态：CarProperty 没权限，走 adb dumpsys
        NavSource.start(this);   // 导航：adb shell 读车机 logcat，2 s 轮询
        // 车机多数是休眠唤醒，BOOT_COMPLETED 可能几天才来一次，只靠开机广播的话
        // 上车时仪表端往往没被拉起。放到 onResume 里做（首次启动也会走一遍），
        // 判据是"有没有在推帧"，不是"距上次尝试多久"（见 SrAutoStart.autoKick）。
        kickAutoStart(3000);
        SrReceiverService.setListener(new SrTcpReceiver.Sink() {
            @Override
            public void onFrame(final String json) {
                if (!pageReady) {          // 页面还没起来，先缓存最新一帧
                    pendingFrame = json;
                    return;
                }
                // 只保留最新一帧：主线程忙（分屏重排 / GC / GPU 抖动）时，
                // 每帧 post 一个 Runnable 会让队列越堆越长，每个还各自持有一份
                // JSON 字符串。这里改成"排队标记 + 覆盖式写槽"，
                // 待执行的投递最多一个，主线程跟上后直接取最新帧，中间帧丢掉。
                synchronized (frameLock) {
                    queuedFrame = json;
                    if (framePosted) return;
                    framePosted = true;
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        String f;
                        synchronized (frameLock) {
                            f = queuedFrame;
                            queuedFrame = null;
                            framePosted = false;
                        }
                        if (f != null) injectFrame(f);
                    }
                });
            }

            @Override
            public void onStatus(final String json) {
                if (!pageReady) {
                    lastStatus = json;
                    return;
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() { injectStatus(json); }
                });
            }
        });
    }

    private void injectFrame(String json) {
        if (web == null || json == null) return;
        web.evaluateJavascript("window.__SR&&window.__SR.ingest(" + json + ")", null);
    }

    /**
     * 延迟一小会儿后检查一次仪表端是否在推帧，没在推就下发拉起命令。
     * 延迟是为了让页面/服务先起来（立即拉会在开机时和 30510 抢时间）。
     */
    private void kickAutoStart(final long delayMs) {
        if (!SrAutoStart.enabled(this)) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try { Thread.sleep(delayMs); } catch (InterruptedException ignored) { return; }
                SrAutoStart.autoKick(MainActivity.this, "app");
            }
        }, "sr-autostart-app").start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 每次回到前台都看一眼：链路断了（比如仪表端被驻车休眠停掉）能自己恢复，
        // 不需要用户去设置页点「立即拉起」。
        kickAutoStart(2500);
    }

    private void injectStatus(String json) {
        if (web == null || json == null) return;
        web.evaluateJavascript("window.__SR_HW&&window.__SR_HW(" + json + ")", null);
    }

    /**
     * 把车机的日夜模式推给前端。
     *
     * 车机切日夜 = Configuration.uiMode 的 NIGHT 位变化。Activity 的 configChanges 里声明了
     * uiMode，所以不会重建，只会回调 onConfigurationChanged —— 在这里接力推给页面，
     * 页面再把 UI 主题（body.day）和 3D 场景光照（setEnv soft/night）一起切过去。
     *
     * 页面加载完成时（onPageFinished）也推一次：页面首帧用 SRScreen.getNightMode()
     * 同步读初值，这里补一次保证与系统一致（例如页面加载期间用户刚好切了日夜）。
     */
    private void pushTheme(Configuration c) {
        if (web == null) return;
        Configuration cfg = (c != null) ? c : getResources().getConfiguration();
        boolean night = (cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        final String mode = night ? "night" : "day";
        Log.i("sr-web", "uiMode -> " + mode + " (uiMode=" + Integer.toHexString(cfg.uiMode) + ")");
        web.evaluateJavascript("window.__SRTheme&&window.__SRTheme('" + mode + "')", null);
    }

    private static String mimeOf(String n) {
        String s = n.toLowerCase();
        if (s.endsWith(".html") || s.endsWith(".htm")) return "text/html";
        if (s.endsWith(".js") || s.endsWith(".mjs")) return "application/javascript";
        if (s.endsWith(".css")) return "text/css";
        if (s.endsWith(".json")) return "application/json";
        if (s.endsWith(".png")) return "image/png";
        if (s.endsWith(".jpg") || s.endsWith(".jpeg")) return "image/jpeg";
        if (s.endsWith(".svg")) return "image/svg+xml";
        if (s.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    /**
     * 窗口尺寸/方向变化（含拖到 1/3 副区域）。
     *
     * 实测：加上 task.areas 元数据后系统已经给出正确的 task（Rect 826×1080、area=secondary、
     * w917dp），但窗口内容不会跟着重排 —— WebView 的 innerWidth 停在 1600。
     * 这里用 forceRelayout 自己把窗口属性和 WebView 尺寸对齐（见方法注释）。
     * 不要用 recreate()：重建后窗口 surface 未建立，视口会变成 0×0，画面全空。
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        Log.i("sr-web", "cfg callback sw=" + (newConfig==null?-1:newConfig.screenWidthDp)
                + " sh=" + (newConfig==null?-1:newConfig.screenHeightDp)
                + " orient=" + (newConfig==null?-1:newConfig.orientation));
        // 车机切日夜（uiMode 的 NIGHT 位）也会走到这里：同步推给页面
        if (newConfig != null) pushTheme(newConfig);
        final WebView w = web;
        if (w == null) return;
        // 本固件在 freeform 分屏里只改 task bounds，不会自动重排窗口内容：
        // DecorView 可能已经是新尺寸，WebView 却还按旧尺寸布局（实测 innerWidth 停在 1600）。
        // recreate() 更糟 —— 重建后窗口 surface 未建立，视口直接变 0×0。
        // 因此这里自己动手：重新提交窗口属性 + 按 DecorView 实际尺寸 layout WebView。
        applyImmersiveMode();
        relayoutBurst(w);
    }

    /**
     * 分屏尺寸变化后的一串重排。
     *
     * 交换动画实测从 exchangeStarted 到 exchangeStopped 约 650 ms，
     * 系统在结束时才把窗口尺寸/areaType 定稿，重排要覆盖到 1 s 之后：
     * 只排 4×150 ms 会在交换动画结束前就收工，WebView 视口会停在旧尺寸。
     */
    private void relayoutBurst(final WebView w) {
        final long[] ds = {0L, 150L, 300L, 450L, 750L, 1050L};
        for (long d : ds) {
            w.postDelayed(new Runnable() {
                @Override
                public void run() {
                    forceRelayout(w);
                }
            }, d);
        }
    }

    /** 重新提交窗口属性并让 WebView 填满 DecorView，然后通知页面重算 */
    private void forceRelayout(WebView w) {
        if (w == null) return;
        Log.i("sr-web", "forceRelayout enter w=" + w.getWidth() + "x" + w.getHeight());
        try {
            // 值不变也提交一次：逼 WMS 重新走 relayout，窗口 surface 才会按新尺寸建出来。
            // 注意不要在这里改 areaType —— 系统会 preventAppFromForceAreaType 打回去（见 applyImmersiveMode 注释）。
            getWindow().setAttributes(getWindow().getAttributes());
        } catch (Throwable t) {
            Log.w("sr-web", "setAttributes in relayout: " + t);
        }
        View root = getWindow().getDecorView();
        int rw = root.getWidth(), rh = root.getHeight();
        if (rw > 0 && rh > 0) {
            if (w.getWidth() != rw || w.getHeight() != rh) {
                w.measure(View.MeasureSpec.makeMeasureSpec(rw, View.MeasureSpec.EXACTLY),
                          View.MeasureSpec.makeMeasureSpec(rh, View.MeasureSpec.EXACTLY));
                w.layout(0, 0, rw, rh);
            }
        } else {
            w.requestLayout();
        }
        w.invalidate();
        w.evaluateJavascript("window.dispatchEvent(new Event('resize'))", null);
        Log.i("sr-web", "relayout root=" + rw + "x" + rh
                + " web=" + w.getWidth() + "x" + w.getHeight());
    }

    /**
     * 系统栏处理。
     *
     * 只做两件事：状态栏透明 + 声明「我自己画系统栏背景」（DRAWS_SYSTEM_BAR_BACKGROUNDS），
     * 与车机自带导航/音乐的窗口属性保持一致。
     *
     * **不再隐藏系统栏**（不设 FULLSCREEN / HIDE_NAVIGATION / IMMERSIVE_STICKY）：
     * 实测在 freeform 副区域里请求全屏，窗口想全屏却被 task 裁住，insets 被算成 0，
     * 结果 surface 尺寸变 0×0 —— 屏幕上看不到内容，只剩 starting window 的图标。
     * 系统栏的避让交给前端 --safe-top（用 getStatusBarHeight 实测值）。
     */
    /**
     * 沉浸配置回退到 v1.6.28（拖动正常版）：不加 FLAG_LAYOUT_NO_LIMITS、不 hide 系统栏。
     * v1.6.29 为照抄 P7Show 加了 NO_LIMITS + hide(0x1706)，实测导致车机触摸坐标错位、
     * 自由拖动失灵（历史 v1.4.6 也记录过 NO_LIMITS 让窗口脱离裁剪）。
     * 只做状态栏透明 + 布局延展，系统栏避让交给前端 --safe-top。
     */
    private void applyImmersiveMode() {
        try {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR
                    | WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            getWindow().setStatusBarColor(0x00000000);
            getWindow().setNavigationBarColor(0x00000000);
            getWindow().setFormat(android.graphics.PixelFormat.TRANSLUCENT);
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                  | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                  | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        } catch (Throwable t) {
            Log.w("sr-web", "applyImmersiveMode failed: " + t);
        }
    }

    /**
     * v1.6.38 起**不再**反射钉 areaType/areaId（原来照 P7Show 反编译结果钉 immersion/103）。
     *
     * 实测结论：这个固件会识别并拦掉应用强改区域字段 ——
     *   getAppStartPolicy policy:1 reason:failFromForceAreaType
     *   preventAppFromForceAreaType resizePackage=... areaType=primary
     * 钉完 dump 里 attrs 仍然是 primary/secondary，等于没设，只是每次 relayout 白跑一次。
     *
     * 1/3 屏能正常显示的真正原因不是 areaType，而是 ScreenAreaController 的
     * task.areas 解析结果里必须有 "secondary"（supportSecondaryArea=true）。这条靠
     * manifest 声明 + 组件级缓存 key（system_server 按 包名/类名 缓存，升级不失效，
     * 改声明后必须换组件名或重启车机）。详见 AndroidManifest 注释与 SrActivity。
     */

    /**
     * 屏幕信息桥：读状态栏高度，以及「应用自己把窗口改成 1/3 / 全屏」的入口。
     *
     * 后者是系统拖拽不生效时的兜底：车机桌面的应用列表浮层（appList，
     * mBaseLayer=41000）会盖住同一区域的普通应用窗口（21000），
     * 与其和桌面抢 z-order，不如由应用自己把窗口设成目标尺寸。
     */
    private class ScreenBridge {
        /** 状态栏真实高度（物理 px）。前端按 sbPx / devicePixelRatio 换算成 CSS px。 */
        @android.webkit.JavascriptInterface
        public int getStatusBarHeight() {
            try {
                int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
                if (id > 0) return getResources().getDimensionPixelSize(id);
            } catch (Throwable ignored) {
            }
            return 0;
        }

        /** 用户协议里点「退出」：直接关闭应用（回桌面）。后台接收服务不受影响。 */
        @android.webkit.JavascriptInterface
        public void exitApp() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    finish();
                }
            });
        }

        /** 当前歌词（车机 MediaSession，不经仪表端） */
        @android.webkit.JavascriptInterface
        public String getLyric() {
            try {
                return LyricSource.json();
            } catch (Throwable t) {
                return "{\"ok\":false,\"cur\":\"\"}";
            }
        }

        /** 当前盲区状态（左/右，1=有车） */
        @android.webkit.JavascriptInterface
        public String getBsd() {
            try {
                return BsdSource.json();
            } catch (Throwable t) {
                return "{\"l\":-1,\"r\":-1,\"ok\":false,\"src\":\"err\"}";
            }
        }

        /** adb 通道当前状态（给设置页显示） */
        @android.webkit.JavascriptInterface
        public String adbState() {
            return AdbShell.state();
        }

        /** 主动申请 adb 授权：车机会弹「允许 USB 调试」，用户点允许即可（只弹这一次） */
        @android.webkit.JavascriptInterface
        public void requestAdbAuth() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    AdbShell.requestAuth(MainActivity.this, 120000);
                }
            }, "sr-adb-auth").start();
        }

        /**
         * 用 adb 直接授予通知使用权。
         *
         * 这台车机没有「通知使用权」设置页（Intent 跳不过去），只能走 shell：
         *   cmd notification allow_listener <pkg>/<listener>
         * 需要先有 adb 授权（会弹「允许 USB 调试」）。执行成功后
         * LyricListenerService 会被系统绑定，LyricSource.json() 里 granted 变 true。
         */
        @android.webkit.JavascriptInterface
        public void grantNotificationAccess() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String comp = getPackageName() + "/" + LyricListenerService.class.getName();
                    // 没有连接时先走一次带等待的授权（车机弹窗点「允许」）
                    if (!AdbShell.connected()) AdbShell.requestAuth(MainActivity.this, 120000);
                    String out = AdbShell.exec(MainActivity.this,
                            "cmd notification allow_listener " + comp, 8000);
                    Log.i("sr-web", "grant notif comp=" + comp + " out=" + (out == null ? "null" : out.trim()));
                }
            }, "sr-notif-grant").start();
        }

        /** 跳到系统「通知使用权」页，用于开启歌词取数权限 */
        @android.webkit.JavascriptInterface
        public void openNotificationSettings() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        startActivity(new Intent(
                                "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"));
                    } catch (Throwable t) {
                        try {
                            startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS));
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        }

        /** 当前是否夜间模式（车机日夜切换跟随用）。返回 "night" / "day"。 */
        @android.webkit.JavascriptInterface
        public String getNightMode() {
            boolean night = (getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            return night ? "night" : "day";
        }

        /** 当前窗口在屏幕中的实际尺寸（物理 px），排查分屏是否真给了窄窗用 */
        @android.webkit.JavascriptInterface
        public String getWindowSize() {
            View d = getWindow().getDecorView();
            return d.getWidth() + "x" + d.getHeight()
                    + "@dpr" + getResources().getDisplayMetrics().density;
        }

        /**
         * 立即把窗口改成 "third"（屏幕宽 1/3，贴左）或 "full"（铺满）。
         * freeform 窗口下直接改 WindowManager.LayoutParams 即可，不需要重启 Activity。
         */
        @android.webkit.JavascriptInterface
        public void setWindowFraction(final String mode) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                    // 用真实屏幕尺寸：freeform 窗口下 getResources() 的 widthPixels
                    // 可能已经是窗口宽，除以 3 会算错
                    getWindowManager().getDefaultDisplay().getRealMetrics(dm);
                    int sw = dm.widthPixels, sh = dm.heightPixels;
                    if (sw < 1000) {   // 兜底：取不到真实尺寸就用资源值
                        android.util.DisplayMetrics d2 = getResources().getDisplayMetrics();
                        sw = d2.widthPixels;
                        sh = d2.heightPixels;
                    }
                    if ("third".equals(mode)) {
                        lp.width = Math.round(sw / 3f);
                        lp.height = sh;
                        lp.x = 0;
                        lp.y = 0;
                    } else {
                        lp.width = WindowManager.LayoutParams.MATCH_PARENT;
                        lp.height = WindowManager.LayoutParams.MATCH_PARENT;
                        lp.x = 0;
                        lp.y = 0;
                    }
                    try {
                        getWindow().setAttributes(lp);
                        Log.i("sr-web", "windowFraction " + mode + " -> "
                                + lp.width + "x" + lp.height + " @(" + lp.x + "," + lp.y + ")"
                                + " screen=" + sw + "x" + sh);
                        // 改完尺寸后立刻重排一次，别等 onConfigurationChanged
                        final WebView ww = web;
                        if (ww != null) ww.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                forceRelayout(ww);
                            }
                        }, 250L);
                    } catch (Throwable t) {
                        Log.w("sr-web", "windowFraction failed: " + t);
                    }
                }
            });
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        Log.i("sr-web", "focus " + hasFocus + " multi=" + isInMultiWindowMode());
        // 焦点变化会让系统栏重新出现（文档 2.3）
        if (hasFocus) {
            applyImmersiveMode();
        }
    }

    /**
     * 分屏进出 / 比例变化会让系统栏重现、窗口重新布局（文档 2.3）。
     * 这是分屏场景必写的钩子：不写的话每次从全屏拖到窄分屏，顶部就多一条系统栏。
     */
    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode, Configuration newConfig) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig);
        Log.i("sr-web", "multiWindow=" + isInMultiWindowMode
                + " w=" + (newConfig == null ? -1 : newConfig.screenWidthDp)
                + " h=" + (newConfig == null ? -1 : newConfig.screenHeightDp));
        // 文档 2.3 要求重入沉浸（系统栏会在分屏进出后重现）。
        applyImmersiveMode();
        // 系统拖拽进/出分屏时，本固件可能只派发本回调而不派发 onConfigurationChanged，
        // 导致 WebView 视口停在旧尺寸（实测 1600x1200 vs 窗口 826x1080）。
        // 这里补一串 forceRelayout，让视口跟随窗口，同时把区域反复钉回来。
        final WebView w = web;
        if (w != null) relayoutBurst(w);
    }

    @Override
    public void onBackPressed() {
        finish();
    }

    @Override
    protected void onDestroy() {
        pageReady = false;
        // 只退订，不停 Service：仪表侧链路要靠 7000 一直在线
        SrReceiverService.setListener(null);
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
