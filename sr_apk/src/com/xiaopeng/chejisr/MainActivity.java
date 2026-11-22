package com.xiaopeng.chejisr;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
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

        setContentView(web);
        hideSystemUi();
        // 仪表部署桥：页面设置面板通过 window.SRNative 调起部署/还原
        web.addJavascriptInterface(new SrNative(MainActivity.this, web), "SRNative");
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

    private void hideSystemUi() {
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUi();
        }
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
