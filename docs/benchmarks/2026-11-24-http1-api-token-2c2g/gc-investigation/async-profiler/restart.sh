#!/bin/sh
set -eu
collector="$1"
ns=clever-single-dispatch-ycfgvg8f; gw=clever-aprof-diag-gw1124; client=clever-aprof-diag-client1124
case "$collector" in g1) flag=-XX:+UseG1GC;; g1xms512) flag='-XX:+UseG1GC -Xms512m';; zgc) flag=-XX:+UseZGC;; *) exit 1;; esac
pid=$(kubectl -n "$ns" exec "$gw" -- jcmd -l | awk '$2=="/tmp/bench/candidate.jar"{print $1}')
if [ -n "$pid" ]; then kubectl -n "$ns" exec "$gw" -- kill "$pid"; fi
for i in $(seq 1 100); do
 pid=$(kubectl -n "$ns" exec "$gw" -- jcmd -l | awk '$2=="/tmp/bench/candidate.jar"{print $1}')
 [ -z "$pid" ] && break
 sleep .2
done
[ -z "$pid" ]
kubectl -n "$ns" exec "$gw" -- sh -c "rm -f /tmp/bench/gc.log; GC_FLAG='$flag' nohup sh /tmp/bench/start.sh >/tmp/bench/gateway.log 2>&1 </dev/null &"
kubectl -n "$ns" exec "$client" -- python3 /tmp/bench/setup.py
kubectl -n "$ns" exec "$gw" -- jcmd -l
