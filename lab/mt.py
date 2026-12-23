import numpy as np,onnxruntime as o,os
A="/home/claude/lab/mt/"
def slaney(nm=128,nf=512,sr=16000):
    h2m=lambda h:h/(200/3) if h<1000 else 15+np.log(h/1000)/0.06875177742094912
    m2h=lambda m:m*(200/3) if m<15 else 1000*np.exp((m-15)*0.06875177742094912)
    p=np.array([m2h(h2m(sr/2)*i/(nm+1)) for i in range(nm+2)]);f=np.arange(nf//2+1)*sr/nf;B=np.zeros((nm,nf//2+1),np.float64)
    for i in range(nm): B[i]=np.maximum(0,np.minimum((f-p[i])/(p[i+1]-p[i]),(p[i+2]-f)/(p[i+2]-p[i+1])))*2/(p[i+2]-p[i])
    return B.astype(np.float32)
FB=slaney();bits=FB.view(np.uint32).astype(np.uint64);FB16=(((bits+0x7fff+((bits>>16)&1))&0xffff0000).astype(np.uint32)).view(np.float32)
WIN=(0.5-0.5*np.cos(2*np.pi*np.arange(400)/399)).astype(np.float32)
def mel(x,B,norm):
    y=np.r_[x[:1],x[1:]-.97*x[:-1]].astype(np.float32);n=len(x)//160;y=np.pad(y,256);i=np.arange(n)[:,None]*160+56+np.arange(400)
    X=np.zeros((n,512),np.float32);X[:,56:456]=y[i]*WIN;S=np.abs(np.fft.rfft(X))**2;M=np.log(S@B.T+2**-24)
    if norm: M=(M-M.mean(0))/(M.std(0,ddof=1)+1e-5)
    return M.astype(np.float32)
class MT:
    def __init__(s,enc="mt-ultra-encoder.int8.onnx",dec="mt-ultra-decoder_joint-model.onnx",diar="nemotron3_diar_v3.onnx",th=2):
        so=o.SessionOptions();so.intra_op_num_threads=th
        s.e=o.InferenceSession(A+enc,so);s.d=o.InferenceSession(A+dec,so);s.z=o.InferenceSession(A+diar,so);s.v=[l.rstrip("\n").rsplit(" ",1)[0] for l in open(A+"mt-ultra-vocab.txt",encoding="utf8")]
    def diar(s,x):
        """10 ms speaker activity of a stretch of at most 30 s, as one window without history"""
        f=mel(x,FB16,False);n=len(f);f=np.pad(f,((0,-n%8),(0,0)));e=np.zeros((1,0,512),np.float32);z=np.zeros(1,np.int64)
        return s.z.run(["preds_hires"],dict(chunk=f[None],chunk_lengths=np.array([n]),spkcache=e,spkcache_lengths=z,fifo=e,fifo_lengths=z))[0][0][:n]
    def encode(s,x,spk=None,bg=None):
        f=mel(x,FB,True).T[None];g=np.array([0. if spk is None else 1.],np.float32)
        spk=np.ones(1) if spk is None else spk;bg=np.zeros(1) if bg is None else bg
        return s.e.run(["outputs"],dict(audio_signal=f,length=np.array([f.shape[2]]),spk_targets=spk[None].astype(np.float32),bg_spk_targets=bg[None].astype(np.float32),speaker_gate=g))[0][0]
    def decode(s,E):
        h=np.zeros((2,1,640),np.float32);c=h.copy();last=8192;t=k=0;out=[];T=E.shape[1];one=np.array([1],np.int32)
        while t<T:
            l,h2,c2=s.d.run(["outputs","output_states_1","output_states_2"],dict(encoder_outputs=E[None,:,t:t+1],targets=np.array([[last]],np.int32),target_length=one,input_states_1=h,input_states_2=c))
            l=l.ravel();tok=int(l[:8193].argmax());du=int(l[8193:].argmax())
            if tok!=8192:
                p=np.exp(l[:8193]-l[:8193].max());out.append((tok,t,t+du,float(1/p.sum())));last=tok;h,c=h2,c2;k+=1
            if du>0: t+=du;k=0
            elif tok==8192 or k>=10: t+=1;k=0
        w=[]
        for tok,a,b,p in out:
            q=s.v[tok]
            if q.startswith("<") and q.endswith(">"): continue
            if q.startswith("▁") or not w: w.append([q.replace("▁",""),a*80,b*80,p,1])
            else: w[-1][0]+=q.replace("▁"," ");w[-1][2]=b*80 if any(ch.isalnum() for ch in q) else w[-1][2];w[-1][3]+=p;w[-1][4]+=1
        return [(a,b,v,p/n) for v,a,b,p,n in w if v]
    def window(s,x,on=.5,minsp=.5):
        P=s.diar(x);n=-(-len(x)//1280);act=P>on;masks=[]
        for k in range(8):
            a=act[:,k];m=np.array([a[i*8:i*8+8].any() for i in range(n)],np.float32)
            if m.sum()*.08>=minsp: masks.append(m)
        if len(masks)<=1: return [(0,s.decode(s.encode(x)))] if masks else [],masks
        return [(k,s.decode(s.encode(x,m,np.max([q for j,q in enumerate(masks) if j!=k],0)))) for k,m in enumerate(masks)],masks
if __name__=="__main__":
    import time
    x=np.fromfile("/home/claude/lab/ov/o0.pcm",np.float32);m=MT();t=time.time()
    for a in range(0,len(x),20*16000):
        r,_=m.window(x[a:a+20*16000])
        for k,ws in r: print(a/16000,k,round(ws[0][0]/1000+a/16000,1) if ws else "", " ".join(w[2] for w in ws))
    print(time.time()-t)
