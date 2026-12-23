import json,re,subprocess,sys,os,collections,time
exec(open("score.py").read().split("ms=[")[0].replace('meta=json.load(open(O+"/meta.json"))',''))
M=json.load(open("ov/m.json"))
def n(s): return w(s.lower().replace("mr.","mister").replace("mrs.","missus").replace("mr ","mister ").replace("mrs ","missus "))
def lcs(a,b):
    d=[[0]*(len(b)+1) for _ in range(len(a)+1)]
    for i in range(len(a)):
        for j in range(len(b)): d[i+1][j+1]=d[i][j]+1 if a[i]==b[j] else max(d[i][j+1],d[i+1][j])
    i,j=len(a),len(b);u=[]
    while i and j:
        if a[i-1]==b[j-1] and d[i][j]==d[i-1][j-1]+1: u.append(j-1);i-=1;j-=1
        elif d[i-1][j]>=d[i][j-1]: i-=1
        else: j-=1
    return u
def score(m,ws):
    """ws: [(ms, word)] ; found words of every line (in order, within its time), and words that belong to no line"""
    W=[(t,x) for t,v in sorted(ws,key=lambda z:z[0]) for x in n(v)];used=set();c=collections.Counter()
    R=sorted(m["refs"])
    for k,(a,b,t,s) in enumerate(R):
        o=sum(max(0,min(b,y)-max(a,x)) for q,(x,y,_,_) in enumerate(R) if q!=k)/(b-a);tag="over" if o>.3 else "alone"
        idx=[i for i,(tm,_) in enumerate(W) if a/16-600<=tm<=b/16+600 and i not in used];r=n(t);u=lcs(r,[W[i][1] for i in idx]);used|={idx[j] for j in u}
        c[tag]+=len(r);c[tag+"_found"]+=len(u)
    c["extra"]=len(W)-len(used);return c
def ultra(m,h="hb3/engine-harness",args="sensitivity=1 enhance=257 second=1".split()):
    p=subprocess.run([h,"models/ggml-parakeet-ultra-q8_0.bin",m["pcm"],"models/apk/assets/silero-v6.2.0.bin","threads=2"]+args,capture_output=True,text=True);ws=[]
    for l in p.stdout.splitlines():
        if l[0]=="{":
            x=json.loads(l)
            if x["type"]=="cue": q=x["text"].split();ws+=[(x["words"][2*k] if len(x["words"])==2*len(q) else x["start"],v) for k,v in enumerate(q)]
    return ws
def rust(m):
    p=subprocess.run(["src/prs/target/release/examples/multitalker_tdt",m["pcm"][:-3]+"wav","mt/mt-ultra","mt/nemotron3_diar_v3.onnx"],capture_output=True,text=True,env={**os.environ,"ORT_DYLIB_PATH":"/usr/local/lib/python3.13/site-packages/onnxruntime/capi/libonnxruntime.so.1.29.0"});ws=[]
    for l in p.stdout.splitlines():
        g=re.match(r"\[\s*([\d.]+) -\s*([\d.]+)\] speaker_(\d+): (.*)",l)
        if g: q=g[4].split();a,b=float(g[1])*1000,float(g[2])*1000;ws+=[(a+(b-a)*k/len(q),v) for k,v in enumerate(q)]
    return ws
def table(name,f,ms=M):
    S=collections.defaultdict(collections.Counter);t=time.time()
    for m in ms:
        c=score(m,f(m));S[m["kind"]].update(c);S["ALL"].update(c)
    print(f"== {name} {time.time()-t:.0f}s")
    for k,c in S.items(): print(f"  {k:16s} lost alone {100-100*c['alone_found']/c['alone']:.1f}%  lost overlapping {100-100*c['over_found']/c['over']:.1f}%  extra words {c['extra']} of {c['alone']+c['over']}",flush=True)
if __name__=="__main__": table("Ultra 2.35.1",ultra); table("Multitalker",rust)
