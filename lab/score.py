import json,re,collections,difflib,sys
O="out"; meta=json.load(open(O+"/meta.json"))
def w(s): return re.sub(r"[^a-z0-9' \u0600-\u06ff]"," ",s.lower().replace("-"," ").replace("’","'").replace("honored","honoured").replace("forever","for ever")).split()
import unicodedata
def er(r,h):
    d=list(range(len(h)+1))
    D=[[0]*(len(h)+1) for _ in range(len(r)+1)]
    for i in range(len(r)+1): D[i][0]=i
    for j in range(len(h)+1): D[0][j]=j
    for i in range(1,len(r)+1):
        for j in range(1,len(h)+1): D[i][j]=min(D[i-1][j]+1,D[i][j-1]+1,D[i-1][j-1]+(r[i-1]!=h[j-1]))
    return D[-1][-1]
ms=[m for m in ("ultra","cohere","turbo","large") if __import__("os").path.exists(f"{O}/{m}.json")]
R={m:json.load(open(f"{O}/{m}.json")) for m in ms}
conds=collections.OrderedDict()
for x in meta: conds.setdefault(x["cond"],[]).append(x)
print(f"{'condition':34s} words "+"".join(f"{m:>16s}" for m in ms))
for c,xs in conds.items():
    n=sum(len(w(x["ref"])) for x in xs); row=[]
    for m in ms:
        e=sum(er(w(x["ref"]),w(R[m][x["key"]][0])) for x in xs if x["key"] in R[m]); row.append(f"{e:4d} ({100*e/n:5.1f}%)")
    print(f"{c:34s} {n:4d} "+"".join(f"{r:>16s}" for r in row))
for m in ms: print(m,"asr sec",round(sum(v[1] for k,v in R[m].items())),"RSS",R[m].get("_rss",["?"])[0])
print()
for x in conds["fixture"]:
    print("##",x["label"],"| ref:",x["ref"])
    for m in ms: print("   ",m,":",R[m].get(x["key"],["-"])[0][:130])
if len(sys.argv)>1:
    for c in ("music -5 dB","music -5 dB | Spleeter","whisper+music 5 dB","whisper+music 5 dB | Spleeter","whisper -25 dB | Spleeter"):
        for x in conds[c]:
            print("##",c,"| ref:",x["ref"][:100])
            for m in ms: print("   ",m,":",R[m].get(x["key"],["-"])[0][:160])
