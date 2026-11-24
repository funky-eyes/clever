#!/bin/sh
set -eu
name="$1"; concurrency="$2"; count=${3:-40000}; delay=${4:-0}
ns=clever-single-dispatch-ycfgvg8f
gw=clever-gc-diag-gw1124
client=clever-gc-diag-client1124
run_gw() { kubectl -n "$ns" exec "$gw" -- "$@"; }
run_client() { kubectl -n "$ns" exec "$client" -- "$@"; }
pid=$(run_gw jcmd -l | awk '$2=="/tmp/bench/candidate.jar" {print $1}')
[ -n "$pid" ]
run_gw jcmd "$pid" VM.flags > "/tmp/${name}.flags"
run_client sh -c "cd /tmp/bench; rm -f ${name}.ready ${name}.go; BENCH_DELAY_MS=${delay} BENCH_BARRIER_PREFIX=/tmp/bench/${name} ./jre/bin/java -Xms128m -Xmx512m -XX:ActiveProcessorCount=4 -cp candidate.jar:. IndependentClient http://10.42.1.219:6011/mcp tools/call ${concurrency} ${count} 128 /tmp/bench/api-token > ${name}.json 2>${name}.err" & runner=$!
i=0
while ! run_client test -f "/tmp/bench/${name}.ready" 2>/dev/null; do
 if ! kill -0 "$runner" 2>/dev/null; then wait "$runner"; exit 1; fi
 i=$((i+1)); [ "$i" -le 180 ] || { kill "$runner"; exit 1; }
 sleep .2
done
run_client python3 /tmp/bench/capture_h2.py "${name}-before"
run_gw jcmd "$pid" JFR.start name=measure settings=/tmp/bench/minimal.jfc > "/tmp/${name}.jfrstart"
run_gw sh -c 'date +%s%N; cat /sys/fs/cgroup/cpu.max /sys/fs/cgroup/cpu.stat; cat /sys/fs/cgroup/memory.current' > "/tmp/${name}.before.cgroup"
run_client touch "/tmp/bench/${name}.go"
wait "$runner"
run_gw sh -c 'date +%s%N; cat /sys/fs/cgroup/cpu.max /sys/fs/cgroup/cpu.stat; cat /sys/fs/cgroup/memory.current' > "/tmp/${name}.after.cgroup"
run_client python3 /tmp/bench/capture_h2.py "${name}-after"
run_gw jcmd "$pid" JFR.stop name=measure filename="/tmp/bench/${name}.jfr" > "/tmp/${name}.jfrstop"
run_gw jfr print --json --events jdk.GarbageCollection,jdk.GCPhasePause,jdk.SafepointBegin,jdk.ExecuteVMOperation "/tmp/bench/${name}.jfr" > "/tmp/${name}.gc.json"
run_gw sh -c 'cat /tmp/bench/gc.log' > "/tmp/${name}.gc.log"
run_client cat "/tmp/bench/${name}.json" > "/tmp/${name}.json"
run_client cat "/tmp/bench/${name}-before.metrics" > "/tmp/${name}-before.metrics"
run_client cat "/tmp/bench/${name}-after.metrics" > "/tmp/${name}-after.metrics"
run_client cat "/tmp/bench/${name}-before.upstream.json" > "/tmp/${name}-before.upstream.json"
run_client cat "/tmp/bench/${name}-after.upstream.json" > "/tmp/${name}-after.upstream.json"
echo "completed ${name}"
