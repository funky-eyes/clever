from pathlib import Path
from datetime import datetime, timezone
import gzip,json,statistics
base=Path(__file__).resolve().parent

def metrics(path):
 d={}
 for line in path.read_text().splitlines():
  if line and not line.startswith('#') and ' ' in line:
   k,v=line.rsplit(' ',1)
   try:d[k]=float(v)
   except ValueError: pass
 return d

def cgroup(path):
 lines=path.read_text().splitlines(); d={'time':int(lines[0]),'memory':int(lines[-1])}
 for row in lines[1:-1]:
  key,value=row.split(); d[key]=int(value)
 return d

def analyze(label,method):
 stem=f'{label}-{method}'; driver=json.loads((base/f'{stem}.json').read_text()); before=metrics(base/f'{stem}-before.metrics'); after=metrics(base/f'{stem}-after.metrics')
 assert driver['requests']==500000 and driver['successes']==500000 and driver['errors']==0
 row={'run':label,'method':method,'requests':driver['requests'],'errors':driver['errors'],'qps':driver['rps'],'client_mean_ms':driver['mean_ms'],'client_p99_ms':driver['p99_ms']}
 for phase in ('request_local','business_local','request'):
  labels='{protocol="http1",phase="'+phase+'"}'
  count=after['clever_transport_duration_seconds_count'+labels]-before['clever_transport_duration_seconds_count'+labels]
  delta=after['clever_transport_duration_seconds_sum'+labels]-before['clever_transport_duration_seconds_sum'+labels]
  assert count==500000, (stem, phase, count)
  row[phase+'_count']=int(count);row[phase+'_mean_ms']=delta/count*1000 if count else None
 a=cgroup(base/f'{stem}-before.cgroup'); b=cgroup(base/f'{stem}-after.cgroup')
 row['gateway_cpu_cores']=(b['usage_usec']-a['usage_usec'])/((b['time']-a['time'])/1000)
 row['cpu_window_seconds']=(b['time']-a['time'])/1e9
 periods=b['nr_periods']-a['nr_periods']; throttled=b['nr_throttled']-a['nr_throttled']
 row['observed_periods']=periods;row['throttled_periods']=throttled
 row['throttled_period_pct']=100*throttled/periods if periods else None
 row['throttled_usec_delta']=b['throttled_usec']-a['throttled_usec']
 lines=(base/f'{stem}-memory.samples').read_text().splitlines(); samples=[]
 def timestamp(s):
  whole,fraction=s.rstrip('Z').split('.')
  return int(datetime.strptime(whole, '%Y-%m-%dT%H:%M:%S').replace(tzinfo=timezone.utc).timestamp())*1000000000+int((fraction+'000000000')[:9])
 start=timestamp(driver['started_utc']); end=timestamp(driver['ended_utc'])
 anon=[]; file=[]
 for i in range(0,len(lines)-3,4):
  t,a,f,v=(int(x) for x in lines[i:i+4])
  if start<=t<=end:
   anon.append(a/1048576);file.append(f/1048576);samples.append(v/1048576)
 row['memory_samples']=len(samples);row['memory_mean_mib']=statistics.mean(samples);row['memory_max_mib']=max(samples)
 row['anon_mean_mib']=statistics.mean(anon);row['anon_max_mib']=max(anon);row['file_mean_mib']=statistics.mean(file)
 aa=json.loads((base/f'{stem}-before.upstream.json').read_text());bb=json.loads((base/f'{stem}-after.upstream.json').read_text())
 row['upstream_invocations']=bb['invocations'].get('immediate',0)-aa['invocations'].get('immediate',0)
 assert row['upstream_invocations']==(500000 if method=='call' else 0), (stem, row['upstream_invocations'])
 return row

for label in ('argsbase','argsopt'):
 for method in ('list','call'):
  if (base/f'{label}-{method}.json').exists():print(json.dumps(analyze(label,method),ensure_ascii=False))

def allocation(label):
 stem=f'{label}profile-alloc'
 driver=json.loads((base/f'{stem}.json').read_text())
 assert driver['requests']==100000 and driver['successes']==100000 and driver['errors']==0
 before=json.loads((base/f'{stem}-before.upstream.json').read_text())
 after=json.loads((base/f'{stem}-after.upstream.json').read_text())
 upstream=after['invocations'].get('immediate',0)-before['invocations'].get('immediate',0)
 assert upstream==100000,(stem,upstream)
 total=0
 shares={name:0 for name in ('ObjectNode.deepCopy','invokeToolAttempt','McpUpstreamClient.invokeInternal','McpUpstreamClient.invokePreparedFederatedTool')}
 with gzip.open(base/f'{stem}.collapsed.gz','rt') as stream:
  for line in stream:
   if not line.strip():continue
   stack,weight=line.rsplit(' ',1);weight=int(weight);total+=weight
   for name in shares:
    if name in stack:shares[name]+=weight
 return {'run':stem,'requests':driver['requests'],'errors':driver['errors'],'upstream_invocations':upstream,'weighted_process_allocation_bytes':total,'inclusive_stack_share_pct':{name:round(value*100/total,3) for name,value in shares.items()}}

for label in ('argsbase','argsopt'):
 print(json.dumps(allocation(label),ensure_ascii=False))
