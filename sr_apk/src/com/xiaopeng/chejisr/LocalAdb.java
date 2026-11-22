package com.xiaopeng.chejisr;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.security.KeyPair;
import java.security.interfaces.RSAPublicKey;
import java.util.zip.CRC32;

/**
 * 本地 adb 通道：给 App 一条 uid=shell 的命令行。
 *
 * 用途只有一个 —— **30510 管理通道不通时的兜底**：
 * 部分固件上普通 App 直连仪表 30510 会「连得上、帧正确、返回 0 字节」，
 * 但车机 shell 发起的连接是正常的。有了这条 shell，就能直接在车机上
 * 执行 `sh /data/sr/srbootinstall.sh` 之类的命令，不用重启仪表。
 *
 * 前提：车机 adbd 在 127.0.0.1:5050（或 service.adb.tcp.port 指定的端口），
 * 首次连接会在车机屏幕弹「允许 USB 调试」，**必须用户手动点允许**。
 * 私钥不内置，由 {@link AdbCrypto} 在本机生成并保管。
 *
 * 实现的是 adb 明文协议（ADB1）：CNXN → AUTH(TOKEN/SIGNATURE/PUBKEY) → CNXN，
 * 然后用 OPEN("shell:...") / OKAY / WRTE / CLSE 收输出。
 * 不做 TLS（A_STLS 直接忽略），也不做端口转发 —— 只需要执行命令。
 */
final class LocalAdb {

    private static final String TAG = "SrAdb";
    static final int PORT_DEFAULT = 5050;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    // adb 消息命令字（小端 ASCII）
    private static final int A_CNXN = 0x4e584e43;   // CNXN
    private static final int A_AUTH = 0x48545541;   // AUTH
    private static final int A_OPEN = 0x4e45504f;   // OPEN
    private static final int A_OKAY = 0x59414b4f;   // OKAY
    private static final int A_CLSE = 0x45534c43;   // CLSE
    private static final int A_WRTE = 0x45545257;   // WRTE
    private static final int A_STLS = 0x534c5453;   // STLS（忽略）

    private static final int A_VERSION = 0x01000000;
    private static final int MAXDATA = 4096;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private static volatile LocalAdb inst;
    private static volatile String state = "未尝试";
    private static volatile long lastTry;
    private static volatile long backoffUntil;

    private Socket sock;
    private DataInputStream in;
    private DataOutputStream out;
    private int nextId = 1;
    private int maxData = MAXDATA;

    private LocalAdb() {
    }

    static String state() {
        return state;
    }

    /** 是否已经建立过可用连接（不触发新的连接尝试） */
    static boolean connected() {
        LocalAdb a = inst;
        return a != null && a.sock != null && a.sock.isConnected() && !a.sock.isClosed();
    }

    /** 端口从 getprop 读，读不到退回 5050 */
    static int port() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"getprop", "service.adb.tcp.port"});
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            String s = br.readLine();
            br.close();
            if (s != null && s.trim().length() > 0) return Integer.parseInt(s.trim());
        } catch (Throwable ignored) {
        }
        return PORT_DEFAULT;
    }

    /**
     * 确保有一条可用连接。必须在后台线程调用（等用户点授权时最长阻塞 3 分钟）。
     * 失败返回 null，原因写进 state()。
     */
    static synchronized LocalAdb ensure(Context ctx) {
        if (connected()) return inst;
        long now = System.currentTimeMillis();
        if (now < backoffUntil) return null;      // 刚失败过，别反复弹框
        lastTry = now;
        try {
            LocalAdb a = new LocalAdb();
            a.open(ctx);
            inst = a;
            state = "已授权（本地 adb 已连接）";
            return a;
        } catch (Throwable t) {
            state = "连接失败：" + (t.getMessage() == null ? t.toString() : t.getMessage());
            Log.w(TAG, state);
            // 用户还没点允许 / 点了取消：退避 20 秒，避免授权框反复弹
            backoffUntil = System.currentTimeMillis() + 20_000L;
            return null;
        }
    }

    /** 用当前连接执行命令（未连接时抛异常，不触发新连接） */
    static String exec(String cmd, int timeoutMs) throws IOException {
        LocalAdb a = inst;
        if (a == null) throw new IOException("本地 adb 未连接");
        return a.shell(cmd, timeoutMs);
    }

    /** 清掉退避与失败状态，让下一次立刻真连（界面「申请授权」按钮用） */
    static synchronized void resetBackoff() {
        backoffUntil = 0;
        lastTry = 0;
        state = "未尝试";
    }

    /** 断开并清空（APK 退出/换钥匙） */
    static synchronized void disconnect() {
        LocalAdb a = inst;
        inst = null;
        if (a != null) a.close();
    }

    // ---------------- 协议实现 ----------------

    private void open(Context ctx) throws Exception {
        KeyPair kp = AdbCrypto.keyPair(ctx);
        if (kp == null || !(kp.getPublic() instanceof RSAPublicKey)) {
            throw new IOException("密钥不可用");
        }
        RSAPublicKey pub = (RSAPublicKey) kp.getPublic();

        int port = port();
        state = "连接 127.0.0.1:" + port + " ...";
        Socket s = new Socket();
        s.connect(new InetSocketAddress("127.0.0.1", port), 4000);
        s.setTcpNoDelay(true);
        sock = s;
        in = new DataInputStream(s.getInputStream());
        out = new DataOutputStream(s.getOutputStream());

        // 首次 CNXN：声明自己是 host，banner 里带上标识（adb_keys 里会看到这个名字）
        write(A_CNXN, A_VERSION, MAXDATA, ("host::\0" + AdbCrypto.BANNER).getBytes(UTF8));

        boolean authed = false;
        int tokenCount = 0;
        long deadline = System.currentTimeMillis() + 180_000L;   // 等用户点「允许」
        while (System.currentTimeMillis() < deadline) {
            Msg m = read();
            if (m == null) throw new IOException("adbd 关闭了连接");
            if (m.cmd == A_CNXN) {
                if (m.arg1 > 0) maxData = m.arg1;
                authed = true;
                break;
            }
            if (m.cmd == A_AUTH && m.arg0 == AUTH_TOKEN) {
                tokenCount++;
                if (tokenCount == 1) {
                    state = "已上报签名，等待 adbd 回应 ...";
                    write(A_AUTH, AUTH_SIGNATURE, 0, AdbKeyCodec.sign(kp.getPrivate(), m.data));
                } else {
                    // 签名不被认识（新钥匙）：上报公钥，车机屏幕会弹「允许 USB 调试」
                    state = "等待车机确认 — 请在车机屏幕点「允许 USB 调试」";
                    write(A_AUTH, AUTH_RSAPUBLICKEY, 0, AdbKeyCodec.publicKeyWire(pub, AdbCrypto.BANNER).getBytes(UTF8));
                }
                continue;
            }
            if (m.cmd == A_STLS) {
                // Android 10+ 的 adbd 提示可升级 TLS；本地明文照样能用，忽略即可
                Log.i(TAG, "adbd 提示 STLS，忽略");
                continue;
            }
            // 其他消息在认证阶段没有意义
        }
        if (!authed) throw new IOException("等待授权超时（车机屏幕是否弹了「允许 USB 调试」？）");
        state = "已授权";
        Log.i(TAG, "本地 adb 已连接，banner=" + AdbCrypto.BANNER);
    }

    /**
     * 执行一条 shell 命令，返回合并后的 stdout+stderr。
     * 必须在后台线程调用。
     */
    String shell(String cmd, int timeoutMs) throws IOException {
        if (sock == null || sock.isClosed()) throw new IOException("adb 未连接");
        int localId = nextId++;
        write(A_OPEN, localId, 0, ("shell:" + cmd + "\0").getBytes(UTF8));

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        long deadline = System.currentTimeMillis() + timeoutMs;
        int remoteId = -1;
        sock.setSoTimeout(2000);
        while (System.currentTimeMillis() < deadline) {
            Msg m;
            try {
                m = read();
            } catch (java.net.SocketTimeoutException te) {
                continue;      // 没有新消息就继续等，直到超时
            } catch (EOFException eof) {
                break;
            }
            if (m == null) break;
            if (m.cmd == A_OKAY && m.arg1 == localId) {
                remoteId = m.arg0;
                continue;
            }
            if (m.cmd == A_WRTE && m.arg1 == localId) {
                if (m.data.length > 0) buf.write(m.data, 0, m.data.length);
                // 每条 WRTE 都要回 OKAY，否则 adbd 会一直等
                write(A_OKAY, remoteId >= 0 ? remoteId : m.arg0, localId, new byte[0]);
                continue;
            }
            if (m.cmd == A_CLSE && m.arg1 == localId) {
                break;
            }
        }
        return buf.toString("UTF-8");
    }

    private void close() {
        try {
            if (sock != null) sock.close();
        } catch (IOException ignored) {
        }
        sock = null;
        in = null;
        out = null;
    }

    // ---------------- 报文 ----------------

    private static final class Msg {
        int cmd, arg0, arg1;
        byte[] data = new byte[0];
    }

    private void write(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        if (out == null) throw new IOException("adb 未连接");
        CRC32 crc = new CRC32();
        crc.update(data);
        out.writeInt(cmd);
        out.writeInt(arg0);
        out.writeInt(arg1);
        out.writeInt(data.length);
        out.writeInt((int) crc.getValue());
        out.writeInt(cmd ^ 0xFFFFFFFF);
        if (data.length > 0) out.write(data);
        out.flush();
    }

    /** 读一条消息；连接关闭返回 null */
    private Msg read() throws IOException {
        int cmd, arg0, arg1, len, sum, magic;
        try {
            cmd = in.readInt();
            arg0 = in.readInt();
            arg1 = in.readInt();
            len = in.readInt();
            sum = in.readInt();
            magic = in.readInt();
        } catch (EOFException e) {
            return null;
        } catch (java.net.SocketTimeoutException te) {
            throw te;
        }
        if ((cmd ^ magic) != 0xFFFFFFFF) throw new IOException("adb 报文校验失败 cmd=" + cmd);
        if (len < 0 || len > 1024 * 1024) throw new IOException("adb 报文长度异常 " + len);
        Msg m = new Msg();
        m.cmd = cmd;
        m.arg0 = arg0;
        m.arg1 = arg1;
        if (len > 0) {
            byte[] d = new byte[len];
            in.readFully(d);
            m.data = d;
        }
        return m;
    }
}
