package com.xiaopeng.chejisr;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;

/**
 * 仪表部署器的端到端测试（不需要车机、不需要真仪表）。
 *
 * 用 tools/fake_ic_ftp.py 起一个假 FTP 服务模拟仪表，走完整的
 * 「一键部署 → 状态检测 → 幂等重部署 → 强制 PORT 回归 → 一键还原」流程并断言远端结果。
 *
 * 覆盖点：
 *   - AUTO 模式必须自动选中 PASV（真机 vsftpd 的主路径）
 *   - 脚本落在 /data/sr（不是 /data/p7assist/probe，避免被助手卸载连带删除）
 *   - 自启行只追加一行、可反复部署、可逐字还原
 *
 * 运行（见 tools/run_deploy_test.sh）：
 *   java -cp out DeployTest <ftpHost> <ftpPort> <fakeRoot> <assetsDir>
 */
public final class DeployTest {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        final String host = args.length > 0 ? args[0] : "127.0.0.1";
        final int port = args.length > 1 ? Integer.parseInt(args[1]) : 2221;
        final File root = new File(args.length > 2 ? args[2] : "/tmp/icroot");
        final File assets = new File(args.length > 3 ? args[3] : "assets/sr_probe");
        // 第 5 个参数：这轮 AUTO 应该落到哪个模式（PASV / PORT）
        final String expectMode = args.length > 4 ? args[4].toUpperCase() : "PASV";

        FtpClient.forceLocalIp = "127.0.0.1";

        System.out.println("== 部署器端到端测试 ==");
        System.out.println("   FTP   " + host + ":" + port);
        System.out.println("   远端  " + root.getAbsolutePath());
        System.out.println("   脚本  " + assets.getAbsolutePath());
        System.out.println("   预期  AUTO 应落到 " + expectMode);

        // 预置仪表原始 p7boot.sh（模拟仪表助手已安装，验证只追加不破坏）
        File p7 = new File(root, "p7assist");
        p7.mkdirs();
        File boot = new File(p7, "p7boot.sh");
        String bootOrig = "#!/system/bin/sh\n# 仪表原有引导\nsh /data/p7assist/p7hud.sh &\n";
        Files.write(boot.toPath(), bootOrig.getBytes(UTF8));

        SrDeployer.AssetReader reader = new SrDeployer.AssetReader() {
            @Override
            public byte[] read(String name) throws IOException {
                File f = new File(assets, name);
                if (!f.isFile()) throw new IOException("asset missing: " + f);
                return Files.readAllBytes(f.toPath());
            }
        };
        SrDeployer d = new SrDeployer(reader);
        SrDeployer.Sink quiet = new SrDeployer.Sink() {
            @Override
            public void log(String line) { }
        };
        SrDeployer.Sink verbose = new SrDeployer.Sink() {
            @Override
            public void log(String line) {
                System.out.println("   | " + line);
            }
        };

        // ---------- 1. 部署前状态 ----------
        String st0 = d.status(host, port, "YOUR_FTP_USER", "YOUR_FTP_PASS", FtpClient.MODE_AUTO);
        check("部署前状态=未部署", st0.startsWith("未部署"), st0);
        check("状态里写明 30510 不可用", st0.contains("30510"), st0);

        // ---------- 2. AUTO 一键部署（应走 PASV） ----------
        SrDeployer.Result r1 = d.deploy(host, port, "YOUR_FTP_USER", "YOUR_FTP_PASS", FtpClient.MODE_AUTO, 7000, verbose);
        check("部署返回成功", r1.ok, r1.summary);
        check("30510 不通 → 提示需重启", r1.needReboot, "needReboot=" + r1.needReboot);

        for (String name : SrDeployer.FILES) {
            File f = new File(root, "sr/" + name);
            check("已投送 /data/sr/" + name, f.isFile(), f.getAbsolutePath());
        }
        for (String name : SrDeployer.FILES) {
            byte[] a = Files.readAllBytes(new File(assets, name).toPath());
            byte[] b = Files.readAllBytes(new File(root, "sr/" + name).toPath());
            check("内容一致 " + name, java.util.Arrays.equals(a, b), a.length + " vs " + b.length);
        }
        String bootAfter = new String(Files.readAllBytes(boot.toPath()), UTF8);
        check("p7boot 含 SR 自启行", bootAfter.contains(SrDeployer.BOOT_LINE), "");
        check("p7boot 指向 /data/sr", bootAfter.contains("/data/sr/srboot.sh"), "");
        check("p7boot 原内容保留", bootAfter.contains("p7hud.sh"), "");
        check("不再写到 p7assist/probe", !new File(root, "p7assist/probe").exists(), "");
        check("可写探针文件已清理", !new File(root, "sr/.wtest").exists(), "");
        File portFile = new File(root, "sr/port");
        check("已下发数据端口 7000", portFile.isFile()
                && "7000".equals(new String(Files.readAllBytes(portFile.toPath()), UTF8).trim()),
                portFile.getAbsolutePath());

        // ---------- 3. 部署后状态 ----------
        String st1 = d.status(host, port, "YOUR_FTP_USER", "YOUR_FTP_PASS", FtpClient.MODE_AUTO);
        check("部署后状态=已部署", st1.startsWith("已部署"), st1);
        check("AUTO 落到 " + expectMode, st1.contains("FTP " + expectMode), st1);

        // ---------- 4. 幂等：再部署一次不应重复追加 ----------
        SrDeployer.Result r2 = d.deploy(host, port, "YOUR_FTP_USER", "YOUR_FTP_PASS", FtpClient.MODE_AUTO, 7000, quiet);
        String bootAgain = new String(Files.readAllBytes(boot.toPath()), UTF8);
        int lineCount = countOf(bootAgain, SrDeployer.BOOT_LINE);
        check("重复部署幂等（自启行只 1 条）", r2.ok && lineCount == 1, "count=" + lineCount);

        // ---------- 5. 强制 PORT 回归（老路径不能坏） ----------
        SrDeployer.Result r3 = d.deploy(host, port, "YOUR_FTP_USER", "YOUR_FTP_PASS", FtpClient.MODE_PORT, 7001, quiet);
        check("强制 PORT 部署仍成功", r3.ok, r3.summary);
        String stPort = d.status(host, port, "YOUR_FTP_USER", "YOUR_FTP_PASS", FtpClient.MODE_PORT);
        check("状态里显示 PORT", stPort.contains("PORT"), stPort);
        int lineCount2 = countOf(new String(Files.readAllBytes(boot.toPath()), UTF8), SrDeployer.BOOT_LINE);
        check("切模式后自启行仍只 1 条", lineCount2 == 1, "count=" + lineCount2);

        // ---------- 5.5 旧格式自启行必须被替换（不能"看到标记就跳过"） ----------
        // 老版本那行没有 >/dev/null 2>&1；已部署过的仪表重跑部署时要能升级过去，
        // 否则永远停在旧格式（重定向缺失会让它继承 p7boot 的输出通道）。
        String oldLine = "[ -f /data/sr/srboot.sh ] && sh /data/sr/srboot.sh &  # 旧格式（勿删）";
        String bootLegacy = new String(Files.readAllBytes(boot.toPath()), UTF8)
                .replace(SrDeployer.BOOT_LINE, oldLine);
        Files.write(boot.toPath(), bootLegacy.getBytes(UTF8));
        SrDeployer.Result r35 = d.deploy(host, port, "YOUR_FTP_USER", "YOUR_FTP_PASS", FtpClient.MODE_AUTO, 7000, quiet);
        String bootUpg = new String(Files.readAllBytes(boot.toPath()), UTF8);
        check("旧格式行被升级", r35.ok && bootUpg.contains(SrDeployer.BOOT_LINE), r35.summary);
        check("升级后旧格式已消失", !bootUpg.contains("旧格式"), "");
        check("升级后仍只 1 条", countOf(bootUpg, SrDeployer.BOOT_LINE) == 1,
                "count=" + countOf(bootUpg, SrDeployer.BOOT_LINE));
        check("升级保留原内容", bootUpg.contains("p7hud.sh"), "");

        // ---------- 6. 一键还原 ----------
        SrDeployer.Result r4 = d.restore(host, port, "YOUR_FTP_USER", "YOUR_FTP_PASS", FtpClient.MODE_AUTO, verbose);
        check("还原返回成功", r4.ok, r4.summary);

        for (String name : SrDeployer.FILES) {
            File f = new File(root, "sr/" + name);
            check("已删除 " + name, !f.exists(), f.getAbsolutePath());
        }
        String bootBack = new String(Files.readAllBytes(boot.toPath()), UTF8);
        check("还原后无 SR 自启行", !bootBack.contains(SrDeployer.BOOT_LINE), "");
        check("还原后端口文件已删", !new File(root, "sr/port").exists(), "");
        check("还原后原内容完好", bootBack.contains("p7hud.sh"), "");
        check("还原后逐字还原", bootBack.trim().equals(bootOrig.trim()), "[" + bootBack + "]");

        // ---------- 7. 还原后状态 ----------
        String st2 = d.status(host, port, "YOUR_FTP_USER", "YOUR_FTP_PASS", FtpClient.MODE_AUTO);
        check("还原后状态=未部署", st2.startsWith("未部署"), st2);

        // ---------- 8. stripAutostart 纯函数 ----------
        String sample = "# 原有\nsh /data/p7assist/p7hud.sh &\n" + SrDeployer.BOOT_LINE + "\n";
        String stripped = SrDeployer.stripAutostart(sample);
        check("stripAutostart 去自启行", !stripped.contains("/data/sr/srboot.sh"), "");
        check("stripAutostart 保留其他行", stripped.contains("p7hud.sh"), "");

        // 旧版（p7assist/probe，两行格式）也要能清掉
        String legacy = "# 原有\n# SR 链路开机自启（由 srbootinstall.sh 安装）\n"
                + "[ -f /data/p7assist/probe/srboot.sh ] && sh /data/p7assist/probe/srboot.sh &\n";
        String cleaned = SrDeployer.stripAutostart(legacy);
        check("旧版标记被清掉", !cleaned.contains("SR 链路开机自启"), "");
        check("旧版启动行被清掉", !cleaned.contains("/probe/srboot.sh"), "");
        check("旧版清理保留其他行", cleaned.contains("# 原有"), "");

        // ---------- 9. lastIntLine ----------
        check("lastIntLine 取末行数字", "3".equals(SrDeployer.lastIntLine("grep: x\n2\n3\n")), "");
        check("lastIntLine 忽略非数字", SrDeployer.lastIntLine("SRINST_OK\n") == null, "");
        check("lastIntLine 处理 null", SrDeployer.lastIntLine(null) == null, "");

        System.out.println();
        System.out.println("== 结果 pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    private static int countOf(String s, String sub) {
        int n = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) {
            n++;
            i += sub.length();
        }
        return n;
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("  [PASS] " + name);
        } else {
            fail++;
            System.out.println("  [FAIL] " + name + (detail == null || detail.isEmpty() ? "" : "｜" + detail));
        }
    }
}
