#!/usr/bin/env python3
"""Join sanitized Pod snapshots to the measured per-Pod counter barriers.

Input files are produced by capture_k3s_2c2g_snapshot.py and
benchmark_k3s_protocols.py. This is an offline operation; it never queries the
cluster or starts a benchmark. Input files must not contain secrets.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys
from urllib.parse import urlsplit

from verify_k3s_benchmark_evidence import verify


def assemble(run: dict, starts: list[dict], ends: list[dict]) -> dict:
    if len(starts) not in (1, 2) or len(starts) != len(ends):
        raise ValueError('one start and end snapshot per replica are required')
    snapshots = run['replica_metric_snapshots']
    if not isinstance(snapshots, list) or len(snapshots) != len(starts):
        raise ValueError('metrics and Pod snapshot counts differ')
    by_ip = {}
    for metrics in snapshots:
        ip = urlsplit(metrics['url']).hostname
        if not ip or ip in by_ip:
            raise ValueError('metrics must target distinct Pod IPs')
        by_ip[ip] = metrics
    replicas = []
    for before, after in zip(starts, ends):
        ip = before['pod']['status']['podIP']
        if ip not in by_ip:
            raise ValueError('Pod has no matching per-replica metrics')
        metrics = by_ip.pop(ip)
        replicas.append({'pod_start': before['pod'], 'pod_end': after['pod'],
                         'cgroup_start': before['cgroup'], 'cgroup_end': after['cgroup'],
                         'jar_sha256_start': before['jar_sha256'], 'jar_sha256_end': after['jar_sha256'],
                         'metrics_url': metrics['url'], 'metrics_start': metrics['before'],
                         'metrics_end': metrics['after']})
    fields = ('method', 'protocol', 'connection', 'requests', 'successes', 'errors',
              'error_rate_percent', 'replica_evidence_valid',
              'warmup', 'concurrency', 'warmup_errors', 'error_kinds', 'warmup_error_kinds',
              'negotiated_protocol_counts', 'warmup_protocol_counts')
    evidence = {field: run[field] for field in fields}
    evidence['replicas'] = replicas
    return {'evidence': evidence, 'verification': verify(evidence)}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', type=Path, required=True)
    parser.add_argument('--start', type=Path, action='append', required=True)
    parser.add_argument('--end', type=Path, action='append', required=True)
    args = parser.parse_args()
    try:
        run = json.loads(args.run.read_text())
        starts = [json.loads(path.read_text()) for path in args.start]
        ends = [json.loads(path.read_text()) for path in args.end]
        print(json.dumps(assemble(run, starts, ends), sort_keys=True))
        return 0
    except (OSError, KeyError, TypeError, ValueError) as exc:
        print('evidence assembly failed: ' + str(exc), file=sys.stderr)
        return 2


if __name__ == '__main__':
    raise SystemExit(main())
