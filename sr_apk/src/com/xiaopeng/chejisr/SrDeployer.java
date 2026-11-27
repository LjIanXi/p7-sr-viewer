package com.xiaopeng.chejisr;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;

/**
 * 仪表侧 SR 脚本的部署与还原（一键）。
 *
 * 通道（与已跑通的「P7 仪表助手」完全一致）：
 *   FTP 172.20.1.40:2221，root / 空密码，chroot 在 /data，PASV 优先；
 *   命令执行走仪表固件自带的 30510 管理通道（免 shell）。
 *
 * 与仪表助手的共存约定（这是重点）：
 *   1. 脚本放 /data/sr/ ，不放 /data/p7assist/ 里面 ——
 *      助手「一键卸载」执行的是 `rm -rf /data/p7assist`，放里面会被连带删掉。
 *   2. 自启首选写 /etc/rc.d/rc.local 自己的一行，指向 /data/sr/srboot.sh；
 *      助手的 install/uninstall-autostart.sh 只 grep 自己的 p7assist/p7boot.sh 标记，
 *      不会动我们这行，所以助手重装/卸载都不影响 SR 自启。
 *   3. 同时（尽力）往 p7assist/p7boot.sh 追加一行做双保险 —— 万一 rc.local 没写成功
 *      （30510 不可用），只要助手在，SR 也会跟着它启动。还原时两处都清。
 *
 * 30510 不可用时：文件照传，自启靠重启仪表生效；还原也能把文件删干净（不会再启动），
 * 只是仪表上残留的进程要等重启才消失。
 */
public final class SrDeployer {

    /** FTP 相对路径（仪表 chroot 在 /data） */
    public static final String REMOTE_DIR = "sr/";
    /** 仪表绝对路径 */
    public static final String LOCAL_DIR = "/data/sr";
    /** FTP 用的目录名（不带结尾斜杠） */
    private static final String DIR_NAME = "sr";

    public static final String P7BOOT = "p7assist/p7boot.sh";
    public static final String P7BOOT_BAK = "p7assist/p7boot.sh.srbak";
    public static final String RC_LOCAL = "/etc/rc.d/rc.local";

    public static final String ASSET_DIR = "sr_probe";

    /**
     * 自启行做成「一条自带注释」的完整行：
     *   [ -f /data/sr/srboot.sh ] && sh /data/sr/srboot.sh >/dev/null 2>&1 &  # 车机SR 开机自启（勿删）
     * 这样 grep 路径就能把整行（含注释）一次删干净，不用再单独处理注释行 ——
     * 仪表 shell 是 busybox，中文字符串做 grep 匹配容易受 locale 影响，能少一处是一处。
     *
     * 末尾的 & 是硬要求：`A && B &` 在 POSIX 里是 `(A && B) &`，异步列表退出码恒为 0。
     * 所以 /data/sr/srboot.sh 不存在、或它自己语法错误，都不会让 p7boot.sh 在 set -e
     * 下中途退出（那会连带干掉它后面所有自启项）。重定向则是不继承 p7boot 的输出通道。
     */
    public static final String BOOT_LINE =
            "[ -f /data/sr/srboot.sh ] && sh /data/sr/srboot.sh >/dev/null 2>&1 &  # 车机SR 开机自启（勿删）";
    /** 判断标志：行里出现这个路径就说明是我们装的 */
    public static final String MARK = "/data/sr/srboot.sh";
    /** 旧版（寄生在 p7assist/probe 下，两行格式）的标记，部署/还原时一并清掉 */
    public static final String MARK_LEGACY = "SR 链路开机自启";

    /** 投送清单（顺序敏感：srframe 依赖 srparse） */
    public static final String[] FILES = {
            "srparse.awk", "srframe.sh", "srstream.sh", "srboot.sh",
            "srwatch.sh", "srbootinstall.sh", "srbootuninstall.sh",
            // 事件驱动取数（P1 原型）：srmon.on 存在时 srboot 优先用这两个
            "srmon.awk", "srmon.sh",
            // 常驻取数（P2）：Go 交叉编译的 ARM 二进制 + 启动包装
            "srfwd", "srfwd.sh"
    };

    private static final Charset UTF8 = Charset.forName("UTF-8");

    public interface Sink {
        void log(String line);
    }

    public static final class Result {
        public final boolean ok;
        public final String summary;
        public final boolean needReboot;

        Result(boolean ok, String summary, boolean needReboot) {
            this.ok = ok;
            this.summary = summary;
            this.needReboot = needReboot;
        }
    }

    /** 读脚本资产的方式；正式运行读 APK assets，测试可注入内存数据 */
    public interface AssetReader {
        byte[] read(String name) throws IOException;
    }

    private final Context ctx;
    private final AssetReader assets;

    public SrDeployer(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.assets = new AssetReader() {
            @Override
            public byte[] read(String name) throws IOException {
                return SrDeployer.this.readAsset(name);
            }
        };
    }

    /** 测试用：不依赖 Android Context */
    SrDeployer(AssetReader reader) {
        this.ctx = null;
        this.assets = reader;
    }

    // ---------------- 一键部署 ----------------

    public Result deploy(String host, int port, String user, String pass, int ftpMode,
                         int recvPort, Sink sink) {
        sink.log("仪表 FTP：" + host + ":" + port + "（账号 " + (user == null || user.isEmpty() ? "anonymous" : user) + "）");

        FtpClient ftp;
        try {
            ftp = open(host, port, user, pass, ftpMode, sink);
        } catch (IOException e) {
            sink.log("失败：" + e.getMessage());
            return new Result(false, "连接仪表 FTP 失败：" + e.getMessage(), false);
        }
        try {
            // 1) 备份 p7boot.sh（只在真存在时备份，避免用空内容覆盖掉好备份）
            byte[] boot = null;
            try {
                boot = ftp.get(P7BOOT);
            } catch (IOException e) {
                sink.log("读取 p7boot.sh 失败：" + e.getMessage());
            }
            if (boot == null) {
                sink.log("提示：仪表上没有 " + P7BOOT + "（仪表助手未安装），自启只能走 rc.local");
            } else {
                sink.log("p7boot.sh 已读取，" + boot.length + " 字节");
                saveLocalBackup(boot);
            }

            // 2) 先停掉旧进程。正在运行的 srfwd 是 ELF 文件，FTP 直接覆盖会返回 553，
            //    而且旧进程会继续往车机推帧，造成双份数据。
            Shell sh0 = pickShell(host, ctx, sink);
            if (sh0 != null) {
                try {
                    sh0.exec(killAllCmd() + "sleep 1");
                    sink.log("已停止仪表上的旧取数进程");
                } catch (Exception e) {
                    sink.log("停旧进程失败（改用「先删后传」兜底）：" + e.getMessage());
                }
            }

            // 3) 投送脚本到 /data/sr/，逐个回读校验（文档要求的 STOR→RETR→MD5 比对）
            int badFiles = 0;
            for (String name : FILES) {
                byte[] data = assets.read(name);
                try {
                    // 先删后传：即使有进程还拿着旧文件，unlink 后路径也空出来了
                    ftp.delete(REMOTE_DIR + name);
                } catch (IOException ignored) {
                }
                ftp.put(REMOTE_DIR + name, data);
                ftp.chmod(0755, REMOTE_DIR + name);
                byte[] back = null;
                try {
                    back = ftp.get(REMOTE_DIR + name);
                } catch (IOException e) {
                    sink.log("回读 " + name + " 失败：" + e.getMessage());
                }
                boolean same = back != null && java.util.Arrays.equals(back, data);
                if (!same) badFiles++;
                sink.log("投送 " + name + "（" + data.length + " 字节）" + (same ? " 回读一致" : " 回读不一致"));
            }
            // 车机实际监听端口写进仪表，避免 7000 被同类程序占用后仪表仍连 7000
            if (recvPort > 0) {
                byte[] pb = String.valueOf(recvPort).getBytes(UTF8);
                ftp.put(REMOTE_DIR + "port", pb);
                byte[] pbBack = ftp.get(REMOTE_DIR + "port");
                boolean ok = pbBack != null && java.util.Arrays.equals(pb, pbBack);
                sink.log("下发车机监听端口 " + recvPort + (ok ? "（回读一致）" : "（回读不一致）"));
                if (!ok) badFiles++;
            }
            // 取数模式开关：APK 里带了 srmon.on 就下发到仪表（空文件），srboot.sh 见到它
            // 就改用 gdbus monitor 事件驱动取数；不带则保持现有模式不动。
            try {
                byte[] on = assets.read("srmon.on");
                ftp.put(REMOTE_DIR + "srmon.on", on);
                sink.log("已启用事件驱动取数（srmon.on，srmon.sh + gdbus monitor）");
            } catch (Exception ignore) {
                sink.log("未下发 srmon.on（保持当前取数模式）");
            }
            sink.log("脚本投送完成：" + (FILES.length - badFiles) + "/" + FILES.length + " → " + LOCAL_DIR);
            if (badFiles > 0) {
                return new Result(false, "有 " + badFiles + " 个脚本回读校验不一致，部署中止", false);
            }

            // 4) 拉起 + 装自启（复用前面已有的执行通道，不再重复探活）
            Shell sh = sh0;
            boolean mgmt = sh != null;
            boolean live = false;
            boolean rcOk = false;

            if (mgmt) {
                sink.log("执行通道 " + sh.name() + "，装自启并立即拉起 ...");
                try {
                    String out = sh.exec("sh " + LOCAL_DIR + "/srbootinstall.sh; echo SRINST_DONE");
                    sink.log("装自启：" + oneLine(out));
                    rcOk = out != null && out.contains("SRINST_DONE");
                } catch (Exception e) {
                    sink.log("装自启失败：" + e.getMessage());
                }
                try {
                    // srboot 在 fwd 模式下会阻塞等 20 s 健康检查，放到后台跑，
                    // 否则 30510 的 15 s 超时会让这一步"假失败"。
                    String out = sh.exec("setsid sh " + LOCAL_DIR + "/srboot.sh >"
                            + LOCAL_DIR + "/log/boot.out 2>&1 < /dev/null & "
                            + "sleep 4; " + procAuditCmd());
                    sink.log("拉起返回：" + oneLine(out));
                    live = out != null && out.contains("SRPROC_") && !out.contains("SRPROC_0");
                    if (!live) sink.log("进程数为 0，可能在等 D-Bus（约 60s 内会自行重试）");
                } catch (Exception e) {
                    sink.log("拉起失败：" + e.getMessage());
                }
            } else {
                sink.log("无命令执行通道（30510 与本地 adb 均不可用），自启改由 p7boot.sh 兜底，需重启仪表生效");
            }

            // 4) p7boot.sh 兜底追加（30510 通了也追加：rc.local 万一没写成功还有它）
            boolean bootOk = false;
            if (boot != null) {
                String txt = new String(boot, UTF8);
                // 按整行精确比对，而不是"含 MARK 就跳过"：
                // 老版本那行没有 >/dev/null 2>&1，只判 MARK 的话已经部署过的仪表
                // 永远升不到新格式（30510 不通时 srbootinstall.sh 也跑不到，只有这条路）。
                boolean upToDate = false;
                for (String ln : txt.split("\n", -1)) {
                    if (ln.trim().equals(BOOT_LINE.trim())) { upToDate = true; break; }
                }
                if (upToDate) {
                    sink.log("p7boot.sh 自启入口已是最新，跳过");
                    bootOk = true;
                } else {
                    String cleaned = stripAutostart(txt);      // 清掉旧版标记 / 旧格式行
                    String nl = cleaned.endsWith("\n") ? "" : "\n";
                    String appended = cleaned + nl + BOOT_LINE + "\n";
                    try {
                        ftp.put(P7BOOT, appended.getBytes(UTF8));
                        sink.log(txt.contains(MARK)
                                ? "已把 p7boot.sh 的旧自启行替换为新格式（兜底）"
                                : "已追加 SR 自启入口到 p7boot.sh（兜底）");
                        bootOk = true;
                    } catch (IOException e) {
                        sink.log("写 p7boot.sh 失败，回滚原文：" + e.getMessage());
                        try {
                            ftp.put(P7BOOT, boot);
                            sink.log("已回滚 p7boot.sh 原文");
                        } catch (IOException e2) {
                            sink.log("回滚也失败，p7boot.sh 可能不完整：" + e2.getMessage());
                        }
                    }
                }
            }

            // 5) 校验
            StringBuilder bad = new StringBuilder();
            for (String name : FILES) {
                if (ftp.size(REMOTE_DIR + name) <= 0) bad.append(name).append(' ');
            }
            if (boot != null && bootOk) {
                byte[] nb = ftp.get(P7BOOT);
                if (nb == null || !new String(nb, UTF8).contains(MARK)) bad.append("p7boot.sh(未落盘) ");
            }
            if (bad.length() > 0) {
                return new Result(false, "校验未通过：" + bad.toString().trim(), false);
            }
            sink.log("校验通过：" + FILES.length + " 个脚本在位"
                    + (mgmt ? "，30510 已执行" : "，30510 未执行"));

            ftp.close();
            String summary;
            if (live) {
                summary = "部署完成，链路已立即拉起（自启：" + (rcOk ? "rc.local" : "p7boot.sh") + "）";
            } else if (mgmt) {
                summary = "部署完成，已执行拉起但未见进程（可能仍在等 D-Bus），重启仪表可兜底";
            } else {
                summary = "部署完成，需重启仪表生效";
            }
            return new Result(true, summary, !live);

        } catch (IOException e) {
            sink.log("失败：" + e.getMessage());
            return new Result(false, "部署失败：" + e.getMessage(), false);
        } finally {
            ftp.close();
        }
    }

    // ---------------- 一键还原 ----------------

    public Result restore(String host, int port, String user, String pass, int ftpMode, Sink sink) {
        FtpClient ftp;
        try {
            ftp = open(host, port, user, pass, ftpMode, sink);
        } catch (IOException e) {
            sink.log("失败：" + e.getMessage());
            return new Result(false, "连接仪表 FTP 失败：" + e.getMessage(), false);
        }
        try {
            Shell sh = pickShell(host, ctx, sink);
            boolean mgmt = sh != null;
            boolean stopped = false;

            if (mgmt) {
                sink.log("执行通道 " + sh.name() + "，停进程 + 卸自启 ...");
                try {
                    // 先卸自启（否则 p7watch 类看门狗会把它拉回来），再停进程，最后删目录。
                    // 停进程必须用 killAllCmd（扫 /proc 精确匹配）：
                    // ps | grep 路径在仪表上永远匹配不到，以前就是这里漏杀，导致
                    // 还原后 srfwd 仍在后台往车机推数据。
                    String out = sh.exec("sh " + LOCAL_DIR + "/srbootuninstall.sh >/dev/null 2>&1; "
                            + killAllCmd() + "sleep 1; " + rmAllCmd() + "; "
                            + "if [ -f " + LOCAL_DIR + "/srstream.sh ]; then echo SR_STILL; else echo SR_GONE; fi; "
                            + procAuditCmd());
                    sink.log("还原返回：" + oneLine(out));
                    boolean filesGone = out != null && out.contains("SR_GONE");
                    int leftProc = procCount(out);
                    if (leftProc > 0) {
                        sink.log("警告：仍有 " + leftProc + " 个取数进程未退出，再杀一次 ...");
                        String again = sh.exec(killAllCmd() + "sleep 1; " + procAuditCmd());
                        sink.log("复检：" + oneLine(again));
                        leftProc = procCount(again);
                    }
                    stopped = filesGone && leftProc == 0;
                    if (!stopped) {
                        sink.log("还原不完全：文件" + (filesGone ? "已删" : "残留")
                                + "，进程残留 " + (leftProc < 0 ? "未知" : leftProc) + " 个");
                    }
                } catch (Exception e) {
                    sink.log("停进程失败（不影响文件还原）：" + e.getMessage());
                }
            } else {
                sink.log("无命令执行通道，只能删文件；已跑起来的进程要等重启才停");
            }

            // 还原 p7boot.sh：只删自己加的两行，不动其他内容
            byte[] boot = null;
            try {
                boot = ftp.get(P7BOOT);
            } catch (IOException ignored) {
            }
            if (boot != null) {
                String txt = new String(boot, UTF8);
                if (containsAnyMark(txt)) {
                    ftp.put(P7BOOT, stripAutostart(txt).getBytes(UTF8));
                    sink.log("已从 p7boot.sh 移除 SR 自启入口");
                } else {
                    sink.log("p7boot.sh 无 SR 自启入口，无需改写");
                }
                byte[] nb = ftp.get(P7BOOT);
                if (nb != null && containsAnyMark(new String(nb, UTF8))) {
                    return new Result(false, "p7boot.sh 仍有 SR 自启入口，还原不完整", false);
                }
            } else {
                sink.log("未取到 p7boot.sh，跳过自启还原");
            }

            // 删投送的脚本（30510 不可用时也能让「不再自启」成立：启动行判断 -f 失败）
            int del = 0;
            for (String name : FILES) {
                if (ftp.delete(REMOTE_DIR + name)) del++;
            }
            sink.log("已删除脚本 " + del + "/" + FILES.length + " 个");
            // 端口配置与探针残留
            ftp.delete(REMOTE_DIR + "port");
            ftp.delete(REMOTE_DIR + ".wtest");
            // 清掉旧版残留（早期部署在 p7assist/probe/）
            for (String name : FILES) {
                ftp.delete("p7assist/probe/" + name);
            }

            StringBuilder left = new StringBuilder();
            for (String name : FILES) {
                if (ftp.size(REMOTE_DIR + name) >= 0) left.append(name).append(' ');
            }
            ftp.close();
            if (left.length() > 0) {
                return new Result(false, "仍有文件残留：" + left.toString().trim(), true);
            }
            if (mgmt && !stopped) {
                return new Result(false, "文件已删，但仪表侧仍有取数进程在跑，请重启仪表后确认", true);
            }
            return new Result(true,
                    stopped ? "还原完成：文件已清空、进程已停止、自启已移除"
                            : "还原完成：文件已清空（不会再自启）；已运行的进程需重启仪表才停",
                    !stopped);

        } catch (IOException e) {
            sink.log("失败：" + e.getMessage());
            return new Result(false, "还原失败：" + e.getMessage(), false);
        } finally {
            ftp.close();
        }
    }

    // ---------------- 状态检测 ----------------

    /** 返回「已部署 / 未部署 / 部分部署」及明细，供设置页显示 */
    public String status(String host, int port, String user, String pass, int ftpMode) {
        FtpClient ftp = new FtpClient();
        ftp.setMode(ftpMode);
        String modeName = "未连接";
        try {
            ftp = connectReadOnly(host, port, user, pass, ftpMode);
            modeName = ftp.activeModeName();
            int present = 0;
            StringBuilder miss = new StringBuilder();
            for (String name : FILES) {
                if (ftp.size(REMOTE_DIR + name) >= 0) present++;
                else miss.append(name).append(' ');
            }
            boolean bootMark = false;
            try {
                byte[] boot = ftp.get(P7BOOT);
                if (boot != null) bootMark = containsAnyMark(new String(boot, UTF8));
            } catch (IOException ignored) {
            }
            ftp.close();

            // rc.local 只能通过 30510 读（FTP chroot 在 /data）
            String rcState = "未知";
            IcRpc rpc = new IcRpc(host);
            String mgmt = rpc.probeDetail();
            Shell sh = null;
            if ("可用".equals(mgmt)) {
                sh = rpcShell(rpc);
            } else if (LocalAdb.connected()) {
                // 已经授权过就直接用，不在状态检测里触发新的授权弹框
                sh = adbShell();
                mgmt = "不可用（走本地 adb）";
            }
            if (sh != null) {
                try {
                    String out = sh.exec("grep -c '" + LOCAL_DIR + "/srboot.sh' " + RC_LOCAL + " 2>/dev/null");
                    String n = lastIntLine(out);
                    rcState = (n != null && !"0".equals(n)) ? "已装" : "未装";
                } catch (Exception e) {
                    rcState = "读取失败";
                }
            }

            boolean rcInstalled = "已装".equals(rcState);
            boolean auto = bootMark || rcInstalled;
            // 自启有两条路：rc.local（系统级）和 p7boot.sh（仪表助手级）。
            // 只要有一条在，重启就能起来；以前把两者混着报成"自启 rc.local 未装"，
            // 看起来像没装自启，其实 p7boot 那条是好的。
            String autoTxt;
            if (bootMark && rcInstalled) autoTxt = "已装（rc.local+p7boot）";
            else if (bootMark) autoTxt = "已装（p7boot）";
            else if (rcInstalled) autoTxt = "已装（rc.local）";
            else if ("未知".equals(rcState) || "读取失败".equals(rcState)) autoTxt = rcState + "（无法确认）";
            else autoTxt = "未装";
            String state;
            if (present == FILES.length && auto) state = "已部署";
            else if (present == 0 && !auto) state = "未部署";
            else state = "部分部署";
            return state + "｜脚本 " + present + "/" + FILES.length
                    + "｜自启 " + autoTxt
                    + "｜FTP " + modeName + "｜30510 " + mgmt
                    + (miss.length() > 0 ? "｜缺：" + miss.toString().trim() : "");
        } catch (IOException e) {
            return "未连接｜" + modeName + "｜" + e.getMessage();
        } finally {
            ftp.close();
        }
    }

    // ---------------- 内部 ----------------

    /** 仪表命令执行通道：30510 直连优先，本地 adb 兜底 */
    private interface Shell {
        String name();

        String exec(String cmd) throws Exception;
    }

    private Shell rpcShell(final IcRpc rpc) {
        return new Shell() {
            @Override
            public String name() {
                return "30510";
            }

            @Override
            public String exec(String cmd) throws Exception {
                return rpc.exec(cmd);
            }
        };
    }

    private Shell adbShell() {
        return new Shell() {
            @Override
            public String name() {
                return "本地 adb";
            }

            @Override
            public String exec(String cmd) throws Exception {
                return LocalAdb.exec(cmd, 20000);
            }
        };
    }

    /**
     * 选一条能执行命令的通道。返回 null 表示两条都不通（只能靠重启仪表生效）。
     *
     * 顺序固定：先 30510（不需要任何授权、最快），再本地 adb（需要用户点一次允许）。
     * 本地 adb 只在 ctx 可用时尝试；测试环境 ctx 为 null 会跳过。
     */
    private Shell pickShell(String host, Context ctx, Sink sink) {
        IcRpc rpc = new IcRpc(host);
        if (rpc.probe()) {
            sink.log("执行通道：30510 直连可用");
            return rpcShell(rpc);
        }
        sink.log("30510 不可用（" + rpc.probeDetail() + "）");
        if (LocalAdb.connected()) {
            sink.log("执行通道：本地 adb（" + LocalAdb.state() + "）");
            return adbShell();
        }
        // 不在这里触发授权：等用户点屏幕可能要 3 分钟，会把部署流程卡死，
        // 而且用户不知道要抬头看屏幕。让他在面板上主动点「申请授权」。
        sink.log("本地 adb 未授权 —— 需要免重启生效时，先在面板点「申请授权」");
        return null;
    }

    /**
     * 建立一条「确实能传数据」的 FTP 连接。
     *
     * 真机上有两套都跑通过的组合，本机无法预知是哪种，所以 AUTO 时按
     * PASV → PORT、配置账号 → root/空 的顺序逐个试，并用 .wtest 写入+回读确认
     * 数据通道真的通（PASV 返回 227 不代表数据连接能建起来）：
     *   - P7Show SR（同类项目，已跑通）：PORT + YOUR_FTP_USER / YOUR_FTP_PASS
     *   - P7 仪表助手（已跑通）    ：PASV + root / 空密码
     */
    private FtpClient open(String host, int port, String user, String pass,
                           int ftpMode, Sink sink) throws IOException {
        int[] modes;
        if (ftpMode == FtpClient.MODE_AUTO) {
            modes = new int[]{FtpClient.MODE_PASV, FtpClient.MODE_PORT};
        } else {
            modes = new int[]{ftpMode};
        }

        String u0 = (user == null || user.trim().isEmpty()) ? "YOUR_FTP_USER" : user.trim();
        String p0 = pass == null ? "" : pass;
        // 只有还在用默认账号时才自动兜底 root/空；用户手填的账号不做替换
        String[][] creds = "YOUR_FTP_USER".equals(u0)
                ? new String[][]{{u0, p0}, {"root", ""}}
                : new String[][]{{u0, p0}};

        IOException last = null;
        for (int m : modes) {
            for (String[] c : creds) {
                FtpClient f = new FtpClient();
                f.setMode(m);
                String tag = (m == FtpClient.MODE_PASV ? "PASV" : "PORT") + " / " + c[0];
                try {
                    sink.log("连接 FTP ...（" + tag + "）");
                    f.connect(host, port, c[0], c[1]);
                    f.mkdir(DIR_NAME);
                    f.mkdir(DIR_NAME + "/log");
                    if (!writeTest(f)) throw new IOException("目录不可写（.wtest 回读不一致）");
                    sink.log("通道确认：" + f.activeModeName() + "，账号 " + c[0]);
                    return f;
                } catch (IOException e) {
                    last = e;
                    sink.log("不可用（" + tag + "）：" + e.getMessage());
                    f.close();
                }
            }
        }
        throw last == null ? new IOException("所有通道组合均失败") : last;
    }

    /** 可写性探针：写 .wtest → 回读逐字节比对（对应文档 2.5.1 第 3 步） */
    private boolean writeTest(FtpClient f) {
        byte[] probe = ("sr-probe " + System.currentTimeMillis()).getBytes(UTF8);
        try {
            f.put(REMOTE_DIR + ".wtest", probe);
            byte[] back = f.get(REMOTE_DIR + ".wtest");
            f.delete(REMOTE_DIR + ".wtest");
            return back != null && java.util.Arrays.equals(back, probe);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 只读场景的连接（状态检测用）：不建目录、不写探针，只验证能否登录。
     * 账号/模式同样做兜底，否则换一台车就可能误报「未连接」。
     */
    private FtpClient connectReadOnly(String host, int port, String user, String pass,
                                      int ftpMode) throws IOException {
        int[] modes = (ftpMode == FtpClient.MODE_AUTO)
                ? new int[]{FtpClient.MODE_PASV, FtpClient.MODE_PORT}
                : new int[]{ftpMode};
        String u0 = (user == null || user.trim().isEmpty()) ? "YOUR_FTP_USER" : user.trim();
        String p0 = pass == null ? "" : pass;
        String[][] creds = "YOUR_FTP_USER".equals(u0)
                ? new String[][]{{u0, p0}, {"root", ""}}
                : new String[][]{{u0, p0}};
        IOException last = null;
        for (int m : modes) {
            for (String[] c : creds) {
                FtpClient f = new FtpClient();
                f.setMode(m);
                try {
                    f.connect(host, port, c[0], c[1]);
                    // 控制连接通不代表数据连接能建起来（PASV 返回 227 也可能连不上）。
                    // 用一个必然不存在的文件做数据通道探活：550 → 正常返回 null，通道坏 → 抛异常。
                    try {
                        f.get(REMOTE_DIR + ".probe-read");
                    } catch (IOException de) {
                        throw new IOException("数据通道不可用：" + de.getMessage());
                    }
                    return f;
                } catch (IOException e) {
                    last = e;
                    f.close();
                }
            }
        }
        throw last == null ? new IOException("无法连接 FTP") : last;
    }

    /** 逐文件删除（不用 rm -rf，避免误伤同目录下的其他程序文件） */
    /**
     * 杀掉仪表上所有与 SR 相关的进程。
     *
     * 不能用 `ps | grep "$DIR/[s]xxx.sh"`：仪表上的 ps 不输出完整命令行，
     * 按路径匹配永远失败（曾经导致"还原后进程还在往车机推数据"），
     * 而且 grep 还会把"执行这条命令的父 shell"一起算进来。
     * 这里扫 /proc/PID/cmdline：脚本按 argv[1] 精确比对，二进制按路径前缀匹配。
     */
    static String killAllCmd() {
        String scripts = scriptArgPattern();
        return "for d in /proc/[0-9]*; do "
                + "p=${d#/proc/}; "
                + "a=$(tr '\\0' '\\n' < $d/cmdline 2>/dev/null | sed -n '2p'); "
                + "case \"$a\" in " + scripts + ") kill -9 $p 2>/dev/null;; esac; "
                + "c=$(tr '\\0' ' ' < $d/cmdline 2>/dev/null); "
                + "case \"$c\" in \"" + LOCAL_DIR + "/srfwd \"*) kill -9 $p 2>/dev/null;; esac; "
                + "done; ";
    }

    /** 统计残留进程数，输出 SRPROC_<n>，供还原后校验 */
    static String procAuditCmd() {
        String scripts = scriptArgPattern();
        return "n=0; for d in /proc/[0-9]*; do "
                + "a=$(tr '\\0' '\\n' < $d/cmdline 2>/dev/null | sed -n '2p'); "
                + "case \"$a\" in " + scripts + ") n=$((n+1));; esac; "
                + "c=$(tr '\\0' ' ' < $d/cmdline 2>/dev/null); "
                + "case \"$c\" in \"" + LOCAL_DIR + "/srfwd \"*) n=$((n+1));; esac; "
                + "done; echo SRPROC_$n";
    }

    private static String scriptArgPattern() {
        return LOCAL_DIR + "/srstream.sh|" + LOCAL_DIR + "/srmon.sh|"
                + LOCAL_DIR + "/srfwd.sh|" + LOCAL_DIR + "/srwatch.sh";
    }

    /** 从命令输出里解析 SRPROC_<n>，拿不到返回 -1 */
    static int procCount(String out) {
        if (out == null) return -1;
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("SRPROC_(\\d+)").matcher(out);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    static String rmAllCmd() {
        StringBuilder b = new StringBuilder("rm -f " + LOCAL_DIR + "/.wtest " + LOCAL_DIR + "/port "
                + LOCAL_DIR + "/.g.* " + LOCAL_DIR + "/.dbus_env "
                + LOCAL_DIR + "/srfwd.pid " + LOCAL_DIR + "/srfwd_sh.pid " + LOCAL_DIR + "/srwatch.pid");
        for (String name : FILES) b.append(' ').append(LOCAL_DIR).append('/').append(name);
        // 日志目录里有 srfwd.log / srwatch.log / *.out，rmdir 删不掉，必须 rm -rf
        b.append("; rm -rf ").append(LOCAL_DIR).append("/log");
        b.append("; rmdir ").append(LOCAL_DIR).append(" 2>/dev/null");
        return b.toString();
    }

    static boolean containsAnyMark(String txt) {
        return txt.contains(MARK) || txt.contains(MARK_LEGACY) || txt.contains("/probe/srboot.sh");
    }

    private static String oneLine(String s) {
        if (s == null) return "(无输出)";
        String t = s.trim().replace("\r", "");
        int nl = t.indexOf('\n');
        if (nl > 0) t = t.substring(0, nl) + " …";
        return t.length() > 120 ? t.substring(0, 120) + "…" : t;
    }

    /** 取输出里最后一行纯数字（用来读 ps|grep -c、grep -c 的结果） */
    static String lastIntLine(String s) {
        if (s == null) return null;
        String[] lines = s.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String t = lines[i].trim();
            if (!t.isEmpty() && t.matches("-?\\d+")) return t;
        }
        return null;
    }

    private byte[] readAsset(String name) throws IOException {
        if (assets != null && ctx == null) return assets.read(name);
        InputStream in = ctx.getAssets().open(ASSET_DIR + "/" + name);
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            return buf.toByteArray();
        } finally {
            in.close();
        }
    }

    /** 去掉自启标记行和紧随的启动行（新旧两版都认） */
    static String stripAutostart(String txt) {
        StringBuilder out = new StringBuilder();
        String[] lines = txt.split("\n", -1);
        for (String line : lines) {
            if (line.contains(MARK) || line.contains(MARK_LEGACY)) continue;
            String t = line.trim();
            if (t.endsWith("&") && (t.contains("/data/sr/srboot.sh") || t.contains("/probe/srboot.sh"))) continue;
            out.append(line).append('\n');
        }
        String s = out.toString();
        while (s.endsWith("\n\n")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private void saveLocalBackup(byte[] boot) {
        if (ctx == null) return;
        try {
            File f = new File(ctx.getFilesDir(), "p7boot.bak");
            FileOutputStream o = new FileOutputStream(f);
            o.write(boot);
            o.close();
        } catch (Exception ignored) {
        }
    }
}
