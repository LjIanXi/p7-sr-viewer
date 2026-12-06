package com.xiaopeng.chejisr;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

/**
 * 本地 adb 通道：给本应用一条 shell，用于读车机侧只读信号（盲区等）。
 *
 * 车机的 adbd 监听 127.0.0.1:5050（service.adb.tcp.port=5050，ro.adb.secure=1）。
 * 首次连接会用**本机新生成的**密钥向 adbd 报名，车机屏幕弹「允许 USB 调试」，
 * 用户点一次允许后该密钥写入 /data/misc/adb/adb_keys，之后长期有效。
 *
 * 密钥不内置、不联网、不上传：
 *   生成（本机随机 2048 位）→ 存 SharedPreferences → 由 adbd 弹窗授权。
 *   卸载重装会换一把新钥匙，需要再点一次允许 —— 这是刻意的。
 */
public final class AdbShell {

    private static final String TAG = "SrAdb";
    private static final String SP = "sr_adb";
    private static final String K_PRIV = "priv";
    private static final String K_PUB = "pub";

    public static final int PORT_DEFAULT = 5050;
    public static final String HOST = "127.0.0.1";

    private static AdbClient client;
    /** 流式命令专用的第二条连接（见 ensureStream） */
    private static AdbClient streamClient;
    private static KeyPair kpCache;
    private static volatile String state = "未连接";
    private static volatile long nextTryAt = 0;
    private static int portCache;

    private AdbShell() {
    }

    public static String state() {
        return state;
    }

    public static boolean connected() {
        AdbClient c = client;
        return c != null && c.isConnected();
    }

    /** 端口从系统属性读，读不到退回 5050 */
    public static int port() {
        if (portCache > 0) return portCache;
        int p = PORT_DEFAULT;
        try {
            Process pr = Runtime.getRuntime().exec(new String[]{"getprop", "service.adb.tcp.port"});
            BufferedReader br = new BufferedReader(new InputStreamReader(pr.getInputStream()));
            String s = br.readLine();
            br.close();
            if (s != null && s.trim().length() > 0) p = Integer.parseInt(s.trim());
        } catch (Throwable ignored) {
        }
        portCache = p;
        return p;
    }

    /**
     * 取密钥对（同步）：先读存档并校验配对，读不到/不配对就生成新的。
     * 校验很有必要 —— 旧版曾在两个线程里各写一半，留下"A 的私钥 + B 的公钥"，
     * 表现是弹窗点了允许也永远连不上。
     */
    private static synchronized KeyPair keyPair(Context c) {
        if (kpCache != null) return kpCache;
        SharedPreferences sp = c.getSharedPreferences(SP, Context.MODE_PRIVATE);
        KeyPair kp = tryPair(sp.getString(K_PRIV, null), sp.getString(K_PUB, null));
        if (kp != null) {
            kpCache = kp;
            return kp;
        }
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            KeyPair kg = g.generateKeyPair();
            sp.edit()
                    .putString(K_PRIV, Base64.encodeToString(kg.getPrivate().getEncoded(), Base64.NO_WRAP))
                    .putString(K_PUB, Base64.encodeToString(kg.getPublic().getEncoded(), Base64.NO_WRAP))
                    .commit();
            kpCache = kg;
            return kg;
        } catch (Throwable t) {
            state = "密钥生成失败: " + t;
            Log.w(TAG, state);
            return null;
        }
    }

    private static KeyPair tryPair(String privB64, String pubB64) {
        if (privB64 == null || pubB64 == null) return null;
        try {
            KeyFactory f = KeyFactory.getInstance("RSA");
            java.security.PrivateKey priv = f.generatePrivate(
                    new PKCS8EncodedKeySpec(Base64.decode(privB64, Base64.NO_WRAP)));
            java.security.PublicKey pub = f.generatePublic(
                    new X509EncodedKeySpec(Base64.decode(pubB64, Base64.NO_WRAP)));
            return new KeyPair(pub, priv);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 「重新授权」：换一把新钥匙（会再弹一次允许框） */
    public static synchronized void resetKey(Context c) {
        kpCache = null;
        c.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().clear().commit();
        AdbClient.clearPublicKeyCooldown();
        close();
        nextTryAt = 0;
        state = "已重置密钥";
    }

    public static synchronized void close() {
        if (client != null) {
            try {
                client.close();
            } catch (Throwable ignored) {
            }
            client = null;
        }
    }

    /**
     * 确保有一条可用的 shell 连接。内部会阻塞等待用户点「允许」（最长 authWaitMs），
     * 所以只能在后台线程调用。失败后 30 秒内不再重试，避免反复弹框。
     */
    public static synchronized AdbClient ensure(Context c, int authWaitMs) {
        if (client != null && client.isConnected()) return client;
        long now = System.currentTimeMillis();
        if (now < nextTryAt) return null;
        KeyPair kp = keyPair(c);
        if (kp == null) {
            nextTryAt = now + 30000;
            return null;
        }

        // 两轮：用户在车机上点「允许」后 adbd 会重启一次，第一条连接常被直接掐断。
        // 只连一轮的话表现是"点了允许还是连不上"，用户会以为授权没生效。
        for (int attempt = 0; attempt < 2; attempt++) {
            AdbClient cl = new AdbClient(kp.getPrivate(), (RSAPublicKey) kp.getPublic(), "sr-viewer");
            try {
                state = (attempt == 0) ? "正在连接 adbd…" : "adbd 重启，重新连接…";
                cl.connect(HOST, port(), authWaitMs);
                client = cl;
                state = "已授权";
                Log.i(TAG, "adb 已连接（第 " + (attempt + 1) + " 次握手）");
                return cl;
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                state = msg;
                Log.w(TAG, "adb 连接失败(第" + (attempt + 1) + "次): " + msg);
                try {
                    cl.close();
                } catch (Throwable ignored) {
                }
                client = null;
                // "等待授权超时" = 用户没点弹窗。绝不能立刻重连：每连一次 adbd 就多弹一个框。
                if (msg.indexOf("等待授权超时") >= 0) break;
                if (attempt == 0) {
                    // 等 adbd 重启 + adb_keys 落盘，太短会又走一遍确认流程
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        }
        nextTryAt = System.currentTimeMillis() + 30000;
        return null;
    }

    /**
     * 给常驻流式命令用的**独立**连接。
     * ShellStream 会长期占住一条连接，而 AdbClient 上同时跑 shell() 和 openShell() 会串流
     * （同一个 client 的包会互相污染），所以流式必须另开一条：导航读实时日志用它，
     * 盲区/部署继续用主连接。
     */
    public static synchronized AdbClient ensureStream(Context c, int authWaitMs) {
        if (streamClient != null && streamClient.isConnected()) return streamClient;
        KeyPair kp = keyPair(c);
        if (kp == null) return null;
        closeStream();
        try {
            AdbClient cl = new AdbClient(kp.getPrivate(), (RSAPublicKey) kp.getPublic(), "sr-viewer-nav");
            cl.connect(HOST, port(), authWaitMs);
            streamClient = cl;
            Log.i(TAG, "nav 流式连接已建立");
            return cl;
        } catch (Throwable t) {
            Log.w(TAG, "nav 流式连接失败: " + t);
            return null;
        }
    }

    public static synchronized void closeStream() {
        AdbClient cl = streamClient;
        streamClient = null;
        if (cl != null) {
            try { cl.close(); } catch (Throwable ignored) { }
        }
    }

    /**
     * 走**第二条连接**执行命令，用于高频轮询（盲区 50 ms）。
     * 主连接上的 shell() 是 synchronized 的，导航那边每 0.2 s 就要占 0.3 s，
     * 盲区再挤上去只会被排队 —— 各用一条连接才能真跑到目标频率。
     */
    public static String execSecondary(Context c, String cmd, int timeoutMs) {
        AdbClient cl = streamClient;
        if (cl == null || !cl.isConnected()) {
            cl = ensureStream(c, 15000);
            if (cl == null) return null;
        }
        try {
            return cl.shell(cmd, timeoutMs);
        } catch (Throwable t) {
            Log.w(TAG, "副连接 shell 失败: " + t);
            closeStream();
            return null;
        }
    }

    /**
     * 执行一条 shell 命令；未授权或失败返回 null。
     *
     * **不会**在未授权时触发连接：每发起一次连接就是向 adbd 请求一次「允许 USB 调试」，
     * 后台轮询（盲区每秒一次）会把弹框反复弹出来、还会把 60 s 公钥冷却耗掉，
     * 导致用户真正点「授权 adb」时反而弹不出框。授权只由 requestAuth 发起。
     */
    public static String exec(Context c, String cmd, int timeoutMs) {
        AdbClient cl = client;
        if (cl == null || !cl.isConnected()) {
            // 没连接就顺手建一次。以前这里直接 return null，而所有调用方（盲区、导航）
            // 都默认"连接已经由别处建好了"——结果没有任何地方去建：
            // 表现就是 dumpsys/logcat 永远读不到东西，还以为是信号源本身没数据。
            // ensure 内部有 30 s 退避，失败不会反复弹窗；首次会弹一次「允许 USB 调试」。
            cl = ensure(c, 15000);
            if (cl == null) return null;
        }
        try {
            String out = cl.shell(cmd, timeoutMs);
            state = "已授权";
            return out;
        } catch (Throwable t) {
            state = "执行失败: " + t.getClass().getSimpleName();
            Log.w(TAG, "shell 失败: " + t);
            close();
            return null;
        }
    }

    /**
     * 主动请求授权：设置页「授权 adb」按钮调用。会阻塞等待用户在车机上点「允许」，
     * 必须在后台线程跑。返回是否成功。
     */
    public static boolean requestAuth(Context c, int authWaitMs) {
        // 用户主动点授权：清退避，并且必须清掉公钥上报的 60 s 冷却。
        // 冷却期内 connect() 只回签名、不发公钥，车机端根本收不到密钥请求，
        // 弹窗永远不会出现 —— 正是"显示等待弹窗但一直没弹"的直接原因。
        nextTryAt = 0;
        AdbClient.clearPublicKeyCooldown();
        AdbClient cl = ensure(c, authWaitMs);
        if (cl == null) return false;
        // 连上不等于能用：走一条真实命令确认 shell 通道（助手也是这么验的）
        try {
            String out = cl.shell("echo sr-adb-ok", 5000);
            boolean ok = out != null && out.contains("sr-adb-ok");
            state = ok ? "已授权" : "已连接但命令无响应";
            if (!ok) close();
            return ok;
        } catch (Throwable t) {
            state = "验证失败: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
            close();
            return false;
        }
    }
}
