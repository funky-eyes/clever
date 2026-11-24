#!/bin/sh
set -eu
cd /tmp/bench
export PYTHONPATH=/tmp/python CLEVER_MCP_BENCH_TOKEN="$(cat api-token)"
for workers in 2 4 8 16; do
 if [ "$workers" -lt 4 ]; then procs="$workers"; else procs=4; fi
 for round in 1 2; do
  name="sustain-c${workers}-r${round}"
  echo "starting $name" >&2
  python3 benchmark_mcp_protocols.py --url http://10.42.1.214:6011/mcp --approved-host 10.42.1.214 --protocol h1 --method tools/call --tool immediate --warmup 0 --requests 512 --concurrency "$workers" --processes "$procs" --progress-every 0 > "$name-warmup.json" 2> "$name-warmup.log"
  python3 capture.py "$name-before"
  python3 benchmark_mcp_protocols.py --url http://10.42.1.214:6011/mcp --approved-host 10.42.1.214 --protocol h1 --method tools/call --tool immediate --warmup 0 --requests 20000 --concurrency "$workers" --processes "$procs" --progress-every 0 --raw-out "$name.samples.gz" > "$name.json" 2> "$name.log"
  python3 capture.py "$name-after"
  echo "completed $name" >&2
 done
done
