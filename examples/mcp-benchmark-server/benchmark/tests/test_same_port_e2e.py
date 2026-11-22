"""Opt-in functional smoke against an operator-provided isolated gateway."""
import argparse
import os
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from benchmark_mcp_protocols import run_parallel


@unittest.skipUnless(os.environ.get('CLEVER_MCP_SAME_PORT_SMOKE') == '1', 'external gateway smoke not requested')
class SamePortProtocolTest(unittest.TestCase):
    def test_cleartext_h1_h2c_and_tls_h3_on_one_port(self):
        host = os.environ['CLEVER_MCP_SAME_PORT_HOST']
        port = int(os.environ['CLEVER_MCP_SAME_PORT_PORT'])
        ca_file = os.environ['CLEVER_MCP_SAME_PORT_CA']
        tool = os.environ.get('CLEVER_MCP_SAME_PORT_TOOL', 'immediate')
        authority = f'[{host}]' if ':' in host else host
        for protocol in ('h1', 'h2', 'h3'):
            scheme = 'https' if protocol == 'h3' else 'http'
            args = argparse.Namespace(url=f'{scheme}://{authority}:{port}/mcp', approved_host=host,
                                      requests=12, warmup=2, concurrency=4, processes=2, timeout=10,
                                      method='tools/call', tool=tool, protocol=protocol,
                                      ca_file=ca_file if protocol == 'h3' else None,
                                      pid=None, raw_out=None, progress_every=0)
            result = run_parallel(args)
            self.assertEqual((result['successes'], result['errors'], result['warmup_errors']), (12, 0, 0))
            self.assertEqual(result['transport_security'], 'tls' if protocol == 'h3' else 'cleartext')
            if protocol == 'h2': self.assertEqual(result['http2_mode'], 'prior_knowledge')
