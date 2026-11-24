from pathlib import Path
from datetime import datetime
import csv,json,statistics,sys
base=Path(__file__).resolve().parent;work=base
def read(path):
 out={}
 for line in path.read_text().splitlines():
  if not line or line.startswith('#') or ' ' not in line:continue
  k,v=line.rsplit(' ',1)
  try:out[k]=float(v)
  except ValueError:pass
 return out
for method in ('list','call'):
 driver=json.loads((work/(method+'.json')).read_text());a=read(work/(method+'-before.metrics'));b=read(work/(method+'-after.metrics'))
 print('\n',method,'RPS',driver['successful_requests_per_second'],'latency',driver['latency_ms'],'errors',driver['errors'])
 for phase in ('request_local','business_local','request','business'):
  s='{protocol="http1",phase="'+phase+'"}'; ck='clever_transport_duration_seconds_count'+s; sk='clever_transport_duration_seconds_sum'+s
  count=b[ck]-a[ck];seconds=b[sk]-a[sk]; print(phase,'count',int(count),'mean_ms',round(seconds/count*1000,4) if count else None)
 for prefix in ('clever_jdbc_connection_acquires_total','clever_jdbc_statements_total','clever_mcp_requests_total','clever_upstream_roundtrip_duration_seconds_'):
  for k in sorted(set(a)|set(b)):
   if k.startswith(prefix):
    x=b.get(k,0)-a.get(k,0)
    if x and (prefix!='clever_mcp_requests_total' or method in k):print(k,round(x,4))
 start=datetime.fromisoformat(driver['started_utc']).timestamp();end=datetime.fromisoformat(driver['ended_utc']).timestamp()
 for n in ('gateway','client','upstream','postgres'):
  path=base/(n+'-cgroup.csv')
  if not path.exists():continue
  with path.open() as f: rows=list(csv.DictReader(f))
  vals=[{k:int(v) for k,v in x.items()} for x in rows if x.get('epoch_ns') and all(x.values())]
  vals=[v for v in vals if start<=v['epoch_ns']/1e9<=end]
  if len(vals)<2:continue
  x,y=vals[0],vals[-1];dt=(y['epoch_ns']-x['epoch_ns'])/1e9
  cpu=(y['cpu_usage_us']-x['cpu_usage_us'])/1e6/dt;periods=y['cpu_periods']-x['cpu_periods'];throttle=y['cpu_throttled_periods']-x['cpu_throttled_periods']
  print(n,'seconds',round(dt,1),'cpu_cores',round(cpu,3),'mem_avg_mib',round(statistics.mean(v['memory_current'] for v in vals)/1048576,1),'mem_max_mib',round(max(v['memory_current'] for v in vals)/1048576,1),'throttled_periods',throttle,'periods',periods,'pct',round(throttle/periods*100,2) if periods else None)
 before=json.loads((work/(method+'-before.upstream.json')).read_text());after=json.loads((work/(method+'-after.upstream.json')).read_text())
 count=after['invocations']['immediate']-before['invocations']['immediate'];nanos=after['tool-duration-nanos']['immediate']-before['tool-duration-nanos']['immediate']
 print('upstream immediate count',count,'mean_ms',round(nanos/count/1e6,6) if count else None)
