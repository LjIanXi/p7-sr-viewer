#!/bin/sh
# srbootinstall.sh —— 装开机自启（幂等，只追加、不重写）
#
# 顺序遵循《P7Show SR 实现技术文档》2.4：
#   1) 首选往仪表既有的 /data/p7assist/p7boot.sh 原地追加一行（唯一允许的写入动作）；
#   2) 只有该文件不存在时（仪表助手没装），才退到 /etc/rc.d/rc.local 追加一行，
#      让 SR 有独立自启入口。
#
# 追加行写成「一条自带注释的完整行」，grep 路径即可定位和删除：
#   [ -f /data/sr/srboot.sh ] && sh /data/sr/srboot.sh >/dev/null 2>&1 &  # 车机SR 开机自启（勿删）
#
# 为什么必须带 & 和重定向：
#   `A && B &` 在 POSIX 里是 `(A && B) &`，异步列表**退出码恒为 0**。
#   这样即使 /data/sr/srboot.sh 不存在、或脚本本身语法错误，也不会让 p7boot.sh
#   在 set -e 下中途退出（那会连带干掉后面所有自启项）。
#   重定向 stdout/stderr 是为了不继承 p7boot 的输出通道，避免对端不读导致写阻塞。
#
# 由车机通过 30510 执行；30510 不通时由 App 侧从 FTP 读原文追加（失败回滚）。
LINE='[ -f /data/sr/srboot.sh ] && sh /data/sr/srboot.sh >/dev/null 2>&1 &  # 车机SR 开机自启（勿删）'
RC=/etc/rc.d/rc.local
PB=/data/p7assist/p7boot.sh
KEY='/data/sr/srboot.sh'

chmod 755 /data/sr/srparse.awk /data/sr/srframe.sh /data/sr/srstream.sh \
          /data/sr/srmon.awk /data/sr/srmon.sh \
          /data/sr/srfwd /data/sr/srfwd.sh \
          /data/sr/srboot.sh /data/sr/srwatch.sh \
          /data/sr/srbootinstall.sh /data/sr/srbootuninstall.sh 2>/dev/null

# 文件末尾没有换行时先补一个，避免新行拼到上一条命令后面
ensure_nl() {
    f="$1"
    [ -s "$f" ] || return 0
    if [ -n "$(tail -c 1 "$f" 2>/dev/null)" ]; then
        printf '\n' >> "$f"
    fi
}

# 写入后语法自检：截断/编码错乱会让 rc.local 之类的启动脚本变成半行，
# 开机时执行到坏行就中断，排在后面的自启项（含仪表主程序）全都不启动。
# 这里用 sh -n 做纯语法检查，失败立刻用 .srbak 回滚，宁可自启不生效也不能写坏原文件。
syntax_guard() {
    f="$1"
    if sh -n "$f" >/dev/null 2>&1; then
        return 0
    fi
    echo "$f: 语法校验失败，尝试回滚"
    if [ -f "$f.srbak" ]; then
        cp -f "$f.srbak" "$f" 2>/dev/null && echo "$f: 已回滚到 .srbak" || echo "$f: 回滚失败，请人工检查"
    else
        echo "$f: 无备份可回滚，请人工检查"
    fi
    return 1
}

append_line() {
    f="$1"
    [ -f "$f" ] || return 0

    # 已有标记：内容一致直接跳过；内容不一致（老版本格式）就替换掉。
    # 只做"有就跳过"的话，已经部署过的仪表永远升不到新格式。
    if grep -q "$KEY" "$f" 2>/dev/null; then
        if grep -qxF "$LINE" "$f" 2>/dev/null; then
            echo "$f: already up to date"
            return 0
        fi
        cp -f "$f" "$f.srbak" 2>/dev/null   # 固定名备份，覆盖式，卸载时一并删除
        if grep -vF "$KEY" "$f" > "$f.srtmp" 2>/dev/null; then
            mv -f "$f.srtmp" "$f"
            echo "$f: old line replaced"
        else
            rm -f "$f.srtmp" 2>/dev/null
            echo "$f: replace FAILED (原文件保持不变)"
            return 1
        fi
    else
        cp -f "$f" "$f.srbak" 2>/dev/null   # 固定名备份，覆盖式，卸载时一并删除
    fi

    # 文件末尾没有换行时先补一个，避免新行拼到上一条命令后面
    ensure_nl "$f"
    printf '%s\n' "$LINE" >> "$f"

    if grep -qxF "$LINE" "$f" 2>/dev/null; then
        # 写完先过语法关；不过就回滚，绝不让原文件停在半损坏状态
        if ! syntax_guard "$f"; then
            echo "$f: 已回滚（自启未安装）"
            return 1
        fi
        # 追加在末尾之后不执行的情况：上游在结尾写了 exit
        if grep -qE '^[[:space:]]*exit([[:space:]]|$)' "$f" 2>/dev/null; then
            echo "$f: appended (WARN 文件内含 exit，若其位于本行之前则不会执行)"
        else
            echo "$f: appended"
        fi
        return 0
    fi
    echo "$f: append FAILED"
    return 1
}

# 1) p7boot.sh（首选：只往助手自己的启动链追加一行，零系统侵入）
INSTALLED=0
if [ -f "$PB" ]; then
    append_line "$PB" && INSTALLED=1
else
    echo "p7boot: not found (仪表助手未安装)"
fi

# 2) rc.local：**默认不写**，只有显式传 SR_ALLOW_RC=1 才碰系统分区。
#    写 rc.local 需要 remount rw，一旦写入被打断就可能留下半行、导致开机中断
#    （已有车友因此仪表黑屏）。需要的人在设置里显式打开。
if [ ! -f "$PB" ] && [ "${SR_ALLOW_RC:-0}" = "1" ] && [ -f "$RC" ]; then
    mount -o remount,rw / 2>/dev/null
    # 中途被打断（进程被杀/掉电/网络断）时也必须把根分区恢复只读，
    # 否则分区停在 rw 上，开机校验/挂载可能失败。
    trap 'mount -o remount,ro / 2>/dev/null; sync' EXIT INT TERM
    append_line "$RC" && INSTALLED=1
    sync
    mount -o remount,ro / 2>/dev/null
    trap - EXIT INT TERM
elif [ ! -f "$PB" ]; then
    echo "rc.local: 已禁用（SR_ALLOW_RC != 1），本次不装自启"
fi

sync
echo "VERIFY: count=$(grep -c "$KEY" "$PB" 2>/dev/null)"
if [ "$INSTALLED" = "1" ]; then
    echo "SRINST_OK"
else
    echo "SRINST_NONE"
fi
