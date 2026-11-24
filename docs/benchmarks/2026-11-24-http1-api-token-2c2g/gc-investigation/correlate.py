import bisect,datetime,json,re,sys,gzip
from pathlib import Path
p=Path(__file__).parent
name=sys.argv[1]
d=json.loads((p/(name+'.json')).read_text())
def ts(x):return datetime.datetime.fromisoformat(re.sub(r'(\.\d{6})\d+',r'\1',x).replace('Z','+00:00')).timestamp()
def dur(s):
 m=re.fullmatch(r'PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?',s)
 return 3600*int(m.group(1) or 0)+60*int(m.group(2) or 0)+float(m.group(3) or 0)
t0,t1=map(ts,(d['started_utc'],d['ended_utc']))
pauses=[]
for ev in json.loads((p/(name+'.gc.json')).read_text())['recording']['events']:
 if ev['type']!='jdk.GCPhasePause':continue
 v=ev['values'];s=ts(v['startTime']);pauses.append((s,s+dur(v['duration'])))
pauses.sort();starts=[x[0] for x in pauses]; ends=[]
for _,end in pauses: ends.append(max(ends[-1] if ends else end,end))
records=[]
pattern=re.compile(r'^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d,\d+) .*access protocol=http1 method=POST status=200 outcome=complete duration_ms=([\d.]+)')
log=p/(name+'.access.log.gz')
stream=gzip.open(log,'rt') if log.exists() else (p/(name+'.access.log')).open()
for l in stream:
 m=pattern.match(l)
 if not m:continue
 end=datetime.datetime.strptime(m[1],'%Y-%m-%d %H:%M:%S,%f').replace(tzinfo=datetime.timezone.utc).timestamp()
 if not(t0<=end<=t1):continue
 elapsed=float(m[2])/1000;start=end-elapsed
 idx=bisect.bisect_right(starts,end+.001)
 overlaps=idx>0 and ends[idx-1]>=start-.001
 records.append((elapsed*1000,overlaps))
records.sort();n=len(records)
print(name,'HTTP/1 POST access records',n,'successful measured',d['successes'])
if n:
 for q in (.95,.99,.999):
  i=max(0,__import__('math').ceil(n*q)-1);cut=records[i][0];tail=[r for r in records if r[0]>=cut]
  print('q',q,'full request ms',round(cut,3),'tail count',len(tail),'overlapping GC pause +/-1ms',sum(v for _,v in tail))
