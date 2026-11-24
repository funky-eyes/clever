import json,sys,collections
x=json.load(sys.stdin)['recording']['events']; first=collections.Counter();app=collections.Counter()
for e in x:
 f=(e['values'].get('stackTrace') or {}).get('frames') or []
 if not f:continue
 m=f[0]['method'];first[m['type']['name']+'.'+m['name']]+=1
 seen=set()
 for v in f:
  m=v['method'];c=m['type']['name']
  if c.startswith('icu/funkye/clever/'):
   k=c+'.'+m['name']
   if k not in seen:app[k]+=1;seen.add(k)
print(json.dumps({'total_samples':len(x),'top_frames':first.most_common(30),'app_frames_any_depth':app.most_common(30)},indent=2))
