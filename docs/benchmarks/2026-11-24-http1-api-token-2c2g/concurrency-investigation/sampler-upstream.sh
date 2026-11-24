#!/bin/sh
set -eu
pidfile=/work/clever-h1-cpu-diag-1124-sampler.pid
if [ -e "$pidfile" ]; then exit 1; fi
echo $$ > "$pidfile"
trap 'rm -f "$pidfile"; exit 0' TERM INT EXIT
printf 'epoch_ns,cpu_usage_us,cpu_periods,cpu_throttled_periods,cpu_throttled_us,memory_current,memory_peak\n'
while :; do
  stamp=$(date +%s%N)
  cpu=$(awk '$1=="usage_usec"{a=$2} $1=="nr_periods"{b=$2} $1=="nr_throttled"{c=$2} $1=="throttled_usec"{d=$2} END{printf "%s,%s,%s,%s",a,b,c,d}' /sys/fs/cgroup/cpu.stat)
  printf '%s,%s,%s,%s\n' "$stamp" "$cpu" "$(cat /sys/fs/cgroup/memory.current)" "$(cat /sys/fs/cgroup/memory.peak)"
  sleep 1
done
