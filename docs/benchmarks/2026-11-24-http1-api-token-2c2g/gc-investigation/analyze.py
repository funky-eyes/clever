from pathlib import Path
from datetime import datetime,timedelta
import json,re,sys
p=Path(__file__).parent

def metrics(path):
 d={}
 for row in path.read_text().splitlines():
  if row and not row.startswith('#'):
   try:k,v=row.rsplit(' ',1);d[k]=float(v)
   except ValueError:pass
 return d

def stamp(s):return datetime.fromisoformat(re.sub(r'(\.\d{6})\d+',r'\1',s).replace('Z','+00:00'))
def duration(s):
 m=re.fullmatch(r'PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?',s)
 if not m:raise ValueError(s)
 return 3600*int(m.group(1) or 0)+60*int(m.group(2) or 0)+float(m.group(3) or 0)
def stat(path):
 t=path.read_text(); vals={k:int(v) for k,v in re.findall(r'^(usage_usec|nr_periods|nr_throttled|throttled_usec) (\d+)$',t,re.M)}
 return int(t.splitlines()[0]),vals,int(t.splitlines()[-1])
for n in sys.argv[1:]:
 d=json.loads((p/f'{n}.json').read_text()); b=metrics(p/f'{n}-before.metrics'); a=metrics(p/f'{n}-after.metrics');print('\n',n, 'client',round(d['mean_ms'],3),'p99',round(d['p99_ms'],3),'qps',round(d['rps'],1),'errors',d['errors'])
 qkey='clever_mcp_requests_total{method="tools/call",outcome="success"}';q=a[qkey]-b[qkey];assert q==d['successes'],(n,q,d['successes']);print('prom success count',int(q))
 for ph in ('request','request_local','business','business_local','read','io','write'):
  s='{protocol="http1",phase="'+ph+'"}'; ck='clever_transport_duration_seconds_count'+s;sk='clever_transport_duration_seconds_sum'+s
  count=a[ck]-b[ck];total=a[sk]-b[sk]; assert count==d['successes'],(n,ph,count)
  quant=[]
  for qn in ('0.95','0.99','0.999'):
   key='clever_transport_duration_seconds{protocol="http1",phase="'+ph+'",quantile="'+qn+'"}'
   quant.append(round(a[key]*1000,3))
  print(ph,'mean',round(total/count*1000,3),'rolling p95 p99 p999',quant)
 t0,c0,m0=stat(p/f'{n}.before.cgroup');t1,c1,m1=stat(p/f'{n}.after.cgroup');print('cgroup period',c1['nr_throttled']-c0['nr_throttled'],'/',c1['nr_periods']-c0['nr_periods'],'throttle seconds',(c1['throttled_usec']-c0['throttled_usec'])/1e6,'cores',round((c1['usage_usec']-c0['usage_usec'])/1000000/((t1-t0)/1e9),3),'memory MiB before/after',round(m0/1048576),round(m1/1048576))
 ev=json.loads((p/f'{n}.gc.json').read_text())['recording']['events'];lo=stamp(d['started_utc']);hi=stamp(d['ended_utc']);pause=[];gcs=[]
 for x in ev:
  v=x['values'];t=stamp(v['startTime']);z=duration(v.get('duration','PT0S'))
  if t>hi or t+timedelta(seconds=z)<lo:continue
  if x['type']=='jdk.GCPhasePause':pause.append(z*1000)
  if x['type']=='jdk.GarbageCollection':gcs.append(v['name'])
 pause.sort();print('GC cycles',len(gcs),'pauses',len(pause),'gt2ms',sum(x>2 for x in pause),'p99 ms',round(pause[max(0,int(len(pause)*.99)-1)],3) if pause else None,'max ms',round(max(pause),3) if pause else None)
