package com.xiaopeng.chejisr;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * SR 帧接收端：仪表侧 srstream.sh 主动 connect 本机 7000 端口，纯文本 39 行一帧（兼容 24/29 行旧格式）。
 * 收到完整帧后交给 SrFrameCodec 转 JSON，再由调用方注入 WebView。
 *
 * 端口策略：7000 → 7001 → 7002 依次尝试（7000 可能被 P7Show 主程序占用）。
 */
public class SrTcpReceiver implements Runnable {

    private static final String TAG = "SrTcp";
    private static final int[] PORTS = {7000, 7001, 7002};
    private static final int BACKLOG = 4;
    private static final long CONN_GAP_MS = 200;
    private static final long BIND_RETRY_MS = 2000;
    /**
     * 连接静默上限。仪表直接断电重启时不会发 FIN，车机侧会留下半开连接；
     * 有这个超时，读线程最多卡 10 秒就会自行退出，不会永久占着接收端。
     */
    private static final int SO_TIMEOUT_MS = 10000;

    public interface Sink {
        /** 收到一帧（SRFrame/v1 JSON） */
        void onFrame(String json);
        /** 接收端状态变化（端口 / 连接数 / 帧数 / 错误） */
        void onStatus(String json);
    }

    private final Sink sink;
    private volatile boolean running = true;
    private ServerSocket server;
    private int port = -1;
    /** 当前活跃连接：新连接进来时先关掉它，让旧读线程立刻退出 */
    private Socket current;

    private volatile long frames, conns, lines, parseFail, dropped;
    private volatile String peer = "";
    private volatile String lastErr = "";

    public SrTcpReceiver(Sink sink) {
        this.sink = sink;
    }

    public int port() {
        return port;
    }

    public void stop() {
        running = false;
        closeQuietly(server);
        server = null;
        // 主动关掉活跃连接，把阻塞在 readLine() 的工作线程唤醒
        Socket s;
        synchronized (this) {
            s = current;
            current = null;
        }
        closeQuietly(s);
    }

    @Override
    public void run() {
        Log.i(TAG, "receiver start, ports=7000/7001/7002");
        while (running) {
            if (server == null || server.isClosed()) {
                if (!bind()) {
                    sleep(BIND_RETRY_MS);
                    continue;
                }
            }
            Socket s = null;
            try {
                s = server.accept();
                conns++;
                peer = s.getInetAddress().getHostAddress() + ":" + s.getPort();
                Log.i(TAG, "conn #" + conns + " from " + peer);
                // 仪表重启后旧连接是半开的（没收到 FIN）。新连接一到就踢掉旧连接，
                // 旧工作线程的 readLine() 会因 socket 关闭立刻抛异常退出。
                retire(s);
                spawn(s);
                s = null;                     // 转交工作线程负责关闭
                pushStatus();
            } catch (Exception e) {
                if (!running) break;
                lastErr = e.getClass().getSimpleName() + ": " + e.getMessage();
                Log.w(TAG, "accept error: " + lastErr);
                sleep(500);
            } finally {
                closeQuietly(s);              // 只有 spawn 之前失败才会走到这里
                if (running) sleep(CONN_GAP_MS);
            }
        }
        Socket s;
        synchronized (this) {
            s = current;
            current = null;
        }
        closeQuietly(s);
        Log.i(TAG, "receiver stopped, frames=" + frames);
    }

    /** 记住新连接并关掉上一条；同一时刻只保留一个数据来源 */
    private synchronized void retire(Socket next) {
        Socket old = current;
        current = next;
        if (old != null && old != next) closeQuietly(old);
    }

    /**
     * 每个连接一个工作线程，主循环立刻回去 accept。
     * 以前是 accept → handle 串行，仪表断电重启留下的半开连接会让 readLine()
     * 永久阻塞，新连接只能堆在内核队列里，表现为「仪表有数据、画面不动」。
     */
    private void spawn(final Socket s) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    try {
                        s.setSoTimeout(SO_TIMEOUT_MS);
                    } catch (Exception ignored) {
                        // 个别固件不支持 SO_TIMEOUT，仍照常读，只是少了超时兜底
                    }
                    handle(s);
                } catch (java.net.SocketTimeoutException e) {
                    lastErr = "连接静默超时（仪表可能重启了，等待重连）";
                    Log.i(TAG, lastErr);
                } catch (Exception e) {
                    if (running) {
                        lastErr = e.getClass().getSimpleName() + ": " + e.getMessage();
                        Log.w(TAG, "conn error: " + lastErr);
                    }
                } finally {
                    closeQuietly(s);
                    synchronized (SrTcpReceiver.this) {
                        if (current == s) current = null;
                    }
                    pushStatus();
                }
            }
        }, "sr-tcp-conn-" + conns);
        t.setDaemon(true);
        t.start();
    }

    private boolean bind() {
        for (int p : PORTS) {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(p), BACKLOG);
                server = ss;
                port = p;
                lastErr = "";
                Log.i(TAG, "listen on " + p);
                pushStatus();
                return true;
            } catch (Exception e) {
                lastErr = "bind " + p + " 失败: " + e.getClass().getSimpleName();
                Log.w(TAG, lastErr);
            }
        }
        pushStatus();
        return false;
    }

    private void handle(Socket s) throws Exception {
        BufferedReader r = new BufferedReader(
                new InputStreamReader(s.getInputStream(), Charset.forName("UTF-8")));
        List<String> body = new ArrayList<>(SrFrameCodec.FRAME_LINES + 2);
        String line;
        while (running && (line = r.readLine()) != null) {
            lines++;
            if (line.startsWith("T=")) {
                // 新的帧起点：上一帧只要够最小行数就解析（兼容旧版 srfwd 的 29 行）
                if (!body.isEmpty()) {
                    if (body.size() >= SrFrameCodec.FRAME_LINES_MIN) parseAndPush(body);
                    else dropped++;
                }
                body.clear();
                body.add(line);
            } else if (!body.isEmpty()) {
                body.add(line);
                if (body.size() >= SrFrameCodec.FRAME_LINES) {
                    parseAndPush(body);
                    body.clear();
                }
            }
            // 帧外脏行（body 为空且非 T=）直接忽略
        }
        if (body.size() >= SrFrameCodec.FRAME_LINES_MIN) parseAndPush(body);
        else if (!body.isEmpty()) dropped++;
        body.clear();
        pushStatus();
    }

    private void parseAndPush(List<String> body) {
        capWrite(body);
        try {
            String json = SrFrameCodec.toJson(body, System.currentTimeMillis());
            if (json == null) {
                parseFail++;
                return;
            }
            frames++;
            // 现场核对仪表字段用（尤其是 LL 到底是不是车道线有效长度）：
            // 只打第 1 帧和第 21 帧，避免 1.5 Hz 刷屏。
            if (frames == 1 || frames == 21) {
                Log.i(TAG, "raw#" + frames + " " + body.toString());
            }
            sink.onFrame(json);
        } catch (Exception e) {
            parseFail++;
            lastErr = "parse: " + e.getMessage();
        }
    }

    /**
     * 车道线原始值抓取文件（外部目录 lane_cap.log）；null=不抓。
     * 每帧把 T/G/S/LS/LL/LP/LO 原始文本追加一行：时间戳(车机ms)|T|G|S|LS|LL|LP|LO。
     * 目的：核对 host_elane_status 具体数值（现在代码只保留 >0→1）里有没有线型（虚线）信息。
     */
    public static volatile java.io.File captureFile = null;
    private static final Object CAP_LOCK = new Object();
    private static java.io.BufferedWriter capW = null;
    private static long capN = 0;

    private static void capWrite(List<String> body) {
        java.io.File f = captureFile;
        if (f == null) return;
        String t = "", g = "", sp = "", ls = "", ll = "", lp = "", lo = "";
        for (String raw : body) {
            if (raw == null) continue;
            if (raw.startsWith("T=")) t = raw.substring(2).trim();
            else if (raw.startsWith("G=")) g = raw.substring(2).trim();
            else if (raw.startsWith("S=")) sp = raw.substring(2).trim();
            else if (raw.startsWith("LS=")) ls = raw.substring(3).trim();
            else if (raw.startsWith("LL=")) ll = raw.substring(3).trim();
            else if (raw.startsWith("LP=")) lp = raw.substring(3).trim();
            else if (raw.startsWith("LO=")) lo = raw.substring(3).trim();
        }
        if (ls.isEmpty() && ll.isEmpty()) return;
        String line = System.currentTimeMillis() + "|" + t + "|" + g + "|" + sp + "|"
                + ls + "|" + ll + "|" + lp + "|" + lo + "\n";
        synchronized (CAP_LOCK) {
            try {
                if (capW == null) {
                    java.io.File dir = f.getParentFile();
                    if (dir != null) dir.mkdirs();
                    capW = new java.io.BufferedWriter(new java.io.OutputStreamWriter(
                            new java.io.FileOutputStream(f, true), "UTF-8"));
                }
                capW.write(line);
                if ((++capN & 15) == 0) capW.flush();
            } catch (Throwable ignored) { }
        }
    }

    private void pushStatus() {
        String json = String.format(Locale.US,
                "{\"port\":%d,\"frames\":%d,\"conns\":%d,\"lines\":%d,\"parseFail\":%d,"
                        + "\"dropped\":%d,\"peer\":\"%s\",\"err\":\"%s\"}",
                port, frames, conns, lines, parseFail, dropped,
                esc(peer), esc(lastErr));
        sink.onStatus(json);
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "/").replace("\"", "'");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception ignored) {
        }
    }
}
