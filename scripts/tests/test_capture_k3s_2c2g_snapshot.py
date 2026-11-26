import copy
import json
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from capture_k3s_2c2g_snapshot import capture
if __package__:
    from .test_verify_k3s_benchmark_evidence import pod
else:
    from test_verify_k3s_benchmark_evidence import pod


def sample():
    return ('CPU_MAX 200000 100000\nMEMORY_MAX 2147483648\n'
            'MEMORY_CURRENT 100\nMEMORY_PEAK 200\nCPU_STAT_BEGIN\n'
            'usage_usec 50\nnr_periods 20\nnr_throttled 2\nthrottled_usec 10\n'
            'CPU_STAT_END\nJAR_SHA256 ' + 'a' * 64 + '\n')


class CaptureSnapshotTest(unittest.TestCase):
    def test_only_minimal_metadata_is_returned(self):
        original = pod('a', 'node-a')
        original['spec']['containers'][0]['env'] = [{'name': 'SECRET', 'value': 'must-not-leak'}]
        original['status']['containerStatuses'][0]['state']['running'] = {'secret': 'must-not-leak'}
        with patch('capture_k3s_2c2g_snapshot.call', side_effect=[json.dumps(original), sample(), json.dumps(original)]):
            result = capture('bench', 'clever-0', '/app/clever.jar')
        self.assertNotIn('must-not-leak', json.dumps(result))
        self.assertEqual(result['jar_sha256'], 'a' * 64)
        self.assertEqual(result['cgroup']['cpu.stat']['nr_throttled'], 2)

    def test_detects_pod_replacement_during_capture(self):
        original = pod('a', 'node-a')
        replaced = copy.deepcopy(original)
        replaced['metadata']['uid'] = 'new'
        with patch('capture_k3s_2c2g_snapshot.call', side_effect=[json.dumps(original), sample(), json.dumps(replaced)]):
            with self.assertRaises(ValueError):
                capture('bench', 'clever-0', '/app/clever.jar')

    def test_rejects_invalid_arguments_and_cgroup_before_success(self):
        with self.assertRaises(ValueError): capture('bad;namespace', 'pod', '/app/clever.jar')
        original = pod('a', 'node-a')
        with patch('capture_k3s_2c2g_snapshot.call', side_effect=[json.dumps(original), sample().replace('200000 100000', 'max 100000')]):
            with self.assertRaises(ValueError): capture('bench', 'pod', '/app/clever.jar')


if __name__ == '__main__':
    unittest.main()
