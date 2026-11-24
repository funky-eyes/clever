from pathlib import Path
from collections import Counter,defaultdict
from datetime import datetime
import sys,json,re
ns={}
exec((Path(__file__).resolve().parent.parent/'flamegraph.py').read_text().split('\nclass Node:')[0],ns)
d=json.load(open(sys.argv[1]));
def ts(s):return datetime.fromisoformat(re.sub(r'(\.\d{6})\d+',r'\1',s).replace('Z','+00:00')).timestamp()
t0=ts(d['started_utc']);t1=ts(d['ended_utc']);bins=defaultdict(Counter)
for e in ns['events'](sys.stdin):
 if e['type']!='jdk.ExecutionSample':continue
 v=e['values'];t=ts(v['startTime']);dt=t-t0
 if dt<0 or t>t1:continue
 b=int(dt//15)*15;name=(v.get('sampledThread') or {}).get('osName') or '';bins[b]['all']+=1
 if name.startswith('JVMCI-native Co'):bins[b]['jvmci']+=1
 if name.startswith('C1 CompilerThre'):bins[b]['c1']+=1
for t,x in sorted(bins.items()):print(f'{t:2d}-{min(t+15,round(t1-t0))}s total={x["all"]} jvmci={x["jvmci"]} ({100*x["jvmci"]/x["all"]:.1f}%) c1={x["c1"]}')
