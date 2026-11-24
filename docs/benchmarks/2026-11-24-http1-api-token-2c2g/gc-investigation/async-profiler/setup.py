import json,time,urllib.request,urllib.error
from pathlib import Path
base='http://10.42.1.225:6011'; work=Path('/tmp/bench')
u=urllib.request.build_opener(urllib.request.ProxyHandler({}))
def call(path, payload=None, token=None):
 h={'Content-Type':'application/json','Accept':'application/json, text/event-stream'}
 if token:h['Authorization']='Bearer '+token
 if path=='/mcp':
  h['MCP-Protocol-Version']='2026-07-28'; h['Mcp-Method']=payload['method']
  payload['params']['_meta']={'io.modelcontextprotocol/protocolVersion':'2026-07-28','io.modelcontextprotocol/clientInfo':{'name':'benchmark','version':'1'},'io.modelcontextprotocol/clientCapabilities':{}}
  if payload['method']=='tools/call':h['Mcp-Name']=payload['params']['name']
 req=urllib.request.Request(base+path,data=None if payload is None else json.dumps(payload).encode(),headers=h)
 try:
  with u.open(req,timeout=30) as r:return r.status,json.loads(r.read())
 except urllib.error.HTTPError as e: raise RuntimeError(f'{path} status={e.code} '+e.read(500).decode()) from e
for i in range(120):
 try:
  if call('/health')[0]==200:break
 except Exception:time.sleep(.5)
else:raise RuntimeError('gateway readiness timeout')
admin=work.joinpath('bootstrap').read_text()
status,gw=call('/gateways',{'name':'h1benchmark','url':'http://10.42.0.226:18081/mcp','transport':'streamable-http','auth_type':'open','visibility':'public'},admin)
print('gateway registration',status,'tools',gw.get('tool_count'),flush=True)
status,login=call('/auth/login',{'username':'bench_admin','password':work.joinpath('password').read_text()})
session=login['access_token']
status,created=call('/tokens',{'name':'h1benchmark','permissions':['tools.read','tools.execute'],'teams':[],'expires_in_seconds':14400},session)
assert status==201
api=created['access_token']; (work/'api-token').write_text(api); (work/'api-token').chmod(0o600)
assert created['token']['subject'] not in ('bootstrap','')
print('real API token created for human user, permissions tools.read and tools.execute',flush=True)
for i in range(80):
 try:
  _,res=call('/mcp',{'jsonrpc':'2.0','id':1,'method':'tools/list','params':{}},api)
  if any(x.get('name')=='immediate' for x in res.get('result',{}).get('tools',[])):break
 except Exception: pass
 time.sleep(.25)
else:raise RuntimeError('API token snapshot did not expose the tool')
_,res=call('/mcp',{'jsonrpc':'2.0','id':2,'method':'tools/call','params':{'name':'immediate','arguments':{}}},api)
assert any(x.get('text')=='ok' for x in res.get('result',{}).get('content',[])),res
print('API-token list and immediate call succeeded',flush=True)
