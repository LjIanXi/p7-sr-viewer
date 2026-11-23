# 车机SR（p7-sr-viewer）

小鹏 P7（8295 车机 + i.MX6 仪表）上的 SR 渲染层：从仪表取数，在车机 WebView 里渲染成 3D 车道场景。

不需要 root、不需要 adb、不依赖 P7Show 主程序——装 APK、点一次「一键部署」即可。

```
仪表（Linux/ARM, root）                车机（Android 8295）
┌────────────────────────┐            ┌──────────────────────────┐
│ srfwd  常驻 godbus 订阅 │  TCP 7000  │ SrTcpReceiver             │
│   ↓ 24 行 key=value     │ ─────────► │   ↓ SRFrame/v1 JSON       │
│ 车道/目标/锥桶/车速      │            │ WebView + three.js 渲染   │
└────────────────────────┘            └──────────────────────────┘
```

## 目录

| 路径 | 内容 |
|---|---|
| `sr_apk/` | Android 工程（无 Gradle，`sh build.sh` 直接构建）。Java 源码、投送仪表的脚本、单测 |
| `sr_fwd/` | 仪表端常驻取数（Go + godbus），已附 linux/arm 静态二进制 |
| `sr_preview/` | 3D 渲染页面 `sr_live.html`（three.js），构建时生成为 `assets/index.html` |

详细实现文档见 [`sr_apk/README.md`](sr_apk/README.md)，其中第 0 节是当前版本（v1.6.8）的状态与实车字段语义。

## 快速开始

```sh
# 1. 仪表端取数（可选，仓库已附预编译二进制）
cd sr_fwd
GOOS=linux GOARCH=arm GOARM=7 CGO_ENABLED=0 go build -ldflags "-s -w" -o srfwd

# 2. 车机 APK
cd ../sr_apk
SR_TOOLS=/path/to/tools sh build.sh     # 产物 dist/SRViewer_v*.apk

# 3. 离线看效果（无需车机）
#    浏览器直接打开 sr_preview/sr_live.html，默认模拟数据源
```

构建需要 JDK + Android build-tools + `android.jar` + AOSP testkey，目录约定见 `sr_apk/build.sh` 开头。

## 部署流程

装 APK → **打开一次**（Android 对新装应用的限制，不打开不会开机自启）→ 右侧「仪表部署」→「一键部署」。

会推 11 个文件到仪表 `/data/sr/`、在 `p7boot.sh` 追加一行自启、并通过 30510 通道立即拉起进程（免重启）。

「一键还原」会停进程、删自启行、删整个 `/data/sr`。

> 仪表 FTP 地址与账号在部署面板里填写，仓库代码中不含任何凭据。

## 关于数据

几个反直觉但已实测确认的点，改代码前务必知道：

- **`LL` 是每条车道线的有效长度**（米），不是固定 45 m。停车时只有 15，跟车 60~80，开阔路段 150+。
  高阶系数 `LO` 必须在 `LL` 处评估——在 45 m 处评估，三次项会爆炸，停车时算出 17.9 m 而行驶时只有 0.73 m。
- **D-Bus 属性名是下划线**（`host_elane_status_l`），不是连字符。
- **值是四元组** `[0, 0, 值, 时间戳]`，取下标 2；目标车 `host_vehicle_N_sd_info` 还要再往里一层取 5 元数组。
- **仪表只在数值变化时推送**，所以停车时帧率只有 1~2 Hz 是正常现象，行驶时才有 15~30。

## 版本

v1.6.8（versionCode 43）
