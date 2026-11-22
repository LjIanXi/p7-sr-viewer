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
                + ",\"user\":\"" + esc(p.getString("user", "YOUR_FTP_USER")) + "\""
                + ",\"pass\":\"" + esc(p.getString("pass", "YOUR_FTP_PASS")) + "\""
                + ",\"mode\":" + p.getInt("mode", 0)
                + ",\"recvPort\":" + p.getInt("recvPort", 7000)
                + ",\"ip\":\"" + esc(String.valueOf(FtpClient.localEthIp())) + "\"}";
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

    private void run(final String what) {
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
                        r = d.deploy(host(), port(), user(), pass(), mode(), recvPort(), sink);
                    } else {
                        r = d.restore(host(), port(), user(), pass(), mode(), sink);
                    }
                } catch (Throwable t) {
                    r = null;
                    sink.log("异常：" + t);
                    js("window.__SRDeploy&&window.__SRDeploy.onDone({\"ok\":false,"
                            + "\"summary\":" + quote("异常：" + t) + ",\"needReboot\":false})");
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
        return prefs().getString("user", "YOUR_FTP_USER");
    }

    private String pass() {
        return prefs().getString("pass", "YOUR_FTP_PASS");
    }

    /** 本地 adb 通道状态（用于面板显示；不会触发连接） */
    @JavascriptInterface
    public String adbState() {
        return LocalAdb.state();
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
                LocalAdb.resetBackoff();
                boolean ok = LocalAdb.ensure(ctx) != null;
                String msg = ok ? "已授权（本地 adb 已连接）" : "失败｜" + LocalAdb.state();
                js("window.__SRDeploy&&window.__SRDeploy.onAdb(" + quote(msg) + ")");
            }
        }, "sr-adb-auth").start();
    }

    /** 重新授权：丢弃本机密钥，下次连接生成新钥匙并重新弹框 */
    @JavascriptInterface
    public void adbReset() {
        LocalAdb.disconnect();
        AdbCrypto.reset(ctx);
        LocalAdb.resetBackoff();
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
