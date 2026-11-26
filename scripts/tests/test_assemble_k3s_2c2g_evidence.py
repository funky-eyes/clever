import copy
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from assemble_k3s_2c2g_evidence import assemble
if __package__:
    from .test_verify_k3s_benchmark_evidence import fixture
else:
    from test_verify_k3s_benchmark_evidence import fixture


def inputs():
    evidence = fixture()
    starts, ends, metrics = [], [], []
    for entry in evidence['replicas']:
        starts.append({'pod': entry['pod_start'], 'cgroup': entry['cgroup_start'],
                       'jar_sha256': entry['jar_sha256_start']})
        ends.append({'pod': entry['pod_end'], 'cgroup': entry['cgroup_end'],
                     'jar_sha256': entry['jar_sha256_end']})
        metrics.append({'url': entry['metrics_url'], 'before': entry['metrics_start'],
                        'after': entry['metrics_end']})
    run = {key: value for key, value in evidence.items() if key != 'replicas'}
    run['replica_metric_snapshots'] = list(reversed(metrics))
    return run, starts, ends


class AssembleEvidenceTest(unittest.TestCase):
    def test_matches_metric_snapshots_by_pod_ip(self):
        run, starts, ends = inputs()
        result = assemble(run, starts, ends)
        self.assertEqual([x['mcp_requests'] for x in result['verification']['replicas']], [45, 55])
        for key in ('errors', 'error_rate_percent', 'warmup_errors', 'protocol', 'connection',
                    'replica_evidence_valid', 'negotiated_protocol_counts'):
            self.assertEqual(result['evidence'][key], run[key])
            self.assertEqual(result['verification'][key], run[key])

    def test_missing_metrics_or_changed_candidate_are_rejected(self):
        run, starts, ends = inputs()
        bad_run = copy.deepcopy(run)
        bad_run['replica_metric_snapshots'][0]['url'] = 'https://10.42.0.99:8080/metrics'
        with self.assertRaises(ValueError): assemble(bad_run, starts, ends)
        ends[0]['jar_sha256'] = 'b' * 64
        with self.assertRaises(ValueError): assemble(run, starts, ends)

    def test_failed_warmup_or_protocol_mismatch_cannot_produce_evidence(self):
        run, starts, ends = inputs()
        for key, value in (('warmup_errors', 1), ('errors', 1),
                           ('negotiated_protocol_counts', {'h2': 100}),
                           ('warmup_protocol_counts', {'h1': 9})):
            candidate = copy.deepcopy(run)
            candidate[key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                assemble(candidate, starts, ends)


if __name__ == '__main__':
    unittest.main()
