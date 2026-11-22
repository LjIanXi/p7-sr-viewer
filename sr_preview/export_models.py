import struct, sys, os
exec(open('glb2mesh.py').read().split("if __name__")[0])

# 目标车型 → 文件 + 目标尺寸(长m,宽m,高m) + 朝向修正
# 世界坐标(X=横向, Y=高, Z=-前向)；Kenney 模型 Z=长轴 Y=高 → 直接映射
TARGETS = {
    'car':        ('kenney_sedan.glb',            4.6, 1.9, 1.5),
    'truck':      ('kenney_truck.glb',            8.0, 2.5, 3.2),
    'van':        ('kenney_van.glb',              5.5, 2.1, 2.4),
    'bus':        ('polypizza_bus.glb',          10.0, 2.5, 3.5),
    'pedestrian': ('polypizza_pedestrian_man.glb', 0.5, 0.5, 1.7),
    'motorcycle': ('polypizza_motorcycle.glb',    2.1, 0.8, 1.5),
    'scooter':    ('polypizza_scooter.glb',       2.1, 0.8, 1.5),
}

def export(name, path, tgt_l, tgt_w, tgt_h):
    tris = extract(path)
    xs=[v[0] for t in tris for v in t]; ys=[v[1] for t in tris for v in t]; zs=[v[2] for t in tris for v in t]
    # 源包围盒尺寸
    sx=max(xs)-min(xs); sy=max(ys)-min(ys); sz=max(zs)-min(zs)
    cx=(max(xs)+min(xs))/2; cz=(max(zs)+min(zs))/2; y0=min(ys)
    # 源: X=宽, Y=高, Z=长  → 目标: X=宽, Y=高, Z=长
    # 缩放: 让 X→tgt_w, Y→tgt_h, Z→tgt_l
    kx=tgt_w/sx; ky=tgt_h/sy; kz=tgt_l/sz
    out=[]
    for t in tris:
        for v in t:
            out.append((v[0]-cx)*kx)      # X 横向
            out.append((v[1]-y0)*ky)      # Y 高，底贴地=0
            out.append((v[2]-cz)*kz)      # Z 长轴
    with open(name+'.bin','wb') as f:
        f.write(struct.pack('<4sII', b'P7M1', len(out)//9, 1))  # magic, tris, version
        f.write(struct.pack('<%df'%len(out), *out))
    print('%-12s tris=%4d  file=%7dB'%(name, len(out)//9, os.path.getsize(name+'.bin')))
    return len(out)//9

if __name__=='__main__':
    os.makedirs('out',exist_ok=True)
    for name,(path,l,w,h) in TARGETS.items():
        if not os.path.exists(path): print('SKIP',name); continue
        export('out/'+name, path, l, w, h)
