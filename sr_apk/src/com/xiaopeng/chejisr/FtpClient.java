package com.xiaopeng.chejisr;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Enumeration;

/**
 * 极简 FTP 客户端，只实现仪表脚本投送需要的命令。
 *
 * 通道事实（对齐已跑通的「P7 仪表助手」）：
 *   仪表 vsftpd 172.20.1.40:2221，账号 root / 空密码，chroot 在 /data；
 *   助手用的是 **PASV 被动模式**，长期稳定运行。
 *
 * 但本 App 的历史实现只做了 **PORT 主动模式**，注释里的"实测 PASV 不工作"没有实车依据。
 * 现在改成 AUTO：连上后先发一条 PASV 探测，227 就用 PASV（通用且不需要车机开放入站端口），
 * 否则退回 PORT（车机会临时起 ServerSocket 并上报 172.20.1.x）。
 * 需要强制时调 setMode(MODE_PASV / MODE_PORT)。
 *
 * 仅支持二进制传输（TYPE I）。
 */
public final class FtpClient {

    public static final int MODE_AUTO = 0;
    public static final int MODE_PASV = 1;
    public static final int MODE_PORT = 2;

    private Socket ctrl;
    private InputStream in;
    private OutputStream out;
    private String lastReply = "";
    private String host = "";
    private int wantMode = MODE_AUTO;
    private int activeMode = MODE_PASV;

    /** 测试/特殊环境用：强制 PORT 命令里上报的本地 IP（null 表示自动探测） */
    static volatile String forceLocalIp = null;

    /** 实际生效的传输模式（MODE_PASV / MODE_PORT），供界面显示排障 */
    public int activeMode() {
        return activeMode;
    }

    public String activeModeName() {
        return activeMode == MODE_PASV ? "PASV 被动" : "PORT 主动";
    }

    /** AUTO（默认）/ 强制 PASV / 强制 PORT。下次 connect 生效。 */
    public void setMode(int m) {
        wantMode = m;
    }

    /** 车机 eth 侧 172.20.1.x 的地址；找不到返回 null（PORT 模式依赖它） */
    public static String localEthIp() {
        if (forceLocalIp != null) return forceLocalIp;
        try {
            Enumeration<NetworkInterface> ns = NetworkInterface.getNetworkInterfaces();
            while (ns.hasMoreElements()) {
                NetworkInterface ni = ns.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (a instanceof Inet4Address && a.getHostAddress().startsWith("172.20.1.")) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public void connect(String host, int port, String user, String pass) throws IOException {
        this.host = host;
        ctrl = new Socket();
        ctrl.connect(new InetSocketAddress(host, port), 8000);
        ctrl.setSoTimeout(15000);
        in = new BufferedInputStream(ctrl.getInputStream());
        out = ctrl.getOutputStream();

        expect("220");
        // 空账号走 anonymous：某些固件只接受 root，某些只接受匿名，两条都试
        String u = (user == null || user.trim().isEmpty()) ? "anonymous" : user;
        cmd("USER " + u, "230", "331");
        if (lastReply.startsWith("331")) {
            cmd("PASS " + (pass == null ? "" : pass), "230");
        }
        cmd("TYPE I", "200");
        detectMode();
    }

    /**
     * 决定用哪种数据连接。
     *
     * AUTO 时**必须优先探测 PASV**：PORT 命令任何服务端都会回 200（它只是记下地址），
     * 探测不出"服务端连不回来"这种失败；而 PASV 返回 227 就证明被动模式可用。
     * 支持 PASV 的服务端也支持 PORT，所以 PASV 优先是更安全的一侧。
     */
    private void detectMode() {
        if (wantMode != MODE_AUTO) {
            activeMode = wantMode;
            return;
        }
        try {
            cmd("PASV", "227");
            activeMode = MODE_PASV;
        } catch (IOException e) {
            activeMode = MODE_PORT;
        }
    }

    public boolean isConnected() {
        return ctrl != null && ctrl.isConnected() && !ctrl.isClosed();
    }

    /** 建远端目录；已存在视为成功 */
    public boolean mkdir(String dir) {
        try {
            String r = cmd("MKD " + dir, "257", "250", "521", "550");
            return r.startsWith("257") || r.startsWith("250") || r.startsWith("521") || r.startsWith("550");
        } catch (IOException e) {
            return false;
        }
    }

    public void cwd(String dir) throws IOException {
        cmd("CWD " + dir, "250");
    }

    public void close() {
        try {
            if (out != null) out.write("QUIT\r\n".getBytes("UTF-8"));
        } catch (IOException ignored) {
        }
        try {
            if (ctrl != null) ctrl.close();
        } catch (IOException ignored) {
        }
        ctrl = null;
    }

    /** 上传一个文件（覆盖写） */
    public void put(String remote, byte[] data) throws IOException {
        DataLink dl = beginData();
        try {
            cmd("STOR " + remote, "150", "125");
            Socket s = takeData(dl);
            try {
                OutputStream o = s.getOutputStream();
                o.write(data);
                o.flush();
            } finally {
                closeQuietly(s);
            }
            expect("226", "250");
        } finally {
            dl.close();
        }
    }

    /** 下载一个文件；不存在返回 null */
    public byte[] get(String remote) throws IOException {
        DataLink dl = beginData();
        try {
            String r = cmd("RETR " + remote, "150", "125", "550", "450");
            if (!(r.startsWith("150") || r.startsWith("125"))) {
                return null;
            }
            Socket s = takeData(dl);
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try {
                InputStream di = s.getInputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = di.read(b)) > 0) buf.write(b, 0, n);
            } finally {
                closeQuietly(s);
            }
            expect("226", "250");
            return buf.toByteArray();
        } finally {
            dl.close();
        }
    }

    /** 删除远端文件；不存在也返回 true（幂等） */
    public boolean delete(String remote) throws IOException {
        String r = cmd("DELE " + remote, "250", "550", "450");
        return r.startsWith("250");
    }

    /** 远端文件是否存在（用 SIZE 判定，不依赖 LIST 文本格式） */
    public boolean exists(String remote) throws IOException {
        String r = cmd("SIZE " + remote, "213", "550", "450");
        return r.startsWith("213");
    }

    /** 远端文件字节数；不存在返回 -1 */
    public long size(String remote) throws IOException {
        String r = cmd("SIZE " + remote, "213", "550", "450");
        if (!r.startsWith("213")) return -1;
        try {
            return Long.parseLong(r.substring(4).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** SITE CHMOD 赋权限；该仪表固件不支持（一律 500），返回 false 属预期 */
    public boolean chmod(int octalMode, String remote) {
        try {
            String r = cmd("SITE CHMOD " + Integer.toOctalString(octalMode) + " " + remote, "200", "250", "500", "502");
            return r.startsWith("200") || r.startsWith("250");
        } catch (IOException e) {
            return false;
        }
    }

    // ---------------- 内部：数据连接 ----------------

    /** 一条待建立的数据连接：PASV 已连好 Socket，PORT 还在等对端回连 */
    private static final class DataLink {
        Socket sock;
        ServerSocket listen;

        void close() {
            if (sock != null) FtpClient.closeQuietly(sock);
            if (listen != null) FtpClient.closeQuietly(listen);
            sock = null;
            listen = null;
        }
    }

    private DataLink beginData() throws IOException {
        DataLink dl = new DataLink();
        if (activeMode == MODE_PASV) {
            String r = cmd("PASV", "227");
            int a = r.lastIndexOf('('), b = r.lastIndexOf(')');
            String body = (a >= 0 && b > a) ? r.substring(a + 1, b) : r;
            String[] p = body.split(",");
            if (p.length < 6) throw new IOException("PASV 应答异常: " + r);
            String ip = p[0].trim() + "." + p[1].trim() + "." + p[2].trim() + "." + p[3].trim();
            int po;
            try {
                po = Integer.parseInt(p[4].trim()) * 256 + Integer.parseInt(p[5].trim());
            } catch (NumberFormatException e) {
                throw new IOException("PASV 端口异常: " + r);
            }
            // 有些 FTP 在 NAT/多网卡下回 0.0.0.0 或回环地址，这时用控制连接的对端地址
            if (ip.startsWith("0.") || ip.startsWith("127.")) ip = host;
            Socket s = new Socket();
            s.connect(new InetSocketAddress(ip, po), 8000);
            s.setSoTimeout(20000);
            dl.sock = s;
            return dl;
        }

        // PORT 主动：车机开临时端口，把 172.20.1.x 报给仪表
        String local = localEthIp();
        if (local == null) {
            throw new IOException("车机未取到 172.20.1.x 地址，主动模式（PORT）不可用");
        }
        ServerSocket ds = new ServerSocket(0, 1, InetAddress.getByName(local));
        ds.setSoTimeout(20000);
        int p = ds.getLocalPort();
        String[] ip = local.split("\\.");
        String portCmd = "PORT " + ip[0] + "," + ip[1] + "," + ip[2] + "," + ip[3]
                + "," + (p / 256) + "," + (p % 256);
        try {
            cmd(portCmd, "200");
        } catch (IOException e) {
            closeQuietly(ds);
            throw e;
        }
        dl.listen = ds;
        return dl;
    }

    private Socket takeData(DataLink dl) throws IOException {
        if (dl.sock != null) return dl.sock;
        Socket s = dl.listen.accept();
        s.setSoTimeout(20000);
        return s;
    }

    private String cmd(String line, String... okPrefix) throws IOException {
        send(line);
        String r = readReply();
        for (String p : okPrefix) {
            if (r.startsWith(p)) return r;
        }
        throw new IOException(line.split(" ")[0] + " → " + r.trim());
    }

    private void expect(String... okPrefix) throws IOException {
        String r = readReply();
        for (String p : okPrefix) {
            if (r.startsWith(p)) return;
        }
        throw new IOException("期望 " + okPrefix[0] + " 实际 " + r.trim());
    }

    private void send(String line) throws IOException {
        out.write((line + "\r\n").getBytes("UTF-8"));
        out.flush();
    }

    /** 读一条（可能多行）应答；多行应答以 "ddd-" 开头、"ddd " 结束 */
    private String readReply() throws IOException {
        String first = readLine();
        if (first == null) throw new IOException("FTP 连接已关闭");
        if (first.length() >= 4 && first.charAt(3) == '-') {
            String code = first.substring(0, 3);
            String line;
            while ((line = readLine()) != null) {
                if (line.startsWith(code + " ")) {
                    first = line;
                    break;
                }
            }
        }
        lastReply = first;
        return first;
    }

    private String readLine() throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
        }
        if (c == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }
}
