import copy
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from verify_k3s_benchmark_evidence import verify


def pod(uid, node):
    return {
        'metadata': {'uid': uid},
        'spec': {'nodeName': node, 'containers': [{'name': 'clever', 'resources': {
            'requests': {'cpu': '2', 'memory': '2Gi'},
            'limits': {'cpu': '2000m', 'memory': '2147483648'},
        }}]},
        'status': {'phase': 'Running', 'qosClass': 'Guaranteed',
                   'podIP': '10.42.0.' + ('1' if uid == 'a' else '2'), 'containerStatuses': [{
            'name': 'clever', 'ready': True, 'restartCount': 0, 'state': {'running': {}},
            'containerID': 'containerd://' + uid, 'imageID': 'sha256:sameimage',
        }]},
    }


def group(usage, periods, throttled):
    return {'cpu.max': '200000 100000', 'memory.max': '2147483648',
            'memory.current': 200, 'memory.peak': 300,
            'cpu.stat': {'usage_usec': usage, 'nr_periods': periods,
                         'nr_throttled': throttled, 'throttled_usec': throttled * 10}}


def metrics(count):
    return ('# TYPE clever_mcp_requests_total counter\n'
            'clever_mcp_requests_total{method="tools/list",outcome="success"} %s\n' % count)


def fixture():
    result = {'method': 'tools/list', 'protocol': 'h1', 'connection': 'worker_client_reuse',
              'requests': 100, 'successes': 100, 'errors': 0, 'error_rate_percent': 0.0,
              'replica_evidence_valid': True, 'error_kinds': {},
              'warmup': 10, 'concurrency': 2, 'warmup_errors': 0, 'warmup_error_kinds': {},
              'negotiated_protocol_counts': {'h1': 100}, 'warmup_protocol_counts': {'h1': 10},
              'replicas': []}
    for uid, node, count in [('a', 'node-a', 45), ('b', 'node-b', 55)]:
        initial = pod(uid, node)
        result['replicas'].append({'pod_start': initial, 'pod_end': copy.deepcopy(initial),
                                   'jar_sha256_start': 'a' * 64, 'jar_sha256_end': 'a' * 64,
                                   'metrics_url': 'https://' + initial['status']['podIP'] + ':8080/metrics',
                                   'cgroup_start': group(10, 10, 1),
                                   'cgroup_end': group(100, 20, 3),
                                   'metrics_start': metrics(4), 'metrics_end': metrics(4 + count)})
    return result


class BenchmarkEvidenceTest(unittest.TestCase):
    def test_independent_replicas_and_cpu_throttling(self):
        result = verify(fixture())
        self.assertEqual(result['counter_total'], 100)
        self.assertEqual([p['mcp_requests'] for p in result['replicas']], [45, 55])
        self.assertEqual(result['replicas'][0]['cpu_stat_delta']['nr_throttled'], 2)

    def test_single_replica(self):
        evidence = fixture()
        evidence['replicas'] = evidence['replicas'][:1]
        evidence['requests'] = evidence['successes'] = 45
        evidence['negotiated_protocol_counts'] = {'h1': 45}
        self.assertEqual(verify(evidence)['counter_total'], 45)

    def test_requests_limits_and_runtime_cgroup_are_all_required(self):
        for section, key, value in [('pod_start', 'cpu', '1500m'), ('pod_end', 'memory', '1Gi')]:
            evidence = fixture()
            evidence['replicas'][0][section]['spec']['containers'][0]['resources']['limits'][key] = value
            with self.subTest(section=section, key=key), self.assertRaises(ValueError):
                verify(evidence)
        for key, value in [('cpu.max', 'max 100000'), ('memory.max', 'max')]:
            evidence = fixture()
            evidence['replicas'][0]['cgroup_end'][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                verify(evidence)

    def test_restarts_different_images_and_colocation_fail(self):
        for change in ('restart', 'image', 'jar', 'node', 'ephemeral'):
            evidence = fixture()
            target = evidence['replicas'][1]
            for phase in ('pod_start', 'pod_end'):
                if change == 'restart': target[phase]['status']['containerStatuses'][0]['restartCount'] = 1
                if change == 'image': target[phase]['status']['containerStatuses'][0]['imageID'] = 'sha256:other'
                if change == 'node': target[phase]['spec']['nodeName'] = 'node-a'
                if change == 'ephemeral': target[phase]['spec']['ephemeralContainers'] = [{'name': 'debug'}]
            if change == 'jar':
                target['jar_sha256_start'] = target['jar_sha256_end'] = 'b' * 64
            with self.subTest(change=change), self.assertRaises(ValueError):
                verify(evidence)

    def test_counter_resets_missing_distribution_and_accounting_fail(self):
        for change in ('reset', 'zero', 'undercount', 'overcount', 'missing_type'):
            evidence = fixture()
            if change == 'reset': evidence['replicas'][0]['metrics_end'] = metrics(1)
            if change == 'zero': evidence['replicas'][0]['metrics_end'] = metrics(4)
            if change == 'undercount': evidence['replicas'][0]['metrics_end'] = metrics(48)
            if change == 'overcount': evidence['replicas'][0]['metrics_end'] = metrics(50)
            if change == 'missing_type': evidence['replicas'][0]['metrics_start'] = ''
            with self.subTest(change=change), self.assertRaises(ValueError):
                verify(evidence)

    def test_error_and_protocol_evidence_fails_closed(self):
        for change in ('warmup_error', 'measured_error', 'warmup_error_kinds',
                       'protocol', 'warmup_protocol', 'connection', 'bool_count', 'bad_rate', 'invalid_replica'):
            evidence = fixture()
            if change == 'warmup_error': evidence['warmup_errors'] = 1
            if change == 'measured_error':
                evidence['successes'] = 99
                evidence['errors'] = 1
            if change == 'warmup_error_kinds': evidence['warmup_error_kinds'] = {'timeout': 1}
            if change == 'protocol': evidence['negotiated_protocol_counts'] = {'h2': 100}
            if change == 'warmup_protocol': evidence['warmup_protocol_counts'] = {'h1': 9}
            if change == 'connection': evidence['connection'] = 'persistent_per_worker'
            if change == 'bool_count': evidence['negotiated_protocol_counts'] = {'h1': True}
            if change == 'bad_rate': evidence['error_rate_percent'] = 0.1
            if change == 'invalid_replica': evidence['replica_evidence_valid'] = False
            with self.subTest(change=change), self.assertRaises(ValueError):
                verify(evidence)


if __name__ == '__main__':
    unittest.main()
