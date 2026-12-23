import numpy as np,sys,time
import ovscore as O,mt
m=mt.MT()
def cuts(x,L):
    e=[0];P=np.convolve(x**2,np.ones(4800)/4800,"same")
    while len(x)-e[-1]>L*16000:
        t=e[-1]+L*16000;a,b=max(e[-1]+640,t-48000),min(len(x)-16000,t+48000);q=np.arange(a,b,640);e.append(int(q[P[q].argmin()]))
    return e+[len(x)]
def f(L,**k):
    def g(r):
        x=np.fromfile(r["pcm"],np.float32);e=cuts(x,L);ws=[]
        for a,b in zip(e,e[1:]):
            for _,w in m.window(x[a:b],**k)[0]: ws+=[(t+a/16,v) for t,_,v,_ in w]
        return ws
    return g
for n,L,k in (("20 s",20,{}),("12 s",12,{}),("20 s on=.35",20,dict(on=.35)),("20 s on=.35 min=.25",20,dict(on=.35,minsp=.25))): O.table("mt int8 "+n,f(L,**k))
