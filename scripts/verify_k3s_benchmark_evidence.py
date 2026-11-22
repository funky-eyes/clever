#!/usr/bin/env python3
"""Validate sanitized 2 CPU / 2 GiB benchmark observations, offline only.

The input includes measurement/warm-up accounting, actual negotiated protocol
counts, connection semantics, and ``replicas``. Each replica includes Pod objects sampled before
and after measurement, cgroup-v2 snapshots and per-Pod Prometheus text sampled
at the measurement barriers. This tool never accesses the cluster or starts a
load test. It does not validate a performance result or make a GA decision.
"""
from __future__ import annotations

import argparse
from decimal import Decimal, InvalidOperation
import json
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit

CPU = Decimal(2)
MEMORY = 2 * 1024 ** 3
COUNTER = 'clever_mcp_requests_total'
TYPE = '# TYPE clever_mcp_requests_total counter'


def quantity(value: object, *, cpu: bool) -> Decimal:
    if not isinstance(value, str):
        raise ValueError('resource quantity must be a string')
    pattern = r'(\d+(?:\.\d+)?)(m)?' if cpu else r'(\d+)(Ki|Mi|Gi)?'
    match = re.fullmatch(pattern, value)
    if not match:
        raise ValueError('unsupported resource quantity')
    try:
        amount = Decimal(match.group(1))
    except InvalidOperation as exc:
        raise ValueError('invalid resource quantity') from exc
    unit = match.group(2)
    return amount * ({'m': Decimal('.001')} if cpu else {
        'Ki': Decimal(1024), 'Mi': Decimal(1024 ** 2), 'Gi': Decimal(1024 ** 3)
    }).get(unit, Decimal(1))


def pod_identity(pod: dict) -> tuple[str, str, str, str, str]:
    metadata, spec, status = pod['metadata'], pod['spec'], pod['status']
    containers = spec['containers']
    if len(containers) != 1 or containers[0]['name'] != 'clever':
        raise ValueError('exactly one clever container is required')
    if spec.get('initContainers') or spec.get('ephemeralContainers'):
        raise ValueError('init and ephemeral containers are excluded from this evidence contract')
    if status.get('qosClass') != 'Guaranteed' or status.get('phase') != 'Running':
        raise ValueError('Pod must be Running with Guaranteed QoS')
    container = containers[0]
    for kind in ('requests', 'limits'):
        resources = container['resources'][kind]
        if quantity(resources['cpu'], cpu=True) != CPU or quantity(resources['memory'], cpu=False) != MEMORY:
            raise ValueError('Pod requests and limits must each be 2 CPU and 2 GiB')
    states = status['containerStatuses']
    if len(states) != 1 or states[0].get('name') != 'clever' or not states[0].get('ready'):
        raise ValueError('clever container must be ready')
    state = states[0]
    if 'running' not in state.get('state', {}) or state.get('restartCount') != 0:
        raise ValueError('container restarted or is not running')
    result = (metadata['uid'], spec['nodeName'], state['containerID'], state['imageID'], status['podIP'])
    if not all(isinstance(value, str) and value for value in result):
        raise ValueError('Pod identity and immutable image ID are required')
    return result


def cgroup_snapshot(snapshot: dict) -> dict[str, int]:
    maximum = str(snapshot['cpu.max']).split()
    if len(maximum) != 2 or not all(x.isdigit() for x in maximum):
        raise ValueError('cpu.max must contain numeric quota and period')
    quota, period = map(int, maximum)
    if period <= 0 or quota != 2 * period:
        raise ValueError('effective cpu.max is not 2 CPUs')
    if str(snapshot['memory.max']) != str(MEMORY):
        raise ValueError('memory.max is not 2 GiB')
    parsed = {}
    for key in ('usage_usec', 'nr_periods', 'nr_throttled', 'throttled_usec'):
        value = snapshot['cpu.stat'][key]
        if isinstance(value, bool) or not isinstance(value, int) or value < 0:
            raise ValueError('invalid cpu.stat counter')
        parsed[key] = value
    for key in ('memory.current', 'memory.peak'):
        value = snapshot[key]
        if isinstance(value, bool) or not isinstance(value, int) or value < 0:
            raise ValueError('invalid memory sample')
        parsed[key] = value
    return parsed


def mcp_counter(metrics: str, method: str) -> int:
    if not isinstance(metrics, str) or TYPE not in metrics.splitlines():
        raise ValueError('missing MCP metric type declaration')
    result = 0
    outcomes = set()
    for line in metrics.splitlines():
        if not line.startswith(COUNTER + '{'):
            continue
        match = re.fullmatch(
            r'clever_mcp_requests_total\{method="([^"\\]*)",outcome="([^"\\]*)"\} (\d+)', line)
        if not match:
            raise ValueError('unexpected MCP counter format')
        found_method, outcome, value = match.groups()
        if found_method != method:
            continue
        if outcome in outcomes:
            raise ValueError('duplicate MCP outcome series')
        outcomes.add(outcome)
        result += int(value)
    return result


def verify(document: dict) -> dict:
    method = document['method']
    if method not in ('tools/list', 'tools/call'):
        raise ValueError('unsupported MCP method')
    protocol = document['protocol']
    if protocol not in ('h1', 'h2', 'h3') or document['connection'] != 'worker_client_reuse':
        raise ValueError('unsupported protocol or connection semantics')
    requests, successes = document['requests'], document['successes']
    errors, warmup_errors = document['errors'], document['warmup_errors']
    warmup, concurrency = document['warmup'], document['concurrency']
    if any(isinstance(n, bool) or not isinstance(n, int) for n in
           (requests, successes, errors, warmup_errors, warmup, concurrency)):
        raise ValueError('request counts must be integers')
    if requests <= 0 or concurrency <= 0 or warmup < concurrency or successes < 0 or errors < 0 or warmup_errors < 0:
        raise ValueError('invalid request accounting')
    if successes + errors != requests:
        raise ValueError('measured request accounting does not reconcile')
    rate = document['error_rate_percent']
    if isinstance(rate, bool) or not isinstance(rate, (int, float)) or rate != 0:
        raise ValueError('error rate must be zero')
    if document['replica_evidence_valid'] is not True:
        raise ValueError('runner did not validate per-replica evidence')
    if errors or warmup_errors or document['error_kinds'] != {} or document['warmup_error_kinds'] != {}:
        raise ValueError('benchmark measurement or warmup has errors')
    for field, expected in (('negotiated_protocol_counts', requests), ('warmup_protocol_counts', warmup)):
        counts = document[field]
        if (not isinstance(counts, dict) or set(counts) != {protocol}
                or type(counts[protocol]) is not int or counts[protocol] != expected):
            raise ValueError('observed negotiated protocols do not match every request')
    replicas = document['replicas']
    if not isinstance(replicas, list) or len(replicas) not in (1, 2):
        raise ValueError('one or two replicas are required')
    result = []
    identities = set()
    nodes = set()
    images = set()
    jars = set()
    for replica in replicas:
        identity = pod_identity(replica['pod_start'])
        if identity != pod_identity(replica['pod_end']):
            raise ValueError('Pod, node, container or image changed during measurement')
        uid, node, container, image, pod_ip = identity
        metrics_url = urlsplit(replica['metrics_url'])
        if (metrics_url.scheme != 'https' or metrics_url.hostname != pod_ip
                or metrics_url.path != '/metrics' or metrics_url.query or metrics_url.fragment):
            raise ValueError('per-replica metrics must be captured via its Pod IP')
        if uid in identities or node in nodes:
            raise ValueError('replicas must be unique and on distinct nodes')
        identities.add(uid); nodes.add(node); images.add(image)
        jar = replica['jar_sha256_start']
        if not isinstance(jar, str) or not re.fullmatch(r'[0-9a-f]{64}', jar):
            raise ValueError('a SHA-256 for the candidate JAR is required')
        if jar != replica['jar_sha256_end']:
            raise ValueError('candidate JAR changed during measurement')
        jars.add(jar)
        before, after = cgroup_snapshot(replica['cgroup_start']), cgroup_snapshot(replica['cgroup_end'])
        delta = {}
        for key in ('usage_usec', 'nr_periods', 'nr_throttled', 'throttled_usec'):
            delta[key] = after[key] - before[key]
            if delta[key] < 0:
                raise ValueError('cgroup counter reset during measurement')
        if delta['nr_throttled'] > delta['nr_periods']:
            raise ValueError('invalid CPU throttling counters')
        start = mcp_counter(replica['metrics_start'], method)
        end = mcp_counter(replica['metrics_end'], method)
        if end < start:
            raise ValueError('MCP counter reset during measurement')
        count = end - start
        if count == 0:
            raise ValueError('replica did not process the measured method')
        result.append({'pod_uid': uid, 'node': node, 'pod_ip': pod_ip, 'container_id': container, 'image_id': image,
                       'jar_sha256': jar,
                       'mcp_requests': count, 'cpu_stat_delta': delta,
                       'memory_peak_bytes_observed': max(before['memory.peak'], after['memory.peak'])})
    if len(images) != 1:
        raise ValueError('replicas use different image IDs')
    if len(jars) != 1:
        raise ValueError('replicas use different candidate JARs')
    counted = sum(replica['mcp_requests'] for replica in result)
    if counted < successes or counted > requests:
        raise ValueError('MCP request counters do not reconcile with measured client counts')
    return {'method': method, 'protocol': protocol, 'connection': document['connection'],
            'requests': requests, 'successes': successes, 'errors': errors,
            'error_rate_percent': rate, 'replica_evidence_valid': document['replica_evidence_valid'],
            'warmup': warmup, 'concurrency': concurrency, 'warmup_errors': warmup_errors,
            'error_kinds': document['error_kinds'], 'warmup_error_kinds': document['warmup_error_kinds'],
            'negotiated_protocol_counts': document['negotiated_protocol_counts'],
            'warmup_protocol_counts': document['warmup_protocol_counts'],
            'counter_total': counted, 'replicas': result,
            'limitations': ['resource limits do not reserve exclusive physical CPUs',
                            'workers reuse client objects; underlying connections and reconnects were not measured',
                            'memory.peak covers container lifetime, not only this measurement',
                            'caller must capture counters at measurement barriers',
                            'cgroup ancestor limits and interference require separate observation']}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('evidence', type=Path)
    args = parser.parse_args()
    try:
        evidence = json.loads(args.evidence.read_text())
        print(json.dumps(verify(evidence), sort_keys=True))
        return 0
    except (OSError, ValueError, KeyError, TypeError) as exc:
        print('invalid benchmark evidence: ' + str(exc), file=sys.stderr)
        return 2


if __name__ == '__main__':
    raise SystemExit(main())
