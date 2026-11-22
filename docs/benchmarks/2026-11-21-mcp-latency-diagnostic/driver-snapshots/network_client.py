import json, os, subprocess, sys
root="/tmp/clever-direct-latency-20261121"
token=sys.stdin.readline().strip()
if not token: raise SystemExit("missing token")
env=dict(os.environ); env["CLEVER_MCP_BENCH_TOKEN"]=token
url="https://192.0.2.1:"+sys.argv[1]+"/mcp"
with open(root+"/network-results.jsonl","w") as out:
 for concurrency in (1,4,16):
  for protocol in ("h1","h2","h3"):
   for method in ("tools/list","tools/call"):
    cmd=[root+"/venv/bin/python",root+"/benchmark_mcp_protocols.py","--url",url,"--protocol",protocol,"--method",method,"--ca-file",root+"/network-cert.pem","--requests","2000","--warmup","500","--concurrency",str(concurrency)]
    if method=="tools/call": cmd.extend(["--tool","snapshot_benchmark_local"])
    result=subprocess.run(cmd,env=env,text=True,capture_output=True,timeout=240)
    if result.returncode not in (0,2): raise RuntimeError("benchmark failed: "+protocol+" "+method+" "+result.stderr[-500:])
    value=json.loads(result.stdout); value["limitations"]=["client and gateway on separate k3s hosts","JVM synthetic upstream shares gateway host","H2 diagnostic","closed loop single run"]
    out.write(json.dumps(value)+"\n"); out.flush()
