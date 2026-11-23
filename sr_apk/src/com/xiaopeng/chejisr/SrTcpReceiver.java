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
 * SR 帧接收端：仪表侧 srstream.sh 主动 connect 本机 7000 端口，纯文本 24 行一帧。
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

    private long frames, conns, lines, parseFail, dropped;
    private String peer = "";
    private String lastErr = "";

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
                pushStatus();
                handle(s);
            } catch (Exception e) {
                if (!running) break;
                lastErr = e.getClass().getSimpleName() + ": " + e.getMessage();
                Log.w(TAG, "conn error: " + lastErr);
                sleep(500);
            } finally {
                closeQuietly(s);
                if (running) sleep(CONN_GAP_MS);
            }
        }
        Log.i(TAG, "receiver stopped, frames=" + frames);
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
                // 新的帧起点：上一帧未满则丢弃
                if (!body.isEmpty()) {
                    if (body.size() >= SrFrameCodec.FRAME_LINES) parseAndPush(body);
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
        if (body.size() >= SrFrameCodec.FRAME_LINES) parseAndPush(body);
        else if (!body.isEmpty()) dropped++;
        body.clear();
        pushStatus();
    }

    private void parseAndPush(List<String> body) {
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
