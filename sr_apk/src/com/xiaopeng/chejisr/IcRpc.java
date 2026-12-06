package com.xiaopeng.chejisr;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;

/**
 * 仪表管理通道 RPC（30510）——固件自带的远程命令执行接口。
 *
 * 帧格式（大端）：
 *   uint16 service=257, uint16 method=529, uint32 len=body+8,
 *   uint16 magic=32369(0x7E71), uint16 ver=1, byte[4]={1,0,0,0}, body(protobuf)
 * body：field1 = varint(0x7E710001) 的嵌套消息；field2 = "shell"；field2 = 命令文本。
 * 响应同帧头（尾四字节 {1,0,128,0}），body 内 field2 的内层 string 拼接即命令输出。
 *
 * 可用性事实（来自已跑通的仪表助手实测）：
 *   - 车机 App 直连 30510 有时会「连得上、帧正确、但返回 0 字节」→ 必须判为失败；
 *   - 由车机 shell（uid=shell）发起的连接则稳定有响应（助手靠本地 adb 起 nc 中继）。
 * 所以这里把「空响应」当成异常，探活必须真的看到命令回显。
 */
public final class IcRpc {
    public static final int PORT = 30510;
    /**
     * 30510 单条命令长度上限。
     *
     * 固件对长度非常敏感：实测 25 字符（`sh /data/sr/srboot.sh &`）稳定，
     * 350 字符的 for/proc 循环会被截断或直接不执行，**更糟的是会把通道堵住** ——
     * 截断后的半条命令卡在那里，后续连接要么超时、要么拿到空 body。
     * 所以上限收到 240（留出 "mkdir -p /data/sr" 这类短命令的余量），
     * 超过就当场抛错，绝不把长命令塞进去。长活一律写成仪表上的脚本，发短命令调用。
     */
    private static final int CMD_MAX = 240;

    /**
     * 30510 是单会话的管理通道，固件不保证并发：两条命令同时打进去，
     * 常见结果是其中一条超时、甚至两条都堵住（表现为「连得上但不回显」）。
     * 这里用全局锁把「一次一条」串起来 —— 自动拉起（后台自愈线程）、
     * 用户点「立即拉起」、部署流程可能同时触发，必须串行。
     */
    private static final Object CH_LOCK = new Object();

    private final String icIp;

    public IcRpc(String icIp) {
        this.icIp = (icIp == null || icIp.isEmpty()) ? "172.20.1.40" : icIp;
    }

    /**
     * 探活：发 echo IC_OK，**必须**在回包里看到 IC_OK 才算可用。
     *
     * 只判「没抛异常」是不够的：固件会在某些来源上返回合法帧头 + 空 body，
     * 以前那样会把 30510 判成可用、进而误报「已立即拉起」。
     */
    public boolean probe() {
        try {
            String out = exec("echo IC_OK");
            return out != null && out.contains("IC_OK");
        } catch (Exception e) {
            return false;
        }
    }

    /** 探测并返回一行状态说明（供界面显示原因，不抛异常） */
    public String probeDetail() {
        try {
            String out = exec("echo IC_OK");
            if (out != null && out.contains("IC_OK")) return "可用";
            return "返回不含 IC_OK（" + (out == null ? "null" : out.trim().length() + " 字节") + "）";
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + " " + (t.getMessage() == null ? "" : t.getMessage());
        }
    }

    public String exec(String cmd) throws IOException {
        return execVia(icIp, PORT, cmd, false);
    }

    /**
     * 发射后不管：给「没有 stdout」的命令用（`sh xxx.sh &`、`sed -i`、`mount`）。
     *
     * 30510 的回包内容就是命令 stdout。实测 `echo` 有回显、
     * `sh -c 'echo ...; ls ...'` 也有回显，只有 `sh srboot.sh &` 这类后台命令
     * 回「合法帧头 + 空 body」—— 命令其实执行了，只是没东西可回。
     * 以前一律抛异常，导致「拉起失败」「停进程失败」等一堆误报。
     * 探活 probe() 仍走 exec() 的严格判定，保证「通道真的能回显」才叫可用。
     */
    public String execFireAndForget(String cmd) throws IOException {
        return execVia(icIp, PORT, cmd, true);
    }

    public static String execVia(String host, int port, String cmd) throws IOException {
        return execVia(host, port, cmd, false);
    }

    private static String execVia(String host, int port, String cmd, boolean allowEmpty)
            throws IOException {
        if (cmd == null || cmd.length() > CMD_MAX) {
            throw new IOException("命令过长（" + (cmd == null ? 0 : cmd.length())
                    + " 字符 > 30510 上限 " + CMD_MAX + "）：长命令会截断并堵住通道，"
                    + "请改写成仪表上的脚本再发短命令调用");
        }
        // 串行：同一时刻只允许一条命令在 30510 上跑（见 CH_LOCK 注释）
        synchronized (CH_LOCK) {
            return execLocked(host, port, cmd, allowEmpty);
        }
    }

    private static String execLocked(String host, int port, String cmd, boolean allowEmpty)
            throws IOException {
        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        inner.write(8);
        varint(inner, 1L + 2121334784L);         // 0x7E710001

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        field(body, 1, inner.toByteArray());
        field(body, 2, "shell".getBytes("UTF-8"));
        field(body, 2, cmd.getBytes("UTF-8"));

        Socket socket = new Socket();
        try {
            try {
                String local = FtpClient.localEthIp();
                if (local != null) socket.bind(new InetSocketAddress(local, 0));
            } catch (IOException e) {
                socket = new Socket();
            }
            socket.connect(new InetSocketAddress(host, port), 4000);
            // 12 s：够 remount rw→sed→ro 这种最长的兜底命令（实测 3~5 s），
            // 又不至于让「通道卡住」时把调用方堵太久。
            socket.setSoTimeout(12000);

            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeShort(257);
            out.writeShort(529);
            out.writeInt(body.size() + 8);
            out.writeShort(32369);
            out.writeShort(1);
            out.write(new byte[]{1, 0, 0, 0});
            body.writeTo(out);
            out.flush();

            DataInputStream in = new DataInputStream(socket.getInputStream());
            int s1 = in.readUnsignedShort();
            int s2 = in.readUnsignedShort();
            int len = in.readInt();
            int s3 = in.readUnsignedShort();
            int s4 = in.readUnsignedShort();
            int b0 = in.readUnsignedByte();
            int b1 = in.readUnsignedByte();
            int b2 = in.readUnsignedByte();
            int b3 = in.readUnsignedByte();

            if (s1 == 257 && s2 == 529 && s3 == 32369 && s4 == 1
                    && b0 == 1 && b1 == 0 && b2 == 128 && b3 == 0
                    && len >= 8 && len <= 65528) {
                byte[] resp = new byte[len - 8];
                in.readFully(resp);
                String text = decodeOutput(resp);
                if (text.isEmpty() && !allowEmpty) {
                    throw new IOException("空响应(帧头合法 len=" + len + ")");
                }
                return text;
            }
            throw new IOException("management_response rc=" + b3 + " type=" + b2);
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void varint(ByteArrayOutputStream out, long v) {
        while (v > 127) {
            out.write((int) (v & 127) | 128);
            v >>>= 7;
        }
        out.write((int) v);
    }

    private static void field(ByteArrayOutputStream out, int num, byte[] data) {
        varint(out, (long) num * 8 + 2);
        varint(out, data.length);
        out.write(data, 0, data.length);
    }

    private static long readVarint(byte[] b, int[] pos) {
        long v = 0;
        for (int i = 0; i < 64; i += 7) {
            if (pos[0] >= b.length) break;
            int x = b[pos[0]++] & 0xFF;
            v |= (long) (x & 127) << i;
            if ((x & 128) == 0) return v;
        }
        return v;
    }

    private static byte[] skipField(byte[] b, int[] pos, int wireType) {
        if (wireType == 0) {
            readVarint(b, pos);
            return new byte[0];
        }
        long len = wireType == 2 ? readVarint(b, pos) : wireType == 1 ? 8 : wireType == 5 ? 4 : -1;
        if (len < 0 || len > b.length - pos[0]) return new byte[0];
        int start = pos[0];
        pos[0] += (int) len;
        return Arrays.copyOfRange(b, start, pos[0]);
    }

    private static String decodeOutput(byte[] b) {
        StringBuilder sb = new StringBuilder();
        int[] pos = {0};
        while (pos[0] < b.length) {
            long tag = readVarint(b, pos);
            int fieldNum = (int) (tag >>> 3);
            int wireType = (int) (tag & 7);
            byte[] val = skipField(b, pos, wireType);
            if (fieldNum == 2 && wireType == 2) {
                int[] p2 = {0};
                while (p2[0] < val.length) {
                    long t2 = readVarint(val, p2);
                    int wt2 = (int) (t2 & 7);
                    byte[] s = skipField(val, p2, wt2);
                    if (wt2 == 2) {
                        try {
                            sb.append(new String(s, "UTF-8"));
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }
        return sb.toString();
    }
}
