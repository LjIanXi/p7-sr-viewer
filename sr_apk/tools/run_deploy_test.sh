#!/bin/sh
# 部署器端到端测试：本机起假仪表 FTP → 跑一键部署/还原 → 断言远端结果
#
# 跑两轮：
#   1) 服务端同时支持 PASV/PORT —— AUTO 应选中 PASV
#   2) 服务端拒绝 PASV（--no-pasv）—— AUTO 必须自动降级到 PORT
#
# 用法：sh tools/run_deploy_test.sh
set -e

HERE=$(cd "$(dirname "$0")/.." && pwd)
TOOLS="/c/Users/27601/WorkBuddy/2026-11-13-13-49-04/p7-8295-assistant/tools"
JDK=$(echo "$TOOLS"/jdk/* | awk '{print $1}')
AJAR=$(echo "$TOOLS"/plat/*/android.jar | awk '{print $1}')
export PATH="$JDK/bin:$PATH"

cd "$HERE"
PORT=${SR_TEST_PORT:-12221}
ROOT=${SR_TEST_ROOT:-/tmp/icroot_test}
AJAR_WIN=$(cygpath -w "$AJAR" 2>/dev/null || echo "$AJAR")

rm -rf out_test
echo "== 编译"
javac -nowarn -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$AJAR" -classpath "$AJAR" \
  -d out_test \
  src/com/xiaopeng/chejisr/FtpClient.java \
  src/com/xiaopeng/chejisr/IcRpc.java \
  src/com/xiaopeng/chejisr/AdbKeyCodec.java \
  src/com/xiaopeng/chejisr/AdbCrypto.java \
  src/com/xiaopeng/chejisr/LocalAdb.java \
  src/com/xiaopeng/chejisr/SrDeployer.java \
  test/DeployTest.java 2>&1 | grep -av "bootstrap class path" || true

# 组装测试用 assets：sr_probe 全家 + srfwd 二进制。
# srfwd 平时不在 assets/sr_probe 下（只有 build.sh 打包时才从 sr_fwd/ 拷过去），
# 直接拿 assets/sr_probe 当资产目录会缺它，部署器读不到就整轮失败。
ASSETS=${SR_TEST_ASSETS:-/tmp/sr_test_assets}
rm -rf "$ASSETS"
mkdir -p "$ASSETS/sr_probe"
cp assets/sr_probe/* "$ASSETS/sr_probe/" 2>/dev/null || true
if [ -f ../sr_fwd/srfwd ]; then
    cp ../sr_fwd/srfwd "$ASSETS/sr_probe/srfwd"
else
    echo "!! 缺 ../sr_fwd/srfwd（先编译仪表端：cd sr_fwd && GOOS=linux GOARCH=arm GOARM=7 go build）"
    exit 1
fi

run_round() {
    name="$1"
    port="$2"
    root="$3"
    extra="$4"
    expect="$5"

    echo ""
    echo "======== 第 $name 轮：端口 $port ${extra} ========"
    rm -rf "$root"
    mkdir -p "$root"
    python tools/fake_ic_ftp.py --port "$port" --root "$root" $extra > /tmp/fakeftp_$port.log 2>&1 &
    FTP_PID=$!
    sleep 1.5
    head -1 /tmp/fakeftp_$port.log

    if java -cp "out_test;$AJAR_WIN" com.xiaopeng.chejisr.DeployTest 127.0.0.1 "$port" "$root" "$ASSETS/sr_probe" "$expect"; then
        ok=1
    else
        ok=0
    fi
    kill $FTP_PID 2>/dev/null || true
    wait $FTP_PID 2>/dev/null || true
    [ "$ok" = "1" ] || { echo "!! 第 $name 轮失败"; exit 1; }
}

run_round 1 "$PORT" "$ROOT" "" PASV
run_round 2 $((PORT + 1)) "${ROOT}_nopasv" "--no-pasv" PORT

echo ""
echo "== 全部通过（两轮）"
