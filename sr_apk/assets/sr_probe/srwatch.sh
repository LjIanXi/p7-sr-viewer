#!/system/bin/sh
# srwatch.sh —— 30 s 周期看门狗：srstream 消失则重拉
SELF_DIR=$(cd "$(dirname "$0")" && pwd 2>/dev/null)
[ -n "$SELF_DIR" ] || SELF_DIR=$(dirname "$0")
[ -d "$SELF_DIR" ] || SELF_DIR=/data/sr
DIR="$SELF_DIR"
PEER_IP=${SR_PEER_IP:-172.20.1.45}
PEER_PORT=${SR_PEER_PORT:-7000}
if [ -f "$DIR/port" ]; then
  _p=$(cat "$DIR/port" 2>/dev/null)
  [ -n "$_p" ] && PEER_PORT=$_p
fi
PER_CONN=${SR_PER_CONN:-100}
mkdir -p "$DIR/log" 2>/dev/null
log() { echo "$(date '+%F %T') $*" >> "$DIR/log/srwatch.log"; }

# 单实例保护：只让第一个实例值守
me=$$
first=$(ps | grep "$DIR/[s]rwatch.sh" | head -1 | awk '{print $1}')
if [ -n "$first" ] && [ "$first" != "$me" ]; then
  exit 0
fi

log "watchdog start pid=$me"
while : ; do
  sleep 30
  if ! ps | grep -q "$DIR/[s]rstream.sh"; then
    if [ -f /tmp/dbus_env ] || [ -n "$DBUS_SESSION_BUS_ADDRESS" ]; then
      SRSTREAM_CHILD=1 setsid sh "$DIR/srstream.sh" "$PEER_IP" "$PEER_PORT" "$PER_CONN" 0 \
        >> "$DIR/log/srstream.out" 2>&1 < /dev/null &
      log "srstream gone, restarted"
    else
      log "srstream gone, dbus_env not ready, retry next round"
    fi
  fi
done
