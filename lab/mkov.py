import numpy as np,soundfile as sf,glob,random,json,os
R=random.Random(5);rng=np.random.default_rng(5);D="/home/claude/lab/ls/LibriSpeech/test-other";os.makedirs("/home/claude/lab/ov",exist_ok=True)
txt={}
for t in glob.glob(D+"/*/*/*.trans.txt"):
    for l in open(t): k,v=l.strip().split(" ",1);txt[k]=v
by={}
for k in txt: by.setdefault(k.split("-")[0],[]).append(k)
def au(k): a,b,_=k.split("-");x,_=sf.read(f"{D}/{a}/{b}/{k}.flac",dtype="float32");n=np.flatnonzero(abs(x)>.01*abs(x).max()+1e-4);x=x[n[0]:n[-1]];return x/np.sqrt((x**2).mean())*.06
M=[]
mus=sorted(glob.glob("/home/claude/lab/out3/*music*"))
for i in range(12):
    kind=("clear","quieter second","noise")[i%3];s=R.sample(sorted(by),2 if i%4 else 3);x=np.zeros(16000*75,np.float32);refs=[];p=16000;k=0;last=-1
    while p<16000*62:
        sp=s[k%len(s)] if R.random()<.75 or k==0 else R.choice(s)
        u=R.choice(by[sp]);a=au(u)
        if not 1.5*16000<len(a)<11*16000: continue
        g=1.0;own=max([r[1] for r in refs if r[3]==sp],default=0)
        ov=k>0 and R.random()<.55 and sp!=last
        if ov: p=max(prev[0]+4000,int(prev[1]-R.uniform(.25,1.0)*min(len(a),prev[1]-prev[0])))
        p=max(p,own+4000)
        if kind=="quieter second" and k%2: g=.4
        if p+len(a)>len(x): break
        x[p:p+len(a)]+=a*g;refs.append([p,p+len(a),txt[u],sp]);prev=(p,p+len(a));last=sp
        p=max(r[1] for r in refs)+int(R.uniform(.3,1.6)*16000);k+=1
    if kind=="noise": n=np.cumsum(rng.standard_normal(len(x)));n-=np.convolve(n,np.ones(400)/400,"same");n=n/np.sqrt((n**2).mean())*.012;x+=n.astype(np.float32)
    x=x[:max(r[1] for r in refs)+16000];x*=min(1,.95/abs(x).max());x=x.astype(np.float32);f=f"/home/claude/lab/ov/o{i}"
    x.tofile(f+".pcm");sf.write(f+".wav",x,16000,subtype="PCM_16");M.append(dict(pcm=f+".pcm",kind=kind,speakers=len(s),refs=refs,sec=len(x)/16000))
json.dump(M,open("/home/claude/lab/ov/m.json","w"));print(len(M),sum(m["sec"] for m in M),[len(m["refs"]) for m in M])
