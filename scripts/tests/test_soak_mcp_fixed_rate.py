"""Exercise fixed-rate soak reports without a gateway or any network requests."""
import argparse
import asyncio
import contextlib
import io
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import AsyncMock, MagicMock, patch

with patch.dict(sys.modules, {"httpx": MagicMock()}), patch.object(
        sys, "path", [str(Path(__file__).resolve().parents[1]), *sys.path]):
    import soak_mcp_fixed_rate as soak


class FixedRateReportTest(unittest.TestCase):
    def test_nearest_rank_empty_singleton_and_exact_tail(self):
        self.assertIsNone(soak.percentile([], 99.9))
        self.assertEqual(soak.percentile([1.23456], 99.9), 1.235)
        values = list(range(2000, 0, -1))
        self.assertEqual(soak.percentile(values, 99.9), 1998)
        self.assertEqual(soak.percentile(values, 100), 2000)
        self.assertEqual(values[0], 2000)

    def test_reject_out_of_range_percentiles(self):
        for value in (0, -1, 999, float("nan")):
            with self.subTest(value=value), self.assertRaises(soak.SoakError):
                soak.percentile([1.0], value)

    def test_both_nonempty_method_windows_emit_json_including_p999(self):
        async def samples(client, url, token, method, tool, qps, duration, start, windows, cap, timeout):
            window, = windows
            count = int(qps * duration)
            window.scheduled = window.submitted = window.completed = window.valid = count
            window.latencies_ms = list(range(1, count + 1))

        args = argparse.Namespace(url="http://127.0.0.1:8080/mcp", approved_host=None,
                                  duration_seconds=60, list_qps=50, call_qps=100,
                                  max_inflight_per_method=100, timeout_seconds=1, tool="immediate", output=None)
        output = io.StringIO()
        with patch.object(soak, "generate", samples), patch.object(soak.asyncio, "sleep", AsyncMock()), \
                contextlib.redirect_stdout(output):
            self.assertEqual(asyncio.run(soak.run(args, "fixture")), 0)
        _, listing, calling = map(json.loads, output.getvalue().splitlines())
        for record, method, n in ((listing, "tools/list", 3000), (calling, "tools/call", 6000)):
            self.assertEqual(record["method"], method)
            self.assertEqual(record["completed"], n)
            self.assertEqual(record["errors"], {})
            self.assertEqual(record["latency_ms"], {
                "average": (n + 1) / 2, "p50": n // 2, "p95": 95 * n // 100,
                "p99": 99 * n // 100, "p999": 999 * n // 1000, "max": n,
            })
