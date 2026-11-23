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
        // 顺序固定：先通用沉浸，再反射钉厂商区域；反了会被后续布局覆盖。
        applyImmersiveMode();
        // 不调 applyXpAreaImmersive：实测系统已按 task.areas 把窗口分到
        // secondary(areaId=201)，再反射钉 immersion/103 会让 mAttrs 与
        // Configuration.mAreaType 打架（一个 secondary 一个 primary），
        // 反而让窗口状态不一致。方法保留在下面，仅作参考。
        // 仪表部署桥：页面设置面板通过 window.SRNative 调起部署/还原
        web.addJavascriptInterface(new SrNative(MainActivity.this, web), "SRNative");
        screenBridge = new ScreenBridge();
        web.addJavascriptInterface(screenBridge, "SRScreen");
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
        SrReceiverService.setListener(new SrTcpReceiver.Sink() {
            @Override
            public void onFrame(final String json) {
                if (!pageReady) {          // 页面还没起来，先缓存最新一帧
                    pendingFrame = json;
                    return;
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() { injectFrame(json); }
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

    private void injectStatus(String json) {
        if (web == null || json == null) return;
        web.evaluateJavascript("window.__SR_HW&&window.__SR_HW(" + json + ")", null);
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
        final WebView w = web;
        if (w == null) return;
        // 本固件在 freeform 分屏里只改 task bounds，不会自动重排窗口内容：
        // DecorView 可能已经是新尺寸，WebView 却还按旧尺寸布局（实测 innerWidth 停在 1600）。
        // recreate() 更糟 —— 重建后窗口 surface 未建立，视口直接变 0×0。
        // 因此这里自己动手：重新提交窗口属性 + 按 DecorView 实际尺寸 layout WebView。
        for (int k = 0; k < 4; k++) {
            w.postDelayed(new Runnable() {
                @Override
                public void run() {
                    forceRelayout(w);
                }
            }, k * 150L);
        }
    }

    /** 重新提交窗口属性并让 WebView 填满 DecorView，然后通知页面重算 */
    private void forceRelayout(WebView w) {
        if (w == null) return;
        try {
            // 值不变也提交一次：逼 WMS 重新走 relayout，窗口 surface 才会按新尺寸建出来
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            getWindow().setAttributes(lp);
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
    private void applyImmersiveMode() {
        try {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR
                    | WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            getWindow().setStatusBarColor(0x00000000);
            getWindow().setNavigationBarColor(0x00000000);
            // 与导航(fmt=TRANSLUCENT)/音乐(fmt=TRANSPARENT) 对齐：
            // OPAQUE 窗口完全依赖 surface buffer 尺寸，buffer 为 0 时整块空白
            getWindow().setFormat(android.graphics.PixelFormat.TRANSLUCENT);
            // 与导航(fmt=TRANSLUCENT)/音乐(fmt=TRANSPARENT) 对齐：
            // OPAQUE 窗口完全依赖 surface buffer 尺寸，buffer 为 0 时整块空白
            getWindow().setFormat(android.graphics.PixelFormat.TRANSLUCENT);
            // 清掉之前可能残留的全屏隐藏位（本方法曾被调用过，位会留在窗口上）
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                  | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                  | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        } catch (Throwable t) {
            Log.w("sr-web", "applyImmersiveMode failed: " + t);
        }
    }

    /**
     * 厂商区域绑定：把窗口属性钉到 xpeng 的 areaType/areaId 上。
     *
     * 这两个是 hide 字段，车机 ROM 上 getField 基本都会失败，必须
     * getDeclaredField + setAccessible 兜底。任何一步失败只打日志、不影响其余功能
     * （文档 2.2 要点 2）。
     */
    private void applyXpAreaImmersive() {
        // 分屏时不动区域字段：系统已经把窗口放进 secondary(areaId=201)，
        // 再钉 immersion 会让 mAttrs 与 mFullConfiguration 的 mAreaType 不一致。
        if (isInMultiWindowMode()) {
            Log.i("sr-web", "xp area: skip (multi-window, keep system area)");
            return;
        }
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.x = 0;
        lp.y = 0;
        lp.width = WindowManager.LayoutParams.MATCH_PARENT;
        lp.height = WindowManager.LayoutParams.MATCH_PARENT;
        String r1 = setField(lp, "areaType", "immersion");
        String r2 = setField(lp, "areaId", 103);
        try {
            getWindow().setAttributes(lp);
        } catch (Throwable t) {
            Log.w("sr-web", "setAttributes failed: " + t);
        }
        Log.i("sr-web", "xp area: areaType=" + r1 + " areaId=" + r2);
    }

    /** 反射写私有字段：先 getField（公开），失败再 getDeclaredField + setAccessible。 */
    private static String setField(Object target, String name, Object value) {
        Class<?> c = target.getClass();
        try {
            c.getField(name).set(target, value);
            return "ok(public)";
        } catch (Throwable ignored) {
        }
        try {
            java.lang.reflect.Field f = c.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
            return "ok(declared)";
        } catch (Throwable t) {
            return "skip(" + t.getClass().getSimpleName() + ")";
        }
    }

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
        // 文档 2.3 只重入沉浸，不重设区域（重设会把窗口从副区域挤走）
        applyImmersiveMode();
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
