#!/system/bin/sh
# srframe.sh —— 取一帧 SR 精简数据到 stdout（24 行 key=value）
# 定位顺序：脚本自身目录 → /data/sr → gdbus GetAll → awk 组帧
SELF_DIR=$(cd "$(dirname "$0")" && pwd 2>/dev/null)
[ -n "$SELF_DIR" ] || SELF_DIR=$(dirname "$0")
[ -f "$SELF_DIR/srparse.awk" ] || SELF_DIR=/data/sr
DIR="$SELF_DIR"
mkdir -p "$DIR/log" 2>/dev/null

# D-Bus 会话地址：地址里的随机串每次开机都变，不能写死。
# 顺序与仪表助手（已跑通）一致：环境变量 → /tmp/dbus_env → /tmp/dbus-* socket → 其它进程 environ
[ -f /tmp/dbus_env ] && . /tmp/dbus_env 2>/dev/null
if [ -z "$DBUS_SESSION_BUS_ADDRESS" ]; then
  for p in /tmp/dbus-*; do
    if [ -S "$p" ]; then
      DBUS_SESSION_BUS_ADDRESS="unix:path=$p"
      export DBUS_SESSION_BUS_ADDRESS
      break
    fi
  done
fi
if [ -z "$DBUS_SESSION_BUS_ADDRESS" ]; then
  for f in /proc/[0-9]*/environ; do
    v=$(tr '\0' '\n' < "$f" 2>/dev/null | grep -m1 '^DBUS_SESSION_BUS_ADDRESS=')
    if [ -n "$v" ]; then
      export "$v"
      break
    fi
  done
fi

if ! command -v gdbus >/dev/null 2>&1; then
  echo "FAIL $(date '+%F %T') gdbus-missing" >> "$DIR/log/srframe.err"
  exit 1
fi

T="$DIR/.g.$$"
gdbus call --session \
  --dest com.xiaopeng.DomainController.Cluster \
  --object-path /com/xiaopeng/DomainController/Cluster \
  --method org.freedesktop.DBus.Properties.GetAll \
  com.xiaopeng.DomainController.Cluster > "$T" 2>"$DIR/log/srframe.err"

if [ ! -s "$T" ]; then
  echo "FAIL $(date '+%F %T') bus=${DBUS_SESSION_BUS_ADDRESS:-none} gdbus-empty" >> "$DIR/log/srframe.err"
  rm -f "$T"
  exit 1
fi

awk -f "$DIR/srparse.awk" "$T"
rm -f "$T"
