# 车机SR（com.xiaopeng.chejisr）

数据驱动的 SR 渲染层 + 仪表帧接收端。**独立于 P7Show 主程序**：自带 WebView 壳和 TCP 接收端，
装到车机上就能直接吃仪表 7000 端口推来的 SR 帧。

- 前端页面：`sr_preview/sr_live.html`（源），构建时生成为 `assets/index.html`
- 帧契约：`SRFrame/v1`（对齐《P7Show SR 实现技术文档》第 3、5、6 章）
- 当前版本：`1.6.8`（versionCode 43）

---

## 0. 当前状态（v1.6.8）

> 本文档 1~9 章写于 v1.3.x，架构与契约仍然有效；**下面几处已演进，以本节为准**。

### 0.1 版本演进要点

| 主题 | v1.3.x | 现在（v1.6.8） |
|---|---|---|
| 仪表取数 | `srframe.sh --loop` 每帧 fork `gdbus` 全量轮询，1.3~2.5 fps | 三档自动回落：`srfwd`（Go 常驻订阅，默认）→ `srmon`（gdbus monitor + awk）→ `srstream`（轮询兜底） |
| 车道线长度 | 固定按 45 m 建曲线 + 远端外推 | 仪表 `LL`（`host_elane_line_*`）就是每条线有效长度，**数据段画到 LL**，之后按曲率延伸 12~42 m |
| 车道线曲率 | `LANE_GAIN` 默认 0（直线带） | `auto`，直接用仪表米制原值；45 m 后按该处曲率做圆弧积分 |
| 目标车朝向 | 用帧内 `angle`（实测恒 0） | `angle` 为 0 时按车道切线 `atan(c1+2c2·s+3c3·s²)` 赋角，每车独立 EMA |
| 车尾后方 | s 被压成 0，与前方折角 | s 取负值，同一多项式解析延拓，C1 连续 |
| 部署/还原 | 还原只 `ps | grep` 杀 2 个脚本（实际无效） | 按 `/proc/PID/cmdline` argv 精确匹配，含 `srfwd`；部署先删后传避免 ELF 被占用 553 |
| 1/3 屏 | `launchMode=singleTask` + `<layout>` | 去掉两者（singleTask 会复用旧实例导致 appList 浮层不让位），`standard` + 2 category + 3 metadata |
| 脚本数 | 7 个 | 11 个（新增 `srfwd` / `srfwd.sh` / `srmon.awk` / `srmon.sh`） |

### 0.2 仪表字段语义（实车实测，改动前必看）

```
LS = host_elane_status_*      状态位，实测为 9，只判 >0
LL = host_elane_line_*        该车道线有效长度（米）：停车 15，跟车 60~80，开阔 150+
LP = host_elane_param_*       每条线的横向偏移 c0（米）
LO = host_elane_order_param_* 四条线共用的高阶系数 c1/c2/c3（米制）
```

- 属性名在总线上是**下划线**（`host_elane_status_l`），不是连字符。
- 值是四元组 `[0, 0, 值, 时间戳]`，**取下标 2**；`host_vehicle_N_sd_info` 是
  `(0, 0, [type, valid, ?, 纵向m, 横向m], 时间戳)`，要取内层 5 元数组。
- **评估长度必须用 LL，不是 45**：`LO` 的三次项在 45 m 处会爆炸，停车时（LL=15）算出 17.9 m，
  行驶时只有 0.73 m。用 45 会让缓弯看起来像急弯。

### 0.3 绘制模型

```
dataEnd = min(LL, 141)                     # 数据段：仪表三次曲线 x(s)=c0+c1s+c2s²+c3s³
pred    = clamp(0.33/kappa, 12, 42)        # 预测段长度：直路 42，R=100 → 33，R=36 → 12
end     = min(141, dataEnd + pred)         # 141 是顶点数硬上限
```

预测段从 `dataEnd` 处的位置/斜率/曲率接圆弧积分，与数据段 C1 连续；累计转角上限 0.55 rad。

### 0.4 构建与部署

```sh
sh sr_apk/build.sh                                # 产物 sr_apk/dist/SRViewer_v<ver>.apk
SR_TOOLS=/path/to/tools sh sr_apk/build.sh        # 换工具链目录
```

- 仪表端二进制 `sr_fwd/srfwd`（linux/arm 32 位静态）需先编译：
  `cd sr_fwd && GOOS=linux GOARCH=arm GOARM=7 CGO_ENABLED=0 go build -ldflags "-s -w" -o srfwd`
- 缺 `srfwd` 也能打包，部署后自动回落 `srmon` / `srstream`。
- 单元测试：`sr_apk/test/FrameCodecTest.java`（编解码 15 项）、`sr_fwd/main_test.go`（7 项）。

### 0.5 对外交付流程

1. 装 APK → 打开一次（Android 限制：新装应用需手动启动一次，之后开机自启才生效）
2. 右侧「仪表部署」→ 确认仪表 IP（默认 `172.20.1.40:2221`）/ 账号
3. 「一键部署」→ 推 11 个文件到 `/data/sr/`，拉起进程（30510 可用则免重启）
4. 卸载：「一键还原」→ 停进程、删自启行、删整个 `/data/sr`

---

## 1. 目录

```
sr_apk/
├── AndroidManifest.xml
├── build.sh                     # 无 Gradle 构建（复用 p7-8295-assistant 工具链）
├── res/values/strings.xml
├── src/com/xiaopeng/chejisr/
│   ├── MainActivity.java        # 全屏 WebView 壳 + assets 映射 + 接收端线程
│   ├── SrTcpReceiver.java       # ServerSocket 7000/7001/7002，24 行切帧
│   ├── SrFrameCodec.java        # 24 行 → SRFrame/v1 JSON（纯 Java，可单测）
│   ├── SrDeployer.java          # 仪表脚本部署/还原编排（可脱离 Android 测试）
│   ├── FtpClient.java           # 极简 FTP（PASV/PORT 双模，AUTO 自动协商）
│   ├── IcRpc.java              # 30510 管理通道（可执行命令，本车多无应答）
│   └── SrNative.java            # 网页设置面板 ↔ 原生的 JS 桥
├── assets/sr_probe/             # 投送到仪表 /data/sr/ 的 7 个脚本
├── test/FrameCodecTest.java     # 编解码单测（14 项）
├── tools/push_frame.py          # 没有真实仪表时，模拟仪表推帧
├── tools/make_icon.py           # 生成启动图标（多密度 PNG）
├── tools/fake_ic_ftp.py         # 假仪表 FTP（PASV/PORT，可模拟只支持 PORT）
├── tools/run_deploy_test.sh     # 部署器端到端测试（34 项断言）
├── res/mipmap-*/ic_launcher.png  # 启动图标（5 档密度，make_icon.py 生成）
└── dist/SRViewer_v1.3.0.apk
```

## 2. 构建

```sh
sh build.sh
# 产物 dist/SRViewer_v1.3.0.apk（约 358 KB，AOSP testkey 签名，与 P7 仪表助手同源）
```

编解码单测（不需要 Android 设备）：

```sh
JAVA_HOME=<jdk17>/bin/..
javac -encoding UTF-8 -d out src/com/xiaopeng/chejisr/SrFrameCodec.java test/FrameCodecTest.java
java -cp out FrameCodecTest
```

## 3. 离线开发（没有车机、没有仪表）

浏览器直接打开 `sr_preview/sr_live.html`，默认进**模拟数据源**（20 Hz，跟车/多目标/行人周期出现），
可切「视角：俯视陈列」「环境：夜间」，右上角是 draw call / 三角面 / 帧时间。

也支持从控制台推真实格式的帧：

```js
window.__SR.ingest({
  schema:'SRFrame/v1', src:'test',
  ego:{speed_kmh:72,yaw_deg:0},
  lane:{lines:[{id:'l',status:1,coeff:[1750,0,0,0]},{id:'r',status:1,coeff:[-1750,0,0,0]}],points:null},
  objects:[{slot:7,x:30000,y:0,angle:0,type:2,color:0}],
  cones:[], speed:80
});
window.__SR.stats();   // {frames, frameAgeMs, fade, objects, source}
```

推进一次性真实帧会自动关掉模拟源（`src` 不等于 mock 时）。

## 4. 上车

### 4.1 装 APK

包名 `com.xiaopeng.chejisr`。**与早期测试包 `com.p7.srviewer` 是两个独立应用**，会共存，
装新版前先卸旧包（否则桌面会留一个旧图标，且旧包仍占着 7000 端口）：

```sh
adb uninstall com.p7.srviewer        # 若从未装过会提示 Failure，忽略即可
```

```sh
adb push dist/SRViewer_v1.3.0.apk /sdcard/Download/SRViewer_130.apk
adb shell am start -n com.android.packageinstaller/.PackageInstallerActivity \
  -a android.intent.action.VIEW -d file:///sdcard/Download/SRViewer_130.apk \
  -t application/vnd.android.package-archive --user 0
```

### 4.2 直接吃仪表数据

APK 起一个 `ServerSocket`，默认监听 **7000**（与仪表 `srstream.sh` 默认的 `172.20.1.45:7000` 一致）。
仪表侧链路按文档第 2、3 章部署好之后，`srstream.sh` 连上来即可，页面会自动从模拟切到实车数据。

**端口冲突**：若 P7Show 主程序已在 7000 上监听，本 APK 会自动退到 **7001 / 7002**。
此时页面面板「原生接收」会显示实际端口，需要把仪表侧改成同一端口：

```sh
# 仪表 shell（改端口重连）
sh /data/sr/srstream.sh 172.20.1.45 7001 100 0
```

### 4.3 没有仪表时端到端自测

```sh
adb forward tcp:17000 tcp:7000        # 映射车机 7000
python tools/push_frame.py            # 默认 5Hz 持续推文档实测帧
python tools/push_frame.py --count 1 --verbose
```

推帧脚本按仪表行为：一连接推完一帧后保持写通道 0.6 s 再关（发完立刻关会让对端 `readLine()` 读不全）。

## 4.3.1 仪表部署工具（设置界面）

APK 自带仪表侧脚本与投送能力，不需要另装 P7Show。右上角「⚙ 仪表部署」（仅 APK 内可见，浏览器预览隐藏）打开设置面板：

| 项 | 默认值 | 说明 |
|---|---|---|
| 仪表 IP | `172.20.1.40` | 仪表 eth 地址 |
| FTP 端口 | `2221` | vsftpd |
| 账号 / 密码 | `YOUR_FTP_USER` / `YOUR_FTP_PASS` | 取《P7Show SR 技术文档》实测值 |
| 数据通道 | 自动 | 依次试 PASV / PORT、`YOUR_FTP_USER` / `root+空`，用 `.wtest` 写读确认 |
| 车机地址 | 自动探测 | 只有 PORT 模式需要能取到 `172.20.1.x` |

三个按钮：

| 按钮 | 动作 |
|---|---|
| 检测状态 | 读远端：脚本 7/7、自启（rc.local / p7boot 两处）、FTP 实际通道、30510 是否可用 → 「已部署 / 未部署 / 部分部署」 |
| 一键部署 | 建 `/data/sr` + `log` → 可写探测（`.wtest`）→ 投送 7 个脚本并逐个回读比对 → 备份并按三支判定追加自启 → 尝试 30510 立即拉起 |
| 一键还原 | 卸自启（p7boot + rc.local 两处，只删自己那行）→ 停进程（30510 可用时）→ 逐文件删除 → 校验无残留 |

**脚本放 `/data/sr/`，不放 `/data/p7assist/probe/`**：那个目录是 P7Show SR 的默认部署位置（同名脚本 6 个），两边会互相覆盖；而且「P7 仪表助手」一键卸载执行的是 `rm -rf /data/p7assist`，放里面会被连带删掉。分目录是硬要求。

**自启两处，优先 p7boot.sh**：遵循文档 2.4 —— 首选往仪表既有的 `/data/p7assist/p7boot.sh` 原地追加一行（唯一允许的写入动作，写失败用原文回滚）；只有当该文件不存在（仪表助手没装）时，才退到 `/etc/rc.d/rc.local` 追加一行。追加行是一条自带注释的完整行，`grep` 路径即可定位并删除：
```
[ -f /data/sr/srboot.sh ] && sh /data/sr/srboot.sh &  # 车机SR 开机自启（勿删）
```
仪表助手的 `install/uninstall-autostart.sh` 只 grep 自己的 `p7assist/p7boot.sh` 标记，不会动这一行。

**为什么自启常常要靠车机侧改写 p7boot.sh**：仪表固件不给普通 App 远程执行通道（30510 多无应答、无 adbd、FTP 不支持 `SITE EXEC`），车机只能放文件。所以把 `srbootinstall.sh` 的「追加一行」等价地在内存里做完再回写，并带回滚。30510 若恰好可用，则直接执行 `sh /data/sr/srbootinstall.sh`，顺带把 rc.local 也装好。

**生效条件**：默认要**重启仪表**，让 `p7boot.sh` 重新执行。若 30510 可用，部署结尾会执行 `sh srboot.sh` 立即拉起，免重启；拉起后会 `ps | grep -c '[s]rstream.sh'` 复核进程数，不再只凭「命令没报错」就宣称成功。

**FTP 通道：AUTO 自动协商**。同一台仪表上存在两套都已跑通的配置 —— 《P7Show SR 文档》用 **PORT + `YOUR_FTP_USER`/`YOUR_FTP_PASS`**，《P7 仪表助手》用 **PASV + `root`/空密码**。本 App 不再赌单一路径：AUTO 会按 PASV→PORT、配置账号→root/空 依次尝试，并用 `.wtest` 写读确认数据通道真的通（PASV 返回 227 不代表能建连）。面板可强制成其中一种便于排障。

**脚本内容说明**：`assets/sr_probe/` 下 7 个脚本按文档第 2.3 / 3.3 / 3.4 / 3.6 章的实现要点重写（字段名、24 行顺序、哨兵规则、D-Bus 属性名均对齐），**MD5 与原版不同**——它们与 APK 内置的 `SrFrameCodec` 自洽。若要换回原版脚本，替换 `assets/sr_probe/` 后重建即可，接收端不用改。

本机验证（不需要车机/仪表）：

```sh
sh tools/run_deploy_test.sh      # 两轮：支持 PASV 的服务端 + 只支持 PORT 的服务端
```

```

### 4.3.2 与已装程序的共存核对

同一台车上可能同时存在《P7 仪表助手》和《P7Show SR》。逐项核对过：

| 资源 | P7 仪表助手 | P7Show SR | 本 App | 处理 |
|---|---|---|---|---|
| 仪表 FTP 2221 | PASV + `root`/空 | PORT + `YOUR_FTP_USER`/`YOUR_FTP_PASS` | AUTO 两套都试，`.wtest` 验证 | 不互斥；面板可强制单一通道排障 |
| 30510 | 直连/本地 adb 中继执行命令 | 实测无应答 | 探活严格（空响应=失败），只当加速 | 双方都不保证可用，FTP 是主通道 |
| `/data/p7assist/` | 程序本体 + `p7boot.sh` | 默认部署到 `/data/p7assist/probe/` | **不进入**，改用 `/data/sr/` | 避免同名脚本覆盖；也躲开助手卸载的 `rm -rf /data/p7assist` |
| `p7boot.sh` | 一键部署会整份覆盖 | 只追加一行 | 只追加一行，写失败回滚原文 | 助手重装会抹掉我们那行 → 重跑一次部署即可；反之我们不动它的行 |
| `/etc/rc.d/rc.local` | 装 `p7assist/p7boot.sh` 行 | 不碰 | 仅在 `p7boot.sh` 不存在时加自己那行 | 各行独立，`grep` 各自路径，互不删除 |
| 仪表进程名 | `p7assist` / `p7watch` | `srstream.sh` / `srwatch.sh` | `srstream.sh` / `srwatch.sh`（**同名**） | 已改为按**完整路径**匹配（`/data/sr/[s]rstream.sh`），不再互相误判/误杀 |
| 仪表 fb1 | 常驻绘制 | 不画，只取数 | 不画，只取数 | 不冲突 |
| 车机监听端口 | 无 ServerSocket | 7000（P7Show 主程序） | 7000→7001→7002 自动退让，并把实际端口写进 `/data/sr/port` | 若 7000 被占，仪表侧按 `port` 文件连实际端口 |
| 车机包名 | `com.xiaopeng.clusterassist` | `com.xpeng.p7show` | `com.xiaopeng.chejisr` | 不冲突 |

> 两个 SR 项目**不要同时跑**：即使端口错开，双方都以约 3.85 Hz 调 `gdbus` 读同一个仪表 bus，i.MX6 会被拖慢。同车同时装时，用哪套就在 App 里开关对应链路。

### 4.3.4 1/3 屏（副区域）适配：三层缺一不可

参照《小鹏车机三分屏适配技术文档（P7Show 参照）》，分屏不是应用「申请」出来的，
而是系统按 Manifest 把应用分配进任务区域，应用再做两层自适应。

| 层 | 做了什么 | 不做会怎样 |
|---|---|---|
| ① Manifest | `resizeableActivity` + `launchMode=singleTask` + 全量 14 项 `configChanges` + 2 个 `VIRTUAL_HOME_*` category + 3 条 `com.xiaopeng.metadata.*` + `<layout>` | 分屏候选里看不到；被拖入即重建、状态全丢 |
| ② 窗口绑定 | `applyImmersiveMode()`（`FLAG_LAYOUT_NO_LIMITS` + InsetsController.hide）与 `applyXpAreaImmersive()`（反射 `areaType=immersion` / `areaId=103`），并在 `onWindowFocusChanged` / `onMultiWindowModeChanged` 重入 | 分屏后顶部黑边、系统栏重现、WebView 下挤 |
| ③ 前端 | `applySafeTop()`（原生读数 `/dpr`）、`getScreenMode()`（相对宽高比分 13/7/full）、`resize` 全量重算 + 0 尺寸防护 | 窄视口 UI 溢出、字号失真、切屏瞬间 NaN 投影 |

**状态栏点不到的真实原因**：车机状态栏是 `StatusBarManager` 独立窗口，frame 为 `(0,0)(fillx90)`，
z-order 永远高于 App，freeform 窗口下隐藏位基本不生效。density 144 → dpr 0.9，
90 物理 px = **100 CSS px**。原来 `--safe-top` 写死 58px，整个按钮列都压在状态栏下面。

现在 `--safe-top` 由 `SRScreen.getStatusBarHeight() / devicePixelRatio + 6px 余量` 运行时算出，
读不到时按 100 兜底，上限 150。

**分屏模式识别**（`getScreenMode`）：用「相对宽高比」而非 `innerWidth / (screen.width/dpr)`。
后者在部分车机 WebView 上 `screen.width` 已含 dpr，会把三分屏算成 0.67 → 误判成七分屏。
实测：918×1200 → rel 0.49 → `13`；1440×1080 → 0.86 → `7`；1680×1080（先全屏）→ 0.78 → `7`。

### 4.3.3 权限：不需要 adb，但需要前台服务 + 开机自启

| 能力 | 需要什么 | 说明 |
|---|---|---|
| 接收仪表数据（7000） | `INTERNET` | 只是个 ServerSocket，普通权限 |
| FTP 2221 / 30510 | `INTERNET` | 出站 TCP |
| **免重启拉起（可选兜底）** | 不需要额外权限 | 本地 adb 走 127.0.0.1:5050，只要 `INTERNET` |
| **App 退出/重启后仍能收** | `FOREGROUND_SERVICE` | 接收端在 `SrReceiverService` 里，START_STICKY |
| **免重启拉起（可选）** | 无（`INTERNET` 即可） | `LocalAdb` 连 `127.0.0.1:5050`，key 本机生成 |
| **车机重启自动就绪** | `RECEIVE_BOOT_COMPLETED` | `BootReceiver` → `ensureStarted()` |

**adb 是可选的兜底，不是必需**：主链路（FTP 投文件 + 30510 执行命令）不依赖 adb。仪表助手用 adb 是为了借 shell 起 nc 中继、用 `app_process` 读 CarProperty、`cmd notification allow_listener` 自授权；本 App 只在一种情况下用它——**30510 直连不通**（部分固件「TCP 连得上、帧正确、返回 0 字节」）而你又不想为此重启仪表时，用 shell 直接执行 `sh /data/sr/srbootinstall.sh` 与 `sh /data/sr/srboot.sh`。

**私钥不内置**：首次在面板点「申请授权」时，在车机上随机生成 RSA-2048 存进 `SharedPreferences`；adbd 随即弹「允许 USB 调试」，你点允许后公钥写入 `/data/misc/adb/adb_keys`，长期有效。想换钥匙点「重新授权」。APK 里没有任何密钥，换车、换包都不会把它带出去。

**部署流程不会主动触发授权弹框**：等用户抬头点屏幕可能要 3 分钟，会把部署卡死。所以 `pickShell` 只在“已授权”时用 adb，否则在日志里提示「先在面板点申请授权」。执行顺序固定：30510（无需授权、最快）→ 本地 adb。

**但接收端必须常驻**：仪表侧 `srstream.sh` 是"仪表主动连车机 7000"的循环。早期实现在 `MainActivity` 里开 socket、`onDestroy` 里关，结果是 App 一退出、或车机重启后没人监听，仪表连 7000 被拒、反复重连，SR 画面永远不来。现在：

- `SrReceiverService`（前台服务）持有唯一的 `SrTcpReceiver`，`START_STICKY`，被系统杀掉会自动重建；
- `BootReceiver` 在 `BOOT_COMPLETED` 时拉起它；
- `MainActivity` 只 `setListener/clearListener` 订阅，退出不停服务；
- 订阅时会立刻补发缓存的最近一帧，页面打开即有画面，不用等下一个 0.25 s 周期。

> 注意：Android 的"新装应用处于 stopped 状态"规则仍然适用——**装完必须手动打开一次**，之后的开机自启才会生效。

### 4.3.3 权限：不需要 adb，但需要前台服务 + 开机自启

| 能力 | 需要什么 | 说明 |
|---|---|---|
| 接收仪表数据（7000） | `INTERNET` | 只是个 ServerSocket，普通权限 |
| FTP 2221 / 30510 | `INTERNET` | 出站 TCP |
| **免重启拉起（可选兜底）** | 不需要额外权限 | 本地 adb 走 127.0.0.1:5050，只要 `INTERNET` |
| **App 退出/重启后仍能收** | `FOREGROUND_SERVICE` | 接收端在 `SrReceiverService` 里，START_STICKY |
| **免重启拉起（可选）** | 无（`INTERNET` 即可） | `LocalAdb` 连 `127.0.0.1:5050`，key 本机生成 |
| **车机重启自动就绪** | `RECEIVE_BOOT_COMPLETED` | `BootReceiver` → `ensureStarted()` |

**adb 是可选的兜底，不是必需**：主链路（FTP 投文件 + 30510 执行命令）不依赖 adb。仪表助手用 adb 是为了借 shell 起 nc 中继、用 `app_process` 读 CarProperty、`cmd notification allow_listener` 自授权；本 App 只在一种情况下用它——**30510 直连不通**（部分固件「TCP 连得上、帧正确、返回 0 字节」）而你又不想为此重启仪表时，用 shell 直接执行 `sh /data/sr/srbootinstall.sh` 与 `sh /data/sr/srboot.sh`。

**私钥不内置**：首次在面板点「申请授权」时，在车机上随机生成 RSA-2048 存进 `SharedPreferences`；adbd 随即弹「允许 USB 调试」，你点允许后公钥写入 `/data/misc/adb/adb_keys`，长期有效。想换钥匙点「重新授权」。APK 里没有任何密钥，换车、换包都不会把它带出去。

**部署流程不会主动触发授权弹框**：等用户抬头点屏幕可能要 3 分钟，会把部署卡死。所以 `pickShell` 只在“已授权”时用 adb，否则在日志里提示「先在面板点申请授权」。执行顺序固定：30510（无需授权、最快）→ 本地 adb。

**但接收端必须常驻**：仪表侧 `srstream.sh` 是"仪表主动连车机 7000"的循环。早期实现在 `MainActivity` 里开 socket、`onDestroy` 里关，结果是 App 一退出、或车机重启后没人监听，仪表连 7000 被拒、反复重连，SR 画面永远不来。现在：

- `SrReceiverService`（前台服务）持有唯一的 `SrTcpReceiver`，`START_STICKY`，被系统杀掉会自动重建；
- `BootReceiver` 在 `BOOT_COMPLETED` 时拉起它；
- `MainActivity` 只 `setListener/clearListener` 订阅，退出不停服务；
- 订阅时会立刻补发缓存的最近一帧，页面打开即有画面，不用等下一个 0.25 s 周期。

> 注意：Android 的"新装应用处于 stopped 状态"规则仍然适用——**装完必须手动打开一次**，之后的开机自启才会生效。

## 4.4 屏幕适配（2K / 宽屏）

车机屏 2560×1440 及以上时，三条链路共同保证不糊、不被裁、字看得清：

| 环节 | 做法 | 位置 |
|---|---|---|
| 布局视口 | 页面带 `viewport` meta（`width=device-width,initial-scale=1`）；WebView 开 `setUseWideViewPort` / `setLoadWithOverviewMode`，关双击缩放与系统字体缩放（`setTextZoom(100)`） | `index.html` head、`MainActivity` |
| 渲染像素 | 预算上限 **2560×1440**。dpr=2 的 2K 屏若不设限会渲染到 5120×2880（4 倍开销）；超预算时自动降到 1.33 等比例 | `pickPixelRatio()` |
| UI 字号 | 以 1280 CSS 宽为基准，`--u = innerWidth/1280`（上限 2.4），所有 HUD/面板/按钮尺寸用 `calc(px*var(--u))`。dpr=1 的 2K（视口 2560）自动放大 2 倍，dpr=2 的 2K（视口 1280）保持 1 倍，两种情况视觉一致 | `applyUiScale()` + CSS |

现场调参：URL 加 `?dpr=1.5` 可强制指定像素比，用来对比不同渲染倍率的帧率。

已核对的三组视口（截图见 `sr_preview/2K适配_*.png`）：

| 场景 | CSS 视口 | dpr | 实际画布 |
|---|---|---|---|
| 2K 屏 mdpi | 2560×1440 | 1.00 | 2528×1344 |
| 2K 屏 xhdpi | 1280×720 | 2.00 | 2496×1248 |
| 超宽屏 | 1920×720 | 1.00 | 1888×624 |

Manifest 侧：`largeHeap=true`（WebGL 纹理）、`resizeableActivity=true`、`supports-screens` 声明 xlargeScreens/anyDensity、`configChanges` 含 density 与 screenLayout，避免插拔/分屏时重建 Activity 丢帧。

## 5. 验证与排障

| 层 | 观察点 | 期望 |
|---|---|---|
| 端口 | `adb shell netstat -an \| grep 700` | `LISTEN`（7000，或退避后的 7001/7002） |
| 连接 | `adb logcat -s SrTcp` | `listen on 7000`、`conn #1 from 172.20.1.40:xxxxx` |
| 帧 | 页面面板「累计帧 / 帧龄」 | 帧龄 < 1500 ms 时显示「保活」，fade=1.00 |
| 目标 | 面板「目标 n / 5 槽」+ 画面 | 与 `V7..V11` 中有效槽数一致 |
| 无帧 | 停推 2.2 s 后 | 整层隐藏（draw call 明显下降），只剩自车与地面 |
| 解析失败 | 面板「原生接收」尾部红字 / `SrTcp` 日志 | 无 `parse:` 错误 |

## 6. 契约要点（改动前必读）

| 项 | 值 | 说明 |
|---|---|---|
| 原点 | 自车后轴中心 + 落地平面 | 自车车体在 z 上需前移一个轴距 |
| 轴 | x 向前 → worldZ 正；y 向左 → worldX 正 | 帧内单位 **mm**，前端 `/1000` 转米 |
| angle | 度，0 = 车头朝前 | 仪表当前恒 0 |
| 哨兵 | `x=-60, y=-8, angle=-128` | `type==0` 或 `x==0` 即无效，接收端已过滤 |
| 可见范围 | `-14 m ~ +95 m` | 超出即隐藏（前端 `OBJ_FAR`） |
| 车道线 | 4 条 `ll/l/r/rr`，按 `LP` 顺序 `l,r,ll,rr` | 当前只有 `c0`（横向偏移），c1/c2/c3 恒 0 |
| 保活 | 1500 ms 内完全不降透明 | `SR_HOLD_MS` |
| 渐隐 | 1500→2200 ms 线性淡出，之后整层隐藏 | `SR_FADE_MS` |
| 类型 | 0 未知/1 行人/2 轿车/3 大巴/4 货车/5 自行车/6 摩托/7 三轮车 | 8 种均有专用程序化模型（5 自行车、7 三轮车为新增） |

## 7. 待确认（不影响主链路）

1. `LP` 语义：实测 `l=1.7, r=-1.8, ll=0.4, rr=-0.4`，按文档原样当横向偏移用；
   若 `ll/rr` 应在 `l/r` 外侧，则是仪表侧字段顺序问题，需双端对齐。
2. `type` 枚举实测只出现 `2`、`4`，其余取值待对照 DTD。
3. 锥桶 `C1..C5` 在 8295 平台上恒 0（死信号），渲染层已就绪但不会显示。
4. 车道线曲率：`LP` 仅 1 个标量，弯道会呈直线。

## 8. 红线

- 不改 SR 层以外的视觉体系（车模、天空、光照、色调）。
- 不改 24 行帧顺序与 `Vn` 五元组结构（车机端硬解析契约）。
- 仪表侧 `p7boot.sh` 只允许 `srbootinstall.sh` 原地追加一行，不重写。

## 9. 与《P7-SR 取数与重绘入门》的对齐记录

资料来源：`P7-SR-取数与重绘入门.zip`（71 个原厂 getter 字典 + 类型表 + 教学 demo）。它比 P7Show 文档更贴近固件本体（带 binutils 文件偏移），但同样**没有实车样本**。

### 9.1 已采纳

| 项 | 我们原来的做法 | 现在 |
|---|---|---|
| `LO`（C1/C2/C3 高阶系数） | `srparse.awk` 取了，但 `SrFrameCodec` 丢弃、`order` 恒为 0 | 编解码透传为 `order[c1,c2,c3]`，前端可按三次曲线绘制 |
| 车道弯曲 | 只有 `c0`，画等偏移直线带 | `x(s)=c0+c1·s+c2·s²+c3·s³`，由 `LANE_GAIN` 控制，**默认 0（保持直线，观感不变）** |

现场调参：`__SR.setLaneGain(0.5)` 或预览地址加 `?gain=0.5`；`__SR.order()` 看仪表给的原值。

> 默认关的原因：文档明确 `LO` 的量纲未标定，原厂还要乘材质系数（3 / 0.4375 / 0.01 / 0.0001）且取相反数。凭猜的增益画弯道会把线画歪，必须现场看值定标。

### 9.2 尚未采纳（需要真实样本）

| 项 | 现状 | 为什么先不动 |
|---|---|---|
| 双层状态校验 | 只判 `type==0 / x==0` | 真实回复是 `((A,B,C,int64 D),E)`，文档要求 A/E 非 0 一律丢弃。改 `srparse.awk` 需要真实回包验证嵌套括号切分 |
| 7–11 槽 | 只取 1–5 槽（成组 `sd_info`） | 7–11 槽是**独立 getter**（`x/y/angle/type/color` 各一个），契约要扩到 11 槽 |
| 时效规则 | 保活 1500 ms / 渐隐 2200 ms | 文档建议车道/ALC 300 ms、周车 250 ms、同组 ≤80 ms。收紧会影响现有观感，等实测帧率再定 |

### 9.3 一个必须先验证的分歧

这份资料用**方法调用**逐字段读：`gdbus call --method <接口>.get_host_xxx`；
我们用的是 `org.freedesktop.DBus.Properties.GetAll` 一次拿全部属性。

71 个字段逐个调在 3.85 Hz 下不可行（每次进程启动约 100 ms → 7 s/帧），GetAll 是唯一现实路径。
**但如果该固件只暴露方法、不暴露属性，GetAll 会返回空** —— 上车第一件事就是确认这条：

```sh
gdbus call --session --dest com.xiaopeng.DomainController.Cluster \
  --object-path /com/xiaopeng/DomainController/Cluster \
  --method org.freedesktop.DBus.Properties.GetAll com.xiaopeng.DomainController.Cluster | head -c 400
```
