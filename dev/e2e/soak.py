# How low the preview's buffer got: soak.py OUTDIR TAG LATENCY_MS WARMUP_S
import sys,array,bisect,re,os
def rd(p,c):
    a=array.array('q'); a.frombytes(open(p,'rb').read()); a.byteswap()
    return list(zip(*[a[i::c] for i in range(c)]))
def q(v,p): return v[min(len(v)-1,int(p*len(v)))]
def dist(name,v):
    v=sorted(v); print(f'{name:46}'+''.join(f'{q(v,p):9.2f}' for p in(0,.001,.01,.5,.99,.999,.9999))+f'{v[-1]:9.2f}')
def main(tag,L,warm):
    o=f'{sys.argv[1]}/{tag}-'; L=float(L)
    A=rd(o+'arrivals.bin',3);D=dict(rd(o+'decoded.bin',2));F=rd(o+'feeds.bin',5);R=sorted(rd(o+'renders.bin',4));DN=dict(rd(o+'done.bin',2));T=rd(o+'ticks.bin',3);S=rd(o+'sends.bin',4)
    b=S[0][3]+int(warm)*10**9; e=S[-1][3]-10**9; h=(e-b)/3.6e12
    F=[f for f in F if b<=f[0]<e and f[4]==1]
    print(f'\n## {tag}: buffer {L} ms, {h*60:.1f} min measured, {len(F)} frames')
    print(f'{"ms":46}'+''.join(f'{x:>9}' for x in('min','p0.1','p1','p50','p99','p99.9','p99.99','max')))
    left=[(f[0]-f[2])/1e6 for f in F]
    dist('buffer LEFT when a frame reaches the scanner',left)
    dist('buffer USED (setting - left)',[L-x for x in left])
    dist('arrival -> decoded',[(D[f[0]]-f[0])/1e6 for f in F if f[0] in D])
    dist('arrival -> fed to scanner',[(f[1]-f[0])/1e6 for f in F])
    RR=[r for r in R if b<=r[1]<e]
    dist('gap between render starts',[(y[1]-x[1])/1e6 for x,y in zip(RR,RR[1:])])
    dn=[DN[r[0]] for r in RR if r[0] in DN]
    dist('gap between finished images',[(y-x)/1e6 for x,y in zip(dn,dn[1:])])
    TT=[t for t in T if b<=t[1]<e]
    dist('APP gap between ticks',[(y[1]-x[1])/1e6 for x,y in zip(TT,TT[1:])])
    per={}
    for u,s,a in A:
        if b<=a<e: per.setdefault(u,[]).append(a)
    dist('APP gap between arrivals, per laser',[(y-x)/1e6 for v in per.values() for x,y in zip(v,v[1:])])
    print('late frames (buffer ran out):',sum(x<0 for x in left),'| missed their scan slot:',sum(f[3]>f[0] for f in F))
    # Replay lower settings from this trace: the scanner had played to (its reach) - L; reach is setting-independent above the 5 ms chunk
    used=sorted(L-x for x in left)
    print('predicted late at setting: '+'  '.join(f'{s}ms:{len(used)-bisect.bisect_right(used,s)}' for s in(5,6,7,8,10,12,15,20,25,30,40)))
    top=sorted(F,key=lambda f:f[0]-f[2])[:400]
    print('worst moments (min into run: buffer used, arrival->decoded ms):'); seen=[]
    for f in top:
        if all(abs(f[0]-x)>10**9 for x in seen):
            seen.append(f[0]); print(f'   {(f[0]-b)/6e10:7.2f}  {L-(f[0]-f[2])/1e6:7.2f}  {(D.get(f[0],f[0])-f[0])/1e6:7.2f}')
        if len(seen)==12: break
    u=[L-x for x in left]; n=6; 
    print('max used, by sixth of the run:',[round(max([v for v,f in zip(u,F) if b+(e-b)*i/n<=f[0]<b+(e-b)*(i+1)/n] or [0]),2) for i in range(n)])
    for g,nm in(('gcr','receiver'),('gcs','app')):
        p=[]
        for l in open(o+g+'.log'):
            m=re.search(r'Safepoint "(\w+)".*Total:\s+(\d+) ns',l)
            if m: p.append((int(m[2])/1e6,m[1]))
        p.sort(reverse=True); print(nm,'JVM pauses:',len(p),'worst ms',[(round(x,2),y) for x,y in p[:5]])
main(*sys.argv[2:])
