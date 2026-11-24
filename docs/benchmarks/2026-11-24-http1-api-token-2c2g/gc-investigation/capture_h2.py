import socket,sys,struct,json,urllib.request
from pathlib import Path
p=Path('/tmp/bench'); name=sys.argv[1]
if not name.replace('-','').isalnum(): raise ValueError('invalid filename')
def integer(n,bits,prefix=0):
 m=(1<<bits)-1
 if n<m:return bytes([prefix|n])
 out=bytearray([prefix|m]);n-=m
 while n>=128:out.append((n%128)|128);n//=128
 out.append(n);return bytes(out)
def string(s):
 b=s.encode('ascii');return integer(len(b),7)+b
def header(index,value):return integer(index,4)+string(value)
def frame(kind,flags,stream,payload):return len(payload).to_bytes(3,'big')+bytes([kind,flags])+struct.pack('!I',stream)+payload
token=(p/'bootstrap').read_text().strip()
headers=b'\x82\x86'+header(4,'/metrics')+header(1,'10.42.1.219:6011')+header(23,'Bearer '+token)
s=socket.create_connection(('10.42.1.219',6011),timeout=10);s.settimeout(20)
s.sendall(b'PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n'+frame(4,0,0,b'')+frame(1,5,1,headers))
def exact(n):
 out=b''
 while len(out)<n:
  b=s.recv(n-len(out))
  if not b:raise EOFError()
  out+=b
 return out
body=bytearray()
while True:
 h=exact(9);n=int.from_bytes(h[:3],'big');kind=h[3];flags=h[4];stream=struct.unpack('!I',h[5:])[0]&0x7fffffff;data=exact(n)
 if kind==4 and not(flags&1):s.sendall(frame(4,1,0,b''))
 if kind==0 and stream==1:
  body.extend(data)
  if len(body)>2000000:raise RuntimeError('response too large')
 if stream==1 and kind==3:raise RuntimeError('stream reset')
 if stream==1 and flags&1 and kind in (0,1):break
s.close()
if not body.startswith(b'# HELP'):raise RuntimeError('not a metrics response')
(p/(name+'.metrics')).write_bytes(body)
values={};opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
for x in ('invocations','tool-duration-nanos','http-dispatch'):
 with opener.open('http://10.42.0.226:18081/benchmark/'+x,timeout=10) as r:values[x]=json.load(r)
(p/(name+'.upstream.json')).write_text(json.dumps(values,sort_keys=True))
print(name,'metrics',len(body))
