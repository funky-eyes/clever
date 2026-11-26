#!/usr/bin/env python3
"""Capture one sanitized Pod/cgroup snapshot without running any workload.

Run only in the explicitly authorized disposable test namespace. The command
reads the live Pod twice and execs fixed read-only cgroup/JAR hash commands in
its clever container; it does not create, modify or delete Kubernetes objects.
Output omits Pod environment, configuration, secrets and all process arguments.
"""
from __future__ import annotations

import argparse
import json
from pathlib import PurePosixPath
import re
import subprocess
import sys

from verify_k3s_benchmark_evidence import cgroup_snapshot, pod_identity

NAME = re.compile(r'[a-z0-9](?:[-a-z0-9.]*[a-z0-9])?\Z')
CAPTURE = '''set -eu
printf "CPU_MAX "; cat /sys/fs/cgroup/cpu.max
printf "MEMORY_MAX "; cat /sys/fs/cgroup/memory.max
printf "MEMORY_CURRENT "; cat /sys/fs/cgroup/memory.current
printf "MEMORY_PEAK "; cat /sys/fs/cgroup/memory.peak
printf "CPU_STAT_BEGIN\\n"; cat /sys/fs/cgroup/cpu.stat; printf "CPU_STAT_END\\n"
printf "JAR_SHA256 "; sha256sum -- "$1" | cut -d " " -f 1
'''


def call(*args: str) -> str:
    result = subprocess.run(['kubectl', *args], capture_output=True, text=True,
                            timeout=30, check=False)
    if result.returncode != 0:
        # Never forward API errors: Kubernetes objects can contain secrets.
        raise ValueError('kubectl snapshot operation failed')
    if len(result.stdout) > 2_000_000:
        raise ValueError('kubectl response exceeds snapshot limit')
    return result.stdout


def sanitize(pod: dict) -> dict:
    metadata, spec, status = pod['metadata'], pod['spec'], pod['status']
    containers = [{'name': c['name'], 'resources': {
        kind: {key: c['resources'][kind][key] for key in ('cpu', 'memory')}
        for kind in ('requests', 'limits')}} for c in spec['containers']]
    states = []
    for c in status['containerStatuses']:
        state = {k: c[k] for k in ('name', 'ready', 'restartCount', 'containerID', 'imageID')}
        state['state'] = {'running': {}} if 'running' in c.get('state', {}) else {}
        states.append(state)
    clean_spec = {'nodeName': spec['nodeName'], 'containers': containers}
    for key in ('initContainers', 'ephemeralContainers'):
        if spec.get(key):
            clean_spec[key] = [{'name': c['name']} for c in spec[key]]
    return {'metadata': {'uid': metadata['uid']}, 'spec': clean_spec,
            'status': {'phase': status['phase'], 'qosClass': status['qosClass'],
                       'podIP': status['podIP'], 'containerStatuses': states}}


def parse_capture(raw: str) -> tuple[dict, str]:
    before, sep, rest = raw.partition('CPU_STAT_BEGIN\n')
    stat, end_sep, tail = rest.partition('CPU_STAT_END\n')
    if not sep or not end_sep:
        raise ValueError('invalid cgroup capture')
    fields = dict(line.split(' ', 1) for line in before.splitlines())
    stats = dict(line.split(' ', 1) for line in stat.splitlines())
    tail_fields = dict(line.split(' ', 1) for line in tail.splitlines())
    digest = tail_fields['JAR_SHA256']
    if not re.fullmatch(r'[0-9a-f]{64}', digest):
        raise ValueError('invalid JAR digest')
    snapshot = {'cpu.max': fields['CPU_MAX'], 'memory.max': fields['MEMORY_MAX'],
                'memory.current': int(fields['MEMORY_CURRENT']),
                'memory.peak': int(fields['MEMORY_PEAK']),
                'cpu.stat': {key: int(stats[key]) for key in
                             ('usage_usec', 'nr_periods', 'nr_throttled', 'throttled_usec')}}
    cgroup_snapshot(snapshot)
    return snapshot, digest


def capture(namespace: str, pod: str, jar_path: str) -> dict:
    if not NAME.fullmatch(namespace) or not NAME.fullmatch(pod):
        raise ValueError('namespace and Pod must be Kubernetes names')
    path = PurePosixPath(jar_path)
    if not path.is_absolute() or '..' in path.parts or '\x00' in jar_path:
        raise ValueError('candidate JAR path must be absolute')
    first = sanitize(json.loads(call('-n', namespace, 'get', 'pod', pod, '-o', 'json')))
    identity = pod_identity(first)
    raw = call('-n', namespace, 'exec', pod, '-c', 'clever', '--',
               '/bin/sh', '-c', CAPTURE, 'clever-snapshot', jar_path)
    group, digest = parse_capture(raw)
    second = sanitize(json.loads(call('-n', namespace, 'get', 'pod', pod, '-o', 'json')))
    if identity != pod_identity(second):
        raise ValueError('Pod identity changed during snapshot')
    return {'pod': second, 'cgroup': group, 'jar_sha256': digest}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--namespace', required=True)
    parser.add_argument('--pod', required=True)
    parser.add_argument('--jar-path', required=True)
    args = parser.parse_args()
    try:
        print(json.dumps(capture(args.namespace, args.pod, args.jar_path), sort_keys=True))
        return 0
    except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError) as exc:
        print('snapshot capture failed: ' + str(exc), file=sys.stderr)
        return 2


if __name__ == '__main__':
    raise SystemExit(main())
