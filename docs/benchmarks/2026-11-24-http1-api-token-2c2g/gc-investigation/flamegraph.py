#!/usr/bin/env python3
"""Create a method-only Java ExecutionSample flame graph from `jfr print --json`."""
import collections,datetime,hashlib,html,json,re,sys
from pathlib import Path

def events(inp):
 buf=''
 while '"events"' not in buf or '[' not in buf[buf.index('"events"'):]:
  x=inp.read(65536)
  if not x:raise ValueError('missing events')
  buf+=x
 i=buf.index('[',buf.index('"events"'))+1;buf=buf[i:];dec=json.JSONDecoder()
 while True:
  buf=buf.lstrip(' \t\r\n,')
  if not buf:
   buf=inp.read(65536)
   if not buf:raise ValueError('missing closing events array')
   continue
  if buf[0]==']':return
  try: event,pos=dec.raw_decode(buf)
  except json.JSONDecodeError:
   extra=inp.read(65536)
   if not extra:raise ValueError('truncated JFR JSON')
   buf+=extra
   if len(buf)>25_000_000:raise ValueError('single event too large')
   continue
  buf=buf[pos:];yield event

def label(thread):
 n=(thread or {}).get('javaName') or ''
 if (thread or {}).get('virtual'):return 'virtual-thread'
 if n.startswith('clever-outbound-io'):return 'outbound-event-loop'
 if 'IoEventLoop' in n:return 'inbound-event-loop'
 if n.startswith('clever-snapshot'):return 'snapshot-background'
 return 'other-java-threads'

class Node:
 def __init__(self):self.count=0;self.children={}
def time_ns(s):
 return datetime.datetime.fromisoformat(re.sub(r"(\.\d{6})\d+",r"\1",s).replace("Z","+00:00")).timestamp()
measurement=json.loads(Path(sys.argv[3]).read_text()) if len(sys.argv)>3 else None
start=time_ns(measurement["started_utc"]) if measurement else None
end=time_ns(measurement["ended_utc"]) if measurement else None
root=Node();folded=collections.Counter();leaf=collections.Counter();inclusive=collections.Counter();groups=collections.Counter();truncated=0;missing_stack=0
for e in events(sys.stdin):
 if e.get('type')!='jdk.ExecutionSample':continue
 v=e.get('values',{})
 if measurement and not (start<=time_ns(v['startTime'])<=end):continue
 frames=(v.get('stackTrace') or {}).get('frames') or []
 if (v.get('stackTrace') or {}).get('truncated'):truncated+=1
 if not frames:missing_stack+=1
 methods=[]
 for f in reversed(frames):
  m=f.get('method') or {}; typ=(m.get('type') or {}).get('name');name=m.get('name')
  if typ and name:methods.append(typ.replace('/','.')+'.'+name)
 if not methods:continue
 group=label(v.get('sampledThread'));groups[group]+=1
 stack=[group]+methods;node=root;node.count+=1
 for item in stack:
  node=node.children.setdefault(item,Node());node.count+=1
 folded[';'.join(stack)]+=1;leaf[methods[-1]]+=1
 inclusive.update(set(m for m in methods if m.startswith('icu.funkye.clever.')))
if root.count==0:raise SystemExit('no stack samples')
out=Path(sys.argv[1]);out.mkdir(parents=True,exist_ok=True);name=sys.argv[2]
(out/(name+'.folded.txt')).write_text(''.join(f'{s} {v}\n' for s,v in sorted(folded.items())))
summary={'samples':root.count,'truncated_stacks':truncated,'missing_stacks':missing_stack,'thread_groups':groups.most_common(),'top_exclusive_methods':leaf.most_common(40),'top_inclusive_clever_methods':inclusive.most_common(50)}
(out/(name+'.summary.json')).write_text(json.dumps(summary,indent=2)+'\n')
def depth(n):return 1+max((depth(v) for v in n.children.values()),default=0)
d=depth(root);w=1600;row=19;h=70+(d+1)*row
parts=[f'<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" viewBox="0 0 {w} {h}">',f'<rect width="{w}" height="{h}" fill="#fff"/>',f'<text x="12" y="23" font-family="sans-serif" font-size="17">{html.escape(name)} — JFR Java execution samples ({root.count} samples)</text>',f'<text x="12" y="44" font-family="sans-serif" font-size="11">Width = sampled Java stack share; excludes GC/native CPU and is not wall-clock latency. Hover for details.</text>']
def draw(node,x,width,level):
 offset=x
 for key,child in sorted(node.children.items(),key=lambda z:(-z[1].count,z[0])):
  cw=width*child.count/node.count
  if cw<.45:offset+=cw;continue
  y=h-25-level*row
  color=int.from_bytes(hashlib.blake2s(key.encode(),digest_size=2).digest(),'big');hue=10+color%42
  title=html.escape(f'{key}: {child.count} samples ({100*child.count/root.count:.2f}% of total)')
  parts.append(f'<g><title>{title}</title><rect x="{offset:.2f}" y="{y}" width="{max(0,cw-.5):.2f}" height="18" fill="hsl({hue},70%,70%)" stroke="#fff" stroke-width="0.4"/>')
  if cw>30:
   lim=max(2,int((cw-5)/6));text=key if len(key)<=lim else key[:lim-1]+'…'
   parts.append(f'<text x="{offset+3:.2f}" y="{y+12}" font-family="monospace" font-size="10">{html.escape(text)}</text>')
  parts.append('</g>');draw(child,offset,cw,level+1);offset+=cw
draw(root,2,w-4,1);parts.append('</svg>')
(out/(name+'.svg')).write_text('\n'.join(parts))
print(json.dumps({'samples':root.count,'groups':groups.most_common(),'top_leaves':leaf.most_common(8),'top_app_inclusive':inclusive.most_common(12)}))
