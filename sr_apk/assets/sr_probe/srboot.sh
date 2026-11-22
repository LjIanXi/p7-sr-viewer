#!/system/bin/sh
# srboot.sh —— 开机引导：幂等拉起 srstream + 看门狗
# 安装位置：/data/sr/（不放 /data/p7assist/ 里，避免被仪表助手卸载时 rm -rf 连带删掉）
SELF_DIR=$(cd "$(dirname "$0")" && pwd 2>/dev/null)
[ -n "$SELF_DIR" ] || SELF_DIR=$(dirname "$0")
[ -d "$SELF_DIR" ] || SELF_DIR=/data/sr
DIR="$SELF_DIR"
PEER_IP=${SR_PEER_IP:-172.20.1.45}
PEER_PORT=${SR_PEER_PORT:-7000}
# 车机的实际监听端口由部署时写入 $DIR/port（7000 被同类程序占用时会退到 7001/7002）
if [ -f "$DIR/port" ]; then
  _p=$(cat "$DIR/port" 2>/dev/null)
  [ -n "$_p" ] && PEER_PORT=$_p
fi
PER_CONN=${SR_PER_CONN:-100}

[ -f "$DIR/srstream.sh" ] || exit 0
mkdir -p "$DIR/log" 2>/dev/null
log() { echo "$(date '+%F %T') $*" >> "$DIR/log/boot.log"; }

# 权限兜底（FTP 写入的文件常见 644；这里不依赖 x 位，全部用 sh 调用）
chmod 755 "$DIR/srparse.awk" "$DIR/srframe.sh" "$DIR/srstream.sh" \
          "$DIR/srboot.sh" "$DIR/srwatch.sh" \
          "$DIR/srbootinstall.sh" "$DIR/srbootuninstall.sh" 2>/dev/null

log "boot start peer=$PEER_IP:$PEER_PORT"

# 幂等：srstream 已在跑就跳过
# 只认本目录的进程：P7Show SR 的脚本同名，按裸文件名匹配会互相误判
if ps | grep -q "$DIR/[s]rstream.sh"; then
  log "srstream already running, skip"
else
  i=0
  while [ $i -lt 120 ]; do
    [ -f /tmp/dbus_env ] && break
    sleep 0.5
    i=$((i + 1))
  done
  [ -f /tmp/dbus_env ] || log "dbus_env not ready after 60s, try anyway"
  setsid sh "$DIR/srstream.sh" "$PEER_IP" "$PEER_PORT" "$PER_CONN" 0 \
    >> "$DIR/log/srstream.out" 2>&1 < /dev/null &
  log "srstream started pid=$!"
fi

# 看门狗
if [ -f "$DIR/srwatch.sh" ]; then
  if ps | grep -q "$DIR/[s]rwatch.sh"; then
    log "srwatch already running"
  else
    setsid sh "$DIR/srwatch.sh" >> "$DIR/log/srwatch.out" 2>&1 < /dev/null &
    log "srwatch started pid=$!"
  fi
fi
