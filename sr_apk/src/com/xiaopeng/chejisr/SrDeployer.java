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

    /**
     * 30510 对「执行 sh 脚本」可能只回合法帧头 + 空 stdout（实测 len=20）。
     * srstop.sh 会把复查结论另写到 /data 根下这个文件，App 走 FTP 读回，
     * 避免把「没查到进程数」误判成「确认有进程在跑」。
     */
    private static final String RESTORE_RESULT = ".sr_restore_result";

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
            "srwatch.sh", "srbootinstall.sh", "srbootuninstall.sh", "srstop.sh", "srkill.sh",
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
                         int recvPort, boolean allowRc, Sink sink) {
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
                // 30510 对单条命令长度有限制，内联的 for/proc 循环（约 350 字符）会被截断。
                // 改为：确保目录存在 → 投送 srkill.sh → 发一条 25 字符的命令执行它。
                // 该脚本只杀进程不删文件（还原用的 srstop.sh 会删目录，部署时不能用）。
                try {
                    // mkdir -p 没有 stdout，30510 会回空帧；用 fire-and-forget，
                    // 否则这里一抛异常会连带跳过后面的 srkill.sh（旧进程没被停）。
                    sh0.execFireAndForget("mkdir -p " + LOCAL_DIR);
                    ftp.put(REMOTE_DIR + "srkill.sh", assets.read("srkill.sh"));
                    String so = sh0.exec("sh " + LOCAL_DIR + "/srkill.sh");
                    int left = procKillLeft(so);
                    sink.log("已停止仪表上的旧取数进程" + (left > 0 ? "（仍有 " + left + " 个残留）" : ""));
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

            // 4) 立即拉起（复用前面已有的执行通道，不再重复探活）；仪表端不写任何自启
            Shell sh = sh0;
            boolean mgmt = sh != null;
            boolean live = false;

            if (mgmt) {
                sink.log("执行通道 " + sh.name() + "，立即拉起仪表端 ...");
                // 仪表端不再装任何自启（不碰 p7boot.sh / rc.local），开机由车机侧 SrAutoStart 负责。
                try {
                    // srboot 在 fwd 模式下会阻塞等 20 s 健康检查，放到后台跑，
                    // 否则 30510 的 15 s 超时会让这一步"假失败"。
                    // 短命令：srboot.sh 内部自己 setsid + 日志重定向，不需要在这拼重定向
                    // 后台命令没有 stdout，空回显是正常的，不能当失败。
                    String out = sh.execFireAndForget("sh " + LOCAL_DIR + "/srboot.sh &");
                    sink.log(out != null && !out.trim().isEmpty()
                            ? "拉起返回：" + oneLine(out)
                            : "拉起命令已下发（后台命令无回显，属正常）");
                    // 判定标准是"车机有没有收到仪表数据"，不是"进程在不在"：
                    // srboot.sh 后台执行且不输出进程标记（以前拿 SRPROC_ 判，永远判成未拉起），
                    // 而 srfwd 起来后要自检约 20 s 才开始推帧，所以这里最多等 25 s。
                    live = SrReceiverService.waitForFrames(25000);
                    if (live) {
                        sink.log("已收到仪表数据，链路正常");
                    } else {
                        sink.log("已下发拉起命令，但 25 秒内未收到数据（srfwd 启动自检约 20 秒）；"
                                + "可稍等或点「立即拉起」重试");
                    }
                } catch (Exception e) {
                    sink.log("拉起命令下发失败：" + e.getMessage());
                }
            } else {
                sink.log("无命令执行通道（30510 与本地 adb 均不可用）：脚本已投送，仪表重启后由车机侧自动拉起");
            }

            // 4) 不再往仪表写任何自启入口（不碰 p7boot.sh / rc.local）。
            //    开机拉起由车机侧 SrAutoStart 通过 30510 执行 /data/sr/srboot.sh 完成。

            // 5) 校验
            StringBuilder bad = new StringBuilder();
            for (String name : FILES) {
                if (ftp.size(REMOTE_DIR + name) <= 0) bad.append(name).append(' ');
            }
            if (bad.length() > 0) {
                return new Result(false, "校验未通过：" + bad.toString().trim(), false);
            }
            sink.log("校验通过：" + FILES.length + " 个脚本在位"
                    + (mgmt ? "，30510 已执行" : "，30510 未执行"));

            ftp.close();
            String summary;
            if (live) {
                summary = "部署完成，已拉起并收到仪表数据（开机由车机侧自动拉起仪表端）";
            } else if (mgmt) {
                summary = "部署完成，已执行拉起但尚未收到数据（srfwd 自检约 20 秒）；"
                        + "可稍等或点「立即拉起」，仪表重启后车机会自动再拉起";
            } else {
                summary = "部署完成；仪表重启后由车机侧自动拉起，也可在部署页点「立即拉起」";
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
            // 还原前先校验通道：30510 通了才走完整还原流程。
            // 没有通道时**不做任何删除**——半删是最糟的状态：文件没了、进程还在跑、
            // 自启行没清，用户以为还原完了，实际下次开机照旧。
            IcRpc rpc0 = new IcRpc(host);
            String mgmtState = rpc0.probeDetail();
            sink.log("还原前校验 30510：" + mgmtState);
            // 只认 30510：不通就中止，不退到本地 adb。
            // 理由——还原是"拆东西"，必须走和部署完全同一条通道（同一身份、同一路径），
            // 换通道意味着可能有它看不到/删不到的位置，留下不一致的状态。
            Shell sh = null;
            if ("可用".equals(mgmtState)) {
                sh = rpcShell(rpc0);
            }
            if (sh == null) {
                String msg = "还原前校验失败：仪表管理通道 30510 不可用（" + mgmtState + "）。"
                        + "为避免只删一半导致状态不一致，本次未做任何改动。"
                        + "请确认仪表 IP、网络与 30510 端口后重试。";
                sink.log(msg);
                return new Result(false, msg, false);
            }
            boolean stopped = false;
            int leftProc = -1;   // 复查到的残留进程数；-1 = 根本没查到，不等于「有进程」
            int rcLeft = -1;     // rc.local 里剩余的自启行数（-1 = 未知）
            boolean rcByFallback = false;

            {
                sink.log("执行通道 " + sh.name() + "，停进程 + 卸自启 ...");
                try {
                    // 先卸自启（否则看门狗类自启会把它拉回来），再停进程，最后删目录。
                    // 停进程/删文件/复查全部写在 srstop.sh 里（内部扫 /proc 精确匹配路径，
                    // ps | grep 路径在仪表上匹配不到，以前就漏杀过）。
                    // 只认 30510 ⇒ 停止逻辑必须先落成脚本（长命令会被截断）。
                    // 传不上去就直接中止，绝不允许退回到"发一长串命令"那条路：
                    // 截断后的半条命令可能杀掉一部分进程、删掉一部分文件，比不还原更糟。
                    // 先清掉上次可能留下的结果文件，避免轮询读到过期结论。
                    ftp.delete(RESTORE_RESULT);
                    ftp.put(REMOTE_DIR + "srstop.sh", assets.read("srstop.sh"));

                    // 旧版部署可能在 rc.local / p7boot.sh 里写过自启行，
                    // 必须先把卸载脚本也传上去并执行（新版部署不再写自启，但升级用户要能清干净）。
                    boolean uninstallConfirmed = false;
                    try {
                        ftp.put(REMOTE_DIR + "srbootuninstall.sh",
                                assets.read("srbootuninstall.sh"));
                        try {
                            String uo = sh.exec("sh " + LOCAL_DIR + "/srbootuninstall.sh");
                            sink.log("清旧版自启：" + oneLine(uo));
                            rcLeft = bootMarkLeft(uo, "rc");
                            uninstallConfirmed = uo != null && uo.contains("SRUNINST_OK");
                        } catch (Exception e) {
                            sink.log("清旧版自启未拿到回显（改用兜底删行）：" + e.getMessage());
                        }
                    } catch (IOException e) {
                        sink.log("上传自启卸载脚本失败（改用兜底删行）：" + e.getMessage());
                    }
                    // 上传失败、或上传成功但 30510 只回空帧，都要兜底删行。
                    // 以前只在「上传失败」时兜底，遇到空响应就漏掉 rc.local 那一行。
                    if (!uninstallConfirmed) {
                        // FTP 写不进（只读/权限）或脚本执行没确认：用短命令直接删行兜底。
                        // （只删含 srboot.sh 的行，不碰其它内容；sed 整行删除不会破坏语法）
                        rcByFallback = true;
                        // 三条合成一条：分开执行时若第一条因空响应抛异常，
                        // "remount ro" 就永远不会跑，系统分区会一直留在 rw 状态。
                        try {
                            // sed / mount 都没有 stdout，空回显是正常的
                            sh.execFireAndForget("mount -o remount,rw /;sed -i '/srboot[.]sh/d' " + RC_LOCAL
                                    + ";mount -o remount,ro /;sync");
                            sink.log("已用兜底命令清理 rc.local");
                        } catch (Exception e) {
                            sink.log("兜底清理 rc.local 失败：" + e.getMessage());
                        }
                        try {
                            sh.execFireAndForget("sed -i '/srboot[.]sh/d' /data/p7assist/p7boot.sh");
                            sink.log("已用兜底命令清理 p7boot.sh");
                        } catch (Exception e) {
                            sink.log("兜底清理 p7boot.sh 失败：" + e.getMessage());
                        }
                    }

                    // 30510 对「执行 sh 脚本」可能只回合法帧头 + 空 stdout（实测 len=20）。
                    // 空响应不代表命令没执行，所以不据此判定失败，改由结果文件复查。
                    String verdict = null;
                    try {
                        verdict = sh.exec("sh " + LOCAL_DIR + "/srstop.sh");
                        sink.log("还原返回：" + oneLine(verdict));
                    } catch (Exception e) {
                        sink.log("停进程命令未拿到回显（改走结果文件复查）：" + e.getMessage());
                    }
                    if (verdict == null || procCount(verdict) < 0) {
                        String fromFile = pollRestoreResult(ftp, 8000);
                        if (fromFile != null) {
                            verdict = fromFile;
                            sink.log("已从结果文件读回复查结论：" + oneLine(verdict));
                        } else {
                            sink.log("结果文件也未取到：无法确认仪表侧进程状态，需重启仪表后检测");
                        }
                    }
                    try {
                        ftp.delete(RESTORE_RESULT);
                    } catch (IOException ignored) {
                    }

                    boolean filesGone = verdict != null && verdict.contains("SR_GONE");
                    leftProc = procCount(verdict);
                    if (leftProc > 0) {
                        // 不再发长命令复杀：30510 对命令长度有限制，长命令会被截断。
                        // srstop.sh 内部已 sleep 1 复查并输出 SRPROC_n，这个数就是结论。
                        sink.log("警告：仍有 " + leftProc + " 个取数进程未退出，请重启仪表使其停止");
                    }
                    stopped = filesGone && leftProc == 0;
                    if (!stopped) {
                        sink.log(leftProc >= 0
                                ? "还原不完全：文件" + (filesGone ? "已删" : "残留")
                                        + "，进程残留 " + leftProc + " 个"
                                : "文件清理已完成，但未能确认仪表侧进程状态（不等于进程仍在跑）");
                    }
                } catch (Exception e) {
                    sink.log("停进程阶段异常（不影响文件还原）：" + e.getMessage());
                }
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
            // 端口配置与探针残留（新旧两处都扫）
            ftp.delete(REMOTE_DIR + "port");
            ftp.delete(REMOTE_DIR + ".wtest");
            ftp.delete("p7assist/probe/port");
            ftp.delete("p7assist/probe/.wtest");
            ftp.delete("p7assist/probe/srmon.on");
            ftp.delete(REMOTE_DIR + "srmon.on");
            // 安装时留的 p7boot.sh 整文件备份
            ftp.delete(P7BOOT_BAK);
            // 清掉旧版残留（早期部署在 p7assist/probe/），含当时的零碎状态文件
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
            if (!stopped) {
                // 只有真的查到残留进程才报失败；没拿到结论时不再标红为「失败」。
                // 旧版把 stopped=false 一律写成「仍有取数进程在跑」，是没有证据的断言。
                if (leftProc > 0) {
                    return new Result(false,
                            "文件已清空、自启已移除，但仪表侧仍有 " + leftProc
                                    + " 个取数进程在跑，请重启仪表后确认", true);
                }
                return new Result(true,
                        "文件已清空、自启已移除；30510 未回传执行结果，无法确认仪表侧进程状态，"
                                + "请重启仪表后点「检测状态」确认", true);
            }
            // rc.local 的清理结果要进结论：这条是"开机能不能干净"的关键，
            // 以前只打一行日志，用户看到"还原完成"其实 rc.local 里那行还在。
            String rcTail = "";
            if (rcByFallback) rcTail = "；rc.local/p7boot.sh 用兜底命令删行，未做语法校验，建议重启前确认";
            if (rcLeft > 0) {
                rcTail = "；rc.local 仍有 " + rcLeft + " 行自启残留（该行以 [ -f ] 开头，脚本已删则不会执行）";
            }
            return new Result(true, "还原完成：文件已清空、进程已停止、自启已移除" + rcTail, false);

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
            } else if (AdbShell.connected()) {
                // 已经授权过就直接用，不在状态检测里触发新的授权弹框
                sh = adbShell();
                mgmt = "不可用（本地 adb 已授权，但还原只认 30510）";
            }
            // rc.local 不再写入，也不再 grep 系统文件（那条命令对 30510 偏长，容易被截断）。
            rcState = "车机侧拉起";
            // 自启方式已经改为：车机开机后通过 30510 执行 /data/sr/srboot.sh。
            // 仪表端不再需要任何启动入口；bootMark 只可能是旧版本残留，提示用户还原时清理。
            String autoTxt;
            if (bootMark) autoTxt = "旧版残留（p7boot 里还有自启行，还原时会清理）";
            else autoTxt = "车机侧拉起（不写仪表启动文件）";
            // 只按"脚本在位数量"判定。之前这里挂了个恒真的 auto 变量，
            // 导致全新未部署的仪表显示成"部分部署"，容易让人以为上次还原没清干净。
            String state;
            if (present == FILES.length) state = "已部署";
            else if (present == 0) state = "未部署";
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

        /**
         * 无 stdout 的命令（`sh xxx.sh &`、`sed -i`、`mkdir -p`）专用。
         * 30510 的回包就是命令 stdout，这类命令空回显是正常的，不能当失败。
         */
        String execFireAndForget(String cmd) throws Exception;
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

            @Override
            public String execFireAndForget(String cmd) throws Exception {
                return rpc.execFireAndForget(cmd);
            }
        };
    }

    /** adbShell() 不在 pickShell 的作用域里，用它把 ctx 带过去 */
    private Context ctxRef;
    private Shell adbShell() {
        return new Shell() {
            @Override
            public String name() {
                return "本地 adb";
            }

            @Override
            public String exec(String cmd) throws Exception {
                // 统一走 AdbShell（AdbClient 与仪表助手同源），不再用另一套 LocalAdb，
                // 否则两套各自连 adbd、各带一把钥匙，公钥冷却还会互相踩。
                String out = AdbShell.exec(ctxRef, cmd, 20000);
                if (out == null) throw new Exception("本地 adb 执行失败：" + AdbShell.state());
                return out;
            }

            @Override
            public String execFireAndForget(String cmd) throws Exception {
                // 本地 adb 本来就不会因「命令没输出」抛异常，直接复用即可
                return exec(cmd);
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
        ctxRef = ctx != null ? ctx : this.ctx;
        IcRpc rpc = new IcRpc(host);
        if (rpc.probe()) {
            sink.log("执行通道：30510 直连可用");
            return rpcShell(rpc);
        }
        sink.log("30510 不可用（" + rpc.probeDetail() + "）");
        if (AdbShell.connected()) {
            sink.log("执行通道：本地 adb（" + AdbShell.state() + "）");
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
     *   - P7Show SR（同类项目，已跑通）：PORT + 固定账号密码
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

        String u0 = (user == null || user.trim().isEmpty()) ? "root" : user.trim();
        String p0 = pass == null ? "" : pass;
        // 不内置账号密码：未填写时用仪表默认的 root/空；手填的按填写值
        String[][] creds = new String[][]{{u0, p0}};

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
        String u0 = (user == null || user.trim().isEmpty()) ? "root" : user.trim();
        String p0 = pass == null ? "" : pass;
        String[][] creds = new String[][]{{u0, p0}};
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

    /** 帧到达判定已统一到 SrReceiverService.waitForFrames()（部署/开机拉起/立即拉起共用） */

    /** 从 srbootuninstall.sh 的 "VERIFY rc=n pb=n" 里取某个计数，拿不到返回 -1 */
    static int bootMarkLeft(String out, String key) {
        if (out == null) return -1;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\b" + key + "=(\\d+)").matcher(out);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** 从 srkill.sh 输出里解析 SRKILL_<n>，拿不到返回 -1 */
    static int procKillLeft(String out) {
        if (out == null) return -1;
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("SRKILL_(\\d+)").matcher(out);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** 从命令输出里解析 SRPROC_<n>，拿不到返回 -1 */
    static int procCount(String out) {
        if (out == null) return -1;
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("SRPROC_(\\d+)").matcher(out);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /**
     * 30510 对「执行 sh 脚本」有时只回合法帧头 + 空 stdout（实测 len=20）。
     * srstop.sh 会把复查结论另写到 /data/.sr_restore_result，这里通过 FTP 轮询读回，
     * 避免把「没查到进程数」误判成「确认有进程在跑」。返回 null 表示确实无法确认。
     */
    private static String pollRestoreResult(FtpClient ftp, long timeoutMs) {
        long t0 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            try {
                // 先用 SIZE 判定存在，避免每次轮询都白开一条数据连接。
                if (ftp.size(RESTORE_RESULT) >= 0) {
                    byte[] b = ftp.get(RESTORE_RESULT);
                    if (b != null && b.length > 0) {
                        String s = new String(b, UTF8);
                        // SRSTOP_DONE 保证不是写到一半的文件。
                        if (s.contains("SRSTOP_DONE") && s.contains("SRPROC_")) return s;
                    }
                }
            } catch (IOException ignored) {
            }
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                return null;
            }
        }
        return null;
    }

    static String rmAllCmd() {
        StringBuilder b = new StringBuilder("rm -f " + LOCAL_DIR + "/.wtest " + LOCAL_DIR + "/port "
                + LOCAL_DIR + "/srmon.on "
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
