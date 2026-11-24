#!/bin/sh
set -eu
ns=clever-single-dispatch-ycfgvg8f; gw=clever-aprof-diag-gw1124; client=clever-aprof-diag-client1124; name=async-rewarm
G() { kubectl -n "$ns" exec "$gw" -- "$@"; }
C() { kubectl -n "$ns" exec "$client" -- "$@"; }
pid=$(G jcmd -l | awk '$2=="/tmp/bench/candidate.jar" {print $1}')
[ -n "$pid" ]
G jcmd "$pid" VM.flags > /tmp/async-rewarm.flags
G jcmd "$pid" Compiler.queue > /tmp/async-rewarm.compiler-before.txt
C sh -c "cd /tmp/bench; rm -f ${name}.ready ${name}.go; BENCH_DELAY_MS=0 BENCH_BARRIER_PREFIX=/tmp/bench/${name} ./jre/bin/java -Xms128m -Xmx512m -XX:ActiveProcessorCount=4 -cp candidate.jar:. IndependentClient http://10.42.1.225:6011/mcp tools/call 4 100000 128 /tmp/bench/api-token > ${name}.json 2>${name}.err" & runner=$!
i=0
while ! C test -f "/tmp/bench/${name}.ready" 2>/dev/null; do
 if ! kill -0 "$runner" 2>/dev/null; then wait "$runner"; exit 1; fi
 i=$((i+1)); [ "$i" -le 180 ] || { kill "$runner"; exit 1; }
 sleep .2
done
C python3 /tmp/bench/capture_h2.py "${name}-before"
G /tmp/bench/async-profiler-4.6-linux-x64/bin/asprof start -e cpu -i 10000000 -j 256 -f /tmp/bench/async-rewarm.jfr "$pid" > /tmp/async-rewarm.profiler-start.txt
C touch "/tmp/bench/${name}.go"
wait "$runner"
G sh -c "/tmp/bench/async-profiler-4.6-linux-x64/bin/asprof stop $pid > /tmp/bench/async-rewarm.profiler-stop.txt"
C python3 /tmp/bench/capture_h2.py "${name}-after"
G jcmd "$pid" Compiler.queue > /tmp/async-rewarm.compiler-after.txt
G jcmd "$pid" Compiler.codelist > /tmp/async-rewarm.codelist.txt
G /tmp/bench/async-profiler-4.6-linux-x64/bin/jfrconv --cpu --norm --dot -o collapsed /tmp/bench/async-rewarm.jfr /tmp/bench/async-rewarm.collapsed
G /tmp/bench/async-profiler-4.6-linux-x64/bin/jfrconv --cpu --norm --dot -o html /tmp/bench/async-rewarm.jfr /tmp/bench/async-rewarm.html
C cat "/tmp/bench/${name}.json" > "/tmp/${name}.json"
C cat "/tmp/bench/${name}-before.metrics" > "/tmp/${name}-before.metrics"
C cat "/tmp/bench/${name}-after.metrics" > "/tmp/${name}-after.metrics"
C cat "/tmp/bench/${name}-before.upstream.json" > "/tmp/${name}-before.upstream.json"
C cat "/tmp/bench/${name}-after.upstream.json" > "/tmp/${name}-after.upstream.json"
echo 'async-profiler run complete'
