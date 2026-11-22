#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""生成车机 SR 的启动图标（多密度 PNG）。

图案：俯视车辆 + 四角感知框 + 向前发散的感知射线 + 透视车道线。
先用 1024 超采样绘制再降采样，保证边缘平滑。

用法：python tools/make_icon.py
产物：res/mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png
"""
import os
from PIL import Image, ImageDraw, ImageFilter

S = 1024                      # 超采样画布
HERE = os.path.dirname(os.path.abspath(__file__))
RES = os.path.join(os.path.dirname(HERE), 'res')

DENSITIES = [('mdpi', 48), ('hdpi', 72), ('xhdpi', 96),
             ('xxhdpi', 144), ('xxxhdpi', 192)]

BG_TOP = (32, 54, 74)         # #20364a
BG_BOT = (9, 15, 22)          # #090f16
CYAN = (56, 210, 255)
WHITE = (238, 244, 250)


def vgrad(size):
    """竖向渐变底图。"""
    g = Image.new('RGB', (1, size))
    for y in range(size):
        t = y / (size - 1)
        g.putpixel((0, y), tuple(
            int(BG_TOP[i] + (BG_BOT[i] - BG_TOP[i]) * t) for i in range(3)))
    return g.resize((size, size))


def main():
    # ---- 底：圆角矩形 + 竖向渐变
    im = Image.new('RGBA', (S, S), (0, 0, 0, 0))
    mask = Image.new('L', (S, S), 0)
    ImageDraw.Draw(mask).rounded_rectangle(
        [0, 0, S - 1, S - 1], radius=int(S * 0.225), fill=255)
    im.paste(vgrad(S), (0, 0), mask)

    # 顶部一点天光，避免整块死黑
    glow = Image.new('RGBA', (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(glow).ellipse([-S * 0.35, -S * 0.85, S * 1.35, S * 0.28],
                                 fill=(90, 160, 210, 46))
    glow = glow.filter(ImageFilter.GaussianBlur(int(S * 0.09)))
    im = Image.alpha_composite(im, Image.composite(
        glow, Image.new('RGBA', (S, S), (0, 0, 0, 0)), mask))

    d = ImageDraw.Draw(im)

    # ---- 车道线：两条淡白透视线，只出现在感知框下方（车前方路面），不抢主体
    lane_w = int(S * 0.014)
    d.line([(S * 0.150, S * 1.03), (S * 0.352, S * 0.400)],
           fill=(*WHITE, 58), width=lane_w)
    d.line([(S * 0.850, S * 1.03), (S * 0.648, S * 0.400)],
           fill=(*WHITE, 58), width=lane_w)

    # ---- 自车：白色圆角车身（俯视）+ 深色车窗 + 红色尾灯
    bw, bh = S * 0.235, S * 0.355
    bx, by = S * 0.5, S * 0.672
    d.rounded_rectangle([bx - bw / 2, by - bh / 2, bx + bw / 2, by + bh / 2],
                        radius=int(S * 0.062), fill=(*WHITE, 255))
    gw = bw * 0.80
    d.rounded_rectangle([bx - gw / 2, by - bh * 0.315, bx + gw / 2, by - bh * 0.075],
                        radius=int(S * 0.020), fill=(18, 26, 36, 255))
    d.rounded_rectangle([bx - gw / 2, by + bh * 0.070, bx + gw / 2, by + bh * 0.240],
                        radius=int(S * 0.018), fill=(18, 26, 36, 255))
    # 红色尾灯条（车尾朝下）
    d.rounded_rectangle([bx - bw * 0.32, by + bh * 0.395,
                         bx + bw * 0.32, by + bh * 0.452],
                        radius=int(S * 0.008), fill=(255, 42, 60, 255))

    # ---- 感知框：只画四角加粗的括号（不做完整矩形，避免"电视框"观感）
    mx, top_pad, bot_pad = S * 0.112, S * 0.105, S * 0.075
    x0, y0 = bx - bw / 2 - mx, by - bh / 2 - top_pad
    x1, y1 = bx + bw / 2 + mx, by + bh / 2 + bot_pad
    arm, lw = S * 0.140, int(S * 0.030)
    for (cxp, cyp, sx, sy) in ((x0, y0, 1, 1), (x1, y0, -1, 1),
                               (x0, y1, 1, -1), (x1, y1, -1, -1)):
        d.line([(cxp, cyp + sy * arm), (cxp, cyp), (cxp + sx * arm, cyp)],
               fill=(*CYAN, 250), width=lw, joint='curve')

    # ---- 导出各密度
    for name, px in DENSITIES:
        out_dir = os.path.join(RES, 'mipmap-' + name)
        os.makedirs(out_dir, exist_ok=True)
        out = im.resize((px, px), Image.LANCZOS)
        path = os.path.join(out_dir, 'ic_launcher.png')
        out.save(path, 'PNG', optimize=True)
        print('  %-9s %3dpx  %s' % (name, px, os.path.relpath(path, RES)))

    # 附一张 512 预览图，方便人工确认
    im.resize((512, 512), Image.LANCZOS).save(
        os.path.join(HERE, 'ic_launcher_preview.png'), 'PNG')
    print('  预览       512px  tools/ic_launcher_preview.png')


if __name__ == '__main__':
    main()
