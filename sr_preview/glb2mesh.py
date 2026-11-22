import struct, json, sys, math

CT = {5120:('b',1),5121:('B',1),5122:('h',2),5123:('H',2),5125:('I',4),5126:('f',4)}
NCOMP = {'SCALAR':1,'VEC2':2,'VEC3':3,'VEC4':4,'MAT4':16}

def load_glb(path):
    d=open(path,'rb').read()
    magic,ver,total=struct.unpack('<III',d[:12])
    assert magic==0x46546C67 and ver==2
    off=12; js=None; binchunk=None
    while off<total:
        clen,ctype=struct.unpack('<II',d[off:off+8]); off+=8
        chunk=d[off:off+clen]; off+=clen
        if ctype==0x4E4F534A: js=json.loads(chunk.decode('utf-8').rstrip('\x00 '))
        elif ctype==0x004E4942: binchunk=chunk
    return js,binchunk

def read_accessor(js,buf,idx):
    a=js['accessors'][idx]
    fmt,size=CT[a['componentType']]; n=NCOMP[a['type']]
    bv=js['bufferViews'][a['bufferView']]
    stride=bv.get('byteStride', size*n)
    base=bv.get('byteOffset',0)+a.get('byteOffset',0)
    out=[]
    for i in range(a['count']):
        vals=struct.unpack_from('<'+fmt*n, buf, base+i*stride)
        out.append(vals)
    return out

def mat_mul(a,b):
    # column-major 4x4
    out=[0]*16
    for c in range(4):
        for r in range(4):
            s=0
            for k in range(4): s+=a[k*4+r]*b[c*4+k]
            out[c*4+r]=s
    return out

def mat_apply(m,v):
    x,y,z=v
    return (m[0]*x+m[4]*y+m[8]*z+m[12], m[1]*x+m[5]*y+m[9]*z+m[13], m[2]*x+m[6]*y+m[10]*z+m[14])

def extract(path):
    js,buf=load_glb(path)
    tris=[]
    def walk(node_idx, parent):
        node=js['nodes'][node_idx]
        m=node.get('matrix')
        local=list(m) if m else [1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1]
        # TRS
        if 'translation' in node:
            t=node['translation']; local=mat_mul(local,[1,0,0,0,0,1,0,0,0,0,1,0,t[0],t[1],t[2],1])
        if 'rotation' in node:
            x,y,z,w=node['rotation']
            R=[1-2*(y*y+z*z),2*(x*y+z*w),2*(x*z-y*w),0, 2*(x*y-z*w),1-2*(x*x+z*z),2*(y*z+x*w),0, 2*(x*z+y*w),2*(y*z-x*w),1-2*(x*x+y*y),0, 0,0,0,1]
            local=mat_mul(local,R)
        if 'scale' in node:
            s=node['scale']; local=mat_mul(local,[s[0],0,0,0,0,s[1],0,0,0,0,s[2],0,0,0,0,1])
        world=mat_mul(parent,local)
        if 'mesh' in node:
            mesh=js['meshes'][node['mesh']]
            for prim in mesh['primitives']:
                if 'POSITION' not in prim['attributes']: continue
                pos=read_accessor(js,buf,prim['attributes']['POSITION'])
                if 'indices' in prim:
                    idx=[x[0] for x in read_accessor(js,buf,prim['indices'])]
                else:
                    idx=list(range(len(pos)))
                for i in range(0,len(idx)-2,3):
                    tri=[mat_apply(world,pos[idx[i+j]]) for j in range(3)]
                    tris.append(tri)
        for ch in node.get('children',[]): walk(ch,world)
    roots=js.get('scenes',[{}])[js.get('scene',0)].get('nodes',[])
    for r in roots: walk(r,[1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1])
    return tris

if __name__=='__main__':
    path=sys.argv[1]
    tris=extract(path)
    xs=[v[0] for t in tris for v in t]; ys=[v[1] for t in tris for v in t]; zs=[v[2] for t in tris for v in t]
    print('%s tris=%d X[%.3f,%.3f] Y[%.3f,%.3f] Z[%.3f,%.3f]'%(path.split('/')[-1],len(tris),min(xs),max(xs),min(ys),max(ys),min(zs),max(zs)))
