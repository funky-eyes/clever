#!/bin/sh
set -eu
name="$1"; ns=clever-single-dispatch-ycfgvg8f; client=clever-aprof-diag-client1124
for method in list call; do
 echo "warming $name tools/$method with 15000 verified requests"
 kubectl -n "$ns" exec "$client" -- sh -c "cd /tmp/bench; BENCH_DELAY_MS=0 ./jre/bin/java -Xms128m -Xmx512m -XX:ActiveProcessorCount=4 -cp candidate.jar:. IndependentClient http://10.42.1.225:6011/mcp tools/${method} 4 15000 128 /tmp/bench/api-token > ${name}-warm-${method}.json 2>${name}-warm-${method}.err"
 kubectl -n "$ns" exec "$client" -- python3 -c "import json; d=json.load(open('/tmp/bench/${name}-warm-${method}.json')); assert d['requests']==15000 and d['successes']==15000 and d['errors']==0; print('validated warmup',d['method'],d['successes'])"
 kubectl -n "$ns" exec "$client" -- cat "/tmp/bench/${name}-warm-${method}.json" > "/tmp/${name}-warm-${method}.json"
done
