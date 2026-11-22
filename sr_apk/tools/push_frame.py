#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
SR 帧注入工具：把 24 行帧文本按仪表 srstream.sh 的行为推给车机，
用于没有真实仪表时端到端验证「接收 → 解析 → 渲染」链路。

典型用法（APK 装在车机/手机上，USB 连着电脑）：

    # 1) 把车机 7000 端口映射到本机 17000
    adb forward tcp:17000 tcp:7000

    # 2) 连续推帧（默认 5Hz，按 q 或 Ctrl+C 停）
    python push_frame.py

    # 自定义端口 / 频率 / 次数
    python push_frame.py --port 17000 --hz 5 --count 200

    # 只推一帧看看解析结果
    python push_frame.py --count 1 --verbose

也可以把真实抓到的帧存成文件再回放：

    python push_frame.py --file sample_frame.txt

注意（文档 4.5 的经验）：发完一帧后要保持写通道约 0.6s 再关闭，
否则对端 readLine() 可能读不到完整帧。本脚本默认单帧也保持 0.6s。
"""

import argparse
import socket
import sys
import time

# 文档 3.8 实测帧（65 km/h 巡航），补齐为 24 行
DEFAULT_FRAME = """T={t}
G=1
S=65.0
SP=80
V7=2,0,41.9,0.3,0
V8=4,0,35.1,-3.2,0
V9=2,0,43.1,-2.3,0
V10=0,0,-60,-8.0,-128
V11=0,0,-60,-8.0,-128
LS=1,1,1,1
LL=75,75,68,68
LP=1.7,-1.8,0.4,-0.4
LO=0,0,0
C1=0
C2=0
C3=0
C4=0
C5=0
S1=2,41.9,0.3
S2=4,35.1,-3.2
S3=2,43.1,-2.3
S4=0,0,0
S5=0,0,0
S6=0,0,0
"""


def build_frame(t: float) -> str:
    return DEFAULT_FRAME.format(t=f"{t:.2f}")


def main() -> int:
    ap = argparse.ArgumentParser(description="向 SR 接收端推 24 行帧")
    ap.add_argument("--host", default="127.0.0.1", help="默认 127.0.0.1（配合 adb forward）")
    ap.add_argument("--port", type=int, default=17000, help="默认 17000")
    ap.add_argument("--hz", type=float, default=5.0, help="推帧频率，默认 5Hz（仪表实测约 3.85Hz）")
    ap.add_argument("--count", type=int, default=0, help="推多少帧，0=无限")
    ap.add_argument("--file", default=None, help="从文件读一帧（占位符 {t} 会被替换）")
    ap.add_argument("--hold", type=float, default=0.6, help="每帧后保持写通道秒数，默认 0.6")
    ap.add_argument("--verbose", action="store_true", help="打印每帧内容")
    args = ap.parse_args()

    if args.file:
        with open(args.file, "r", encoding="utf-8") as f:
            tmpl = f.read()
    else:
        tmpl = DEFAULT_FRAME

    interval = 1.0 / args.hz if args.hz > 0 else 0.2
    t0 = time.time()
    sent = 0

    print(f"[push] -> {args.host}:{args.port}  {args.hz}Hz  count={'∞' if args.count == 0 else args.count}")
    try:
        while args.count == 0 or sent < args.count:
            frame = tmpl.format(t=f"{time.time() - t0 + 48213.66:.2f}")
            lines = [ln for ln in frame.splitlines() if ln.strip()]
            if len(lines) != 24:
                print(f"[push] 警告：帧为 {len(lines)} 行，契约要求 24 行", file=sys.stderr)
            payload = "\n".join(lines) + "\n"

            s = socket.create_connection((args.host, args.port), timeout=5)
            s.sendall(payload.encode("utf-8"))
            time.sleep(args.hold)          # 先保持，再关，避免对端读不全
            try:
                s.shutdown(socket.SHUT_WR)
            except OSError:
                pass
            s.close()

            sent += 1
            if args.verbose:
                print(f"[push] #{sent} 首行 {lines[0]}  末行 {lines[-1]}  共 {len(lines)} 行")
            elif sent % 10 == 1:
                print(f"[push] 已发 {sent} 帧")

            # 单帧模式下不必再睡一个完整周期
            if args.count and sent >= args.count:
                break
            time.sleep(max(0.0, interval - args.hold))
    except KeyboardInterrupt:
        print("\n[push] 已停止")
    except OSError as e:
        print(f"[push] 连接失败：{e}\n        确认 adb forward 已建立，且 APK 的接收端面板显示端口", file=sys.stderr)
        return 1

    print(f"[push] 结束，共 {sent} 帧")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
