# Joins one run's stamps by packet and tick: stages.py OUTDIR WARMUP_S TAG_PREFIX...
import csv,sys,glob,collections,statistics as st
OUT=sys.argv[1]
def rd(p): return [list(map(int,r)) for r in csv.reader(open(p))]
def q(v,p): v=sorted(v); return v[min(len(v)-1,int(p*len(v)))]
def load(tag,warm,NAMES):
    T={r[0]:r for r in rd(f'{OUT}/{tag}-ticks.csv')}
    A={(7300+r[0],r[1]):r[2] for r in rd(f'{OUT}/{tag}-arrivals.csv')}
    D=dict(map(tuple,rd(f'{OUT}/{tag}-decoded.csv'))); K=dict(map(tuple,rd(f'{OUT}/{tag}-taken.csv')))
    S=dict(map(tuple,rd(f'{OUT}/{tag}-starts.csv')))
    R=sorted(rd(f'{OUT}/{tag}-renders.csv')); U={r[0]:r for r in rd(f'{OUT}/{tag}-submits.csv')}
    B=dict(map(tuple,rd(f'{OUT}/{tag}-readbacks.csv')))
    sends=rd(f'{OUT}/{tag}-sends.csv'); t0=min(r[4] for r in sends)+warm*1e9; tend=max(r[4] for r in sends)-0.5e9
    import bisect
    t1s=[r[2] for r in R]
    assert t1s==sorted(t1s)
    rows=[];sent=lost=undrawn=0;seen=set()
    for port,seq,tick,pick,call,sysc,done,n in sends:
        if not (t0<=call<tend) or tick not in T or n==0: continue
        if (port,tick) in seen: continue
        seen.add((port,tick)); sent+=1
        a=A.get((port,seq))
        if a is None: lost+=1; continue
        s=S.get(a)
        if s is None or a not in K: undrawn+=1; continue
        i=bisect.bisect_right(t1s,s)      # first window whose end is past the frame's start
        while i<len(R) and R[i][1]<K[a]-1e6*50 : i+=1
        if i>=len(R) or R[i][0] not in U: undrawn+=1; continue
        k,rs,t1,re=R[i]; _,rr,ss,se=U[k]
        tk=T[tick]
        rows.append(dict(zip(NAMES,[(x)/1e6 for x in (
          tk[2]-tk[1], pick-tk[2], call-pick, sysc-call, a-sysc, D[a]-a, K[a]-D[a], rs-K[a], re-rs, rr-re, ss-rr, se-ss,
          se-tk[1], a-tk[1], se-a, B.get(k,se)-se, s-a, rs-s)])))
    return rows,sent,lost,undrawn,len([r for r in R if t0<=r[1]<tend])/((tend-t0)/1e9)
NAMES=['1 tick: render cue, compose, publish','2 wake engine thread','3 calibrate, safety, sanitize','4 encode IDN packet','5 socket send -> receiver thread','6 receiver queue + decode','7 wait for render loop to dequeue','8 held in scanner until its window','9 scanner + beam geometry (CPU)','10 wait for GPU thread','11 pack + upload buffers','12 record + submit commands','TOTAL tick -> GPU submit','  sender: tick -> arrival','  receiver: arrival -> GPU submit','(after) GPU draw + readback','(aux) arrival -> scanner start','(aux) scanner start -> render start']
if __name__=='__main__':
    warm=float(sys.argv[2])
    for cfg in sys.argv[3:]:
        tags=sorted(set(p[len(OUT)+1:-10] for p in glob.glob(f'{OUT}/{cfg}*-ticks.csv')))
        allr=[];print('\n##',cfg,tags)
        for t in tags:
            r,s,l,u,f=load(t,warm,NAMES); allr+=r
            print(f'  {t}: sent {s} lost {l} undrawn {u} render fps {f:.1f} total p50 {q([x["TOTAL tick -> GPU submit"] for x in r],.5):.2f} p99 {q([x["TOTAL tick -> GPU submit"] for x in r],.99):.2f}')
        print(f'{"ms":44}{"mean":>8}{"p50":>8}{"p95":>8}{"p99":>8}{"max":>8}{"min":>8}')
        for n in NAMES:
            v=[x[n] for x in allr]; print(f'{n:44}{st.mean(v):8.2f}{q(v,.5):8.2f}{q(v,.95):8.2f}{q(v,.99):8.2f}{max(v):8.2f}{min(v):8.2f}')
