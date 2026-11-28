#!/bin/sh
# srwatch.sh —— 30 s 周期看门狗：取数进程消失则重拉
#
# 进程存活判定用 pid 文件 + kill -0，不再依赖 ps 的 cmdline 列：
# 仪表上的 ps 不输出完整命令行，按 "$DIR/[s]srfwd" 匹配永远失败，
# 曾导致每 30 s 误判"已死"并重复拉起一个 srfwd（进程越积越多）。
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
PER_CONN=${SR_PER_CONN:-0}
mkdir -p "$DIR/log" 2>/dev/null
log() { echo "$(date '+%F %T') $*" >> "$DIR/log/srwatch.log"; }

# 与 srboot.sh 保持同一套模式判定：srfwd 二进制优先，其次 srmon.on，最后轮询
MODE=stream
if [ -f "$DIR/srmon.on" ] && [ -f "$DIR/srmon.sh" ]; then MODE=mon; fi
if [ -f "$DIR/srfwd" ]; then MODE=fwd; fi
case "$MODE" in
  fwd) PROG=srfwd ;;
  mon) PROG=srmon.sh ;;
  *)   PROG=srstream.sh ;;
esac

# 单实例保护：只认 /proc/<pid>/cmdline 里 argv[2] 恰好是本脚本的进程。
# 不能用 ps | grep —— 仪表上的 ps 不输出完整命令行，而 grep 还会把
# "执行本条命令的父 shell"一起匹配进来（它的命令行里也含脚本路径），
# 结果新实例误判"已有一个在跑"，立刻 exit 0，看门狗一直起不来。
me=$$
if [ -f "$DIR/srwatch.pid" ]; then
  old=$(cat "$DIR/srwatch.pid" 2>/dev/null)
  if [ -n "$old" ] && [ "$old" != "$me" ] && [ -r "/proc/$old/cmdline" ]; then
    a=$(tr '\0' '\n' < "/proc/$old/cmdline" 2>/dev/null | sed -n '2p')
    [ "$a" = "$DIR/srwatch.sh" ] && exit 0
  fi
fi
echo "$me" > "$DIR/srwatch.pid"

# fwd 模式：先看 pid 文件，再用 /proc 扫命令行兜底。
# 仪表上的 ps 不输出完整 cmdline，按路径 grep 永远失败（曾导致每 30 s 误重启）。
fwd_alive() {
  for f in srfwd_sh.pid srfwd.pid; do
    [ -f "$DIR/$f" ] || continue
    p=$(cat "$DIR/$f" 2>/dev/null)
    [ -n "$p" ] || continue
    kill -0 "$p" 2>/dev/null && return 0
  done
  for d in /proc/[0-9]*; do
    [ -r "$d/cmdline" ] || continue
    a=$(tr '\0' '\n' < "$d/cmdline" 2>/dev/null | sed -n '2p')
    [ "$a" = "$DIR/srfwd.sh" ] && return 0
  done
  return 1
}

alive() {
  if [ "$MODE" = "fwd" ]; then
    fwd_alive
  else
    ps | grep -q "$DIR/[s]$PROG"
  fi
}

log "watchdog start pid=$me mode=$MODE"
while : ; do
  sleep 30
  # 日志体积兜底：车机不可达（没装/没起/网络断）时 srfwd 会每秒写一行重试日志，
  # 约 5 MB/天。srfwd 二进制内的错误限流要重新编译才生效，这里先按 1 MB 上限截断；
  # srfwd 是 O_APPEND 打开，截断后会从 0 继续追加，不会留下稀疏文件。
  for lf in srfwd.log srwatch.log boot.log srfwd.out; do
    if [ -f "$DIR/log/$lf" ]; then
      _sz=$(wc -c < "$DIR/log/$lf" 2>/dev/null)
      if [ -n "$_sz" ] && [ "$_sz" -gt 1048576 ]; then
        : > "$DIR/log/$lf"
        log "truncate $lf ($_sz bytes)"
      fi
    fi
  done
  alive && continue
  if [ -f /tmp/dbus_env ] || [ -n "$DBUS_SESSION_BUS_ADDRESS" ]; then
    case "$MODE" in
    fwd)
      SRFWD_CHILD=1 setsid sh "$DIR/srfwd.sh" "$PEER_IP" "$PEER_PORT" \
        >> "$DIR/log/srfwd.out" 2>&1 < /dev/null &
      ;;
    mon)
      SRMON_CHILD=1 setsid sh "$DIR/srmon.sh" "$PEER_IP" "$PEER_PORT" \
        >> "$DIR/log/srmon.out" 2>&1 < /dev/null &
      ;;
    *)
      SRSTREAM_CHILD=1 setsid sh "$DIR/srstream.sh" "$PEER_IP" "$PEER_PORT" "$PER_CONN" 0 \
        >> "$DIR/log/srstream.out" 2>&1 < /dev/null &
      ;;
    esac
    log "$PROG gone, restarted"
  else
    log "$PROG gone, dbus_env not ready, retry next round"
  fi
done
