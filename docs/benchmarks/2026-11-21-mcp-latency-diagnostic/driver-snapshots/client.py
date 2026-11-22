import concurrent.futures, http.client, json, math, statistics, sys, time
port,n,conc=map(int,sys.argv[1:])
def worker(i):
 c=http.client.HTTPConnection("192.0.2.1",port,timeout=5); samples=[]; failures=0
 for j in range(i,n,conc):
  start=time.perf_counter_ns()
  try:
   c.request("GET","/ha-payload.json"); r=c.getresponse(); body=r.read(); elapsed=(time.perf_counter_ns()-start)/1e6
   if r.status!=200 or body!=b"{\"source\":\"ha-fixture\",\"ok\":true}": failures+=1
   else: samples.append(elapsed)
  except (OSError,http.client.HTTPException): failures+=1; c.close(); c=http.client.HTTPConnection("192.0.2.1",port,timeout=5)
 c.close(); return samples,failures
start=time.perf_counter()
with concurrent.futures.ThreadPoolExecutor(max_workers=conc) as pool: values=list(pool.map(worker,range(conc)))
elapsed=time.perf_counter()-start; times=sorted(x for values_i,_ in values for x in values_i); errors=sum(x for _,x in values)
def pct(p): return round(times[max(0,math.ceil(len(times)*p)-1)],3) if times else None
print(json.dumps({"requests":n,"concurrency":conc,"errors":errors,"elapsed_s":round(elapsed,3),"qps":round(len(times)/elapsed,3),"mean_ms":round(statistics.fmean(times),3) if times else None,"p50_ms":pct(.5),"p95_ms":pct(.95),"p99_ms":pct(.99),"p999_ms":pct(.999)}))
