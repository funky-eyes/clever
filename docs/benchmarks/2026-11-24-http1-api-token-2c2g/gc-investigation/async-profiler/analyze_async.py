#!/usr/bin/env python3
"""Recalculate async-profiler sample counts; inclusive groups overlap."""
from pathlib import Path
from collections import Counter
import gzip,sys,json
p=Path(__file__).resolve().parent

def read(name):
 f=p/(name+'.collapsed.gz')
 if f.exists():return gzip.open(f,'rt')
 return (p/(name+'.collapsed')).open()

def calc(name):
 roots=Counter();leaf=Counter();g=Counter();total=0; tiers={k:Counter() for k in ('McpUpstreamClient.invokeInternal','RegistryMcpGatewayService.callToolForAudience','McpRequestValidator.validate')}
 with read(name+'-threads' if name!='async-alloc' else name) as inp:
  for line in inp:
   try:stack,n=line.rstrip().rsplit(' ',1);n=int(n)
   except ValueError:continue
   a=stack.split(';');total+=n;leaf[a[-1]]+=n
   if name!='async-alloc':
    roots[a[0]]+=n
    for frame in set(a):
     for method in tiers:
      if method in frame:
       tag=next((z for z in ('_[j]','_[i]','_[1]','_[0]') if frame.endswith(z)),'other');tiers[method][tag]+=n
   for key,frag in (('Netty','io.netty.'),('Jackson','tools.jackson.'),('Reactor','reactor.'),('AuthService','icu.funkye.clever.auth.AuthService.'),('JWT verify','icu.funkye.clever.auth.LocalJwtService.verify'),('snapshot.copy','JdbcGatewayToolSnapshotLoader$Snapshot.copy'),('snapshotMatchingToolCount','snapshotMatchingToolCount'),('upstream invoke','McpUpstreamClient.invokeInternal')):
    if any(frag in f for f in a):g[key]+=n
   if any('JdbcGatewayToolSnapshotLoader$Snapshot.copy' in f for f in a) and any('snapshotMatchingToolCount' in f for f in a):g['copy within matching count']+=n
 print('\n'+name,'sample-weighted units:',total)
 if roots:
  print('thread roots (exclusive):')
  for k,v in roots.most_common(10):print(f'  {v/total*100:6.2f}% {v:10} {k}')
 if roots:
  print('selected JIT frame types (inclusive, overlapping):')
  for k,v in tiers.items():print(' ',k,dict(v))
 print('top sampled leaves (exclusive):')
 for k,v in leaf.most_common(12):print(f'  {v/total*100:6.2f}% {v:12} {k}')
 print('stack presence (inclusive; groups overlap):')
 for k,v in g.most_common():print(f'  {v/total*100:6.2f}% {v:12} {k}')
 d=json.loads((p/(name+'.json')).read_text())
 assert d['requests']==100000 and d['successes']==100000 and d['errors']==0
 for op in ('list','call'):
  w=json.loads((p/(name+'-warm-'+op+'.json')).read_text());assert w['requests']==15000 and w['successes']==15000 and not w['errors']
 print('QPS',round(d['rps'],1),'client mean ms',round(d['mean_ms'],3),'warmups validated')
for n in (sys.argv[1:] or ('async-control','async-rewarm','async-alloc')):calc(n)
