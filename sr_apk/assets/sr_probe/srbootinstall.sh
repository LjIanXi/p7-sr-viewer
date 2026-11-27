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
        cp -f "$f" "$f.bak.$(date +%s)" 2>/dev/null
        if grep -vF "$KEY" "$f" > "$f.srtmp" 2>/dev/null; then
            mv -f "$f.srtmp" "$f"
            echo "$f: old line replaced"
        else
            rm -f "$f.srtmp" 2>/dev/null
            echo "$f: replace FAILED (原文件保持不变)"
            return 1
        fi
    else
        cp -f "$f" "$f.bak.$(date +%s)" 2>/dev/null
    fi

    # 文件末尾没有换行时先补一个，避免新行拼到上一条命令后面
    ensure_nl "$f"
    printf '%s\n' "$LINE" >> "$f"

    if grep -qxF "$LINE" "$f" 2>/dev/null; then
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

# 1) p7boot.sh（文档指定路径）
if [ -f "$PB" ]; then
    append_line "$PB"
else
    echo "p7boot: not found (仪表助手未安装)"
fi

# 2) rc.local 兜底：仅当 p7boot.sh 不存在（没有别的自启链可寄生）
if [ ! -f "$PB" ] && [ -f "$RC" ]; then
    mount -o remount,rw / 2>/dev/null
    append_line "$RC"
    sync
    mount -o remount,ro / 2>/dev/null
fi

sync
echo "VERIFY: count=$(grep -c "$KEY" "$PB" 2>/dev/null)"
echo "SRINST_OK"
