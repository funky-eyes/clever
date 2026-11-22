import contextlib
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import tempfile
import types
import unittest
from unittest import mock

SCRIPT = Path(__file__).resolve().parents[1] / 'benchmark_k3s_snapshot.py'
spec = importlib.util.spec_from_file_location('benchmark_k3s_snapshot', SCRIPT)
bench = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bench)


class BenchmarkK3sTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        self.graal = self.root / 'graal'
        (self.graal / 'bin').mkdir(parents=True)
        (self.graal / 'bin/java').write_text('')
        self.jar = self.root / 'candidate.jar'
        self.jar.write_bytes(b'candidate')
        (self.root / 'db-password').write_text('test-secret-never-log')
        self.scripts = self.root / 'scripts'
        self.scripts.mkdir()
        for name in ('benchmark_jvm_snapshot.py', 'benchmark_mcp_keepalive.py', 'jvm_driver_command.py',
                     'smoke_jvm_multi_replica.py', 'smoke_session_auth.py', 'verify_native_smoke_response.py',
                     'measure_jvm_mcp_load.py', 'measure_jvm_health_load.py', 'smoke_jvm_restart.py'):
            (self.scripts / name).write_text('')
        self.args = types.SimpleNamespace(api_server='default', recover=None, jar=self.jar, scripts=self.scripts,
                                          db_password_file=self.root / 'db-password', database='clever_snapshot',
                                          label='candidate', requests=10, warmup=2, concurrency=2, timeout=30)
        self.stack = contextlib.ExitStack()
        self.addCleanup(self.stack.close)
        self.stack.enter_context(mock.patch.object(bench, 'ROOT', self.root))
        self.stack.enter_context(mock.patch.object(bench, 'GRAAL', self.graal))
        self.stack.enter_context(mock.patch.object(bench, 'NODE', 'test-node'))
        self.stack.enter_context(mock.patch.object(bench, 'parse_args', return_value=self.args))
        self.stack.enter_context(mock.patch.object(bench.pwd, 'getpwuid', return_value=types.SimpleNamespace(pw_name='tdops')))

    def run_case(self, status=0, create_timeout=False, delete_failure=False):
        calls = []
        result_dir = None
        digest = hashlib.sha256(b'candidate').hexdigest()
        def fake(*args, **kwargs):
            nonlocal result_dir
            calls.append(args[0])
            if args[0] == 'create':
                self.assertNotIn('test-secret-never-log', kwargs['data'])
                pod = json.loads(kwargs['data'])
                result_dir = Path(next(v['hostPath']['path'] for v in pod['spec']['volumes'] if v['name'] == 'result'))
                self.assertEqual(result_dir.stat().st_mode & 0o777, 0o700)
                results = [{'method': method, 'connection': connection, 'requests': 10,
                            'successes': 10 - status // 2, 'errors': status // 2,
                            'warmup_errors': 0, 'jvm_resources': {}}
                           for method in ('tools/list', 'tools/call') for connection in ('new', 'keepalive')]
                (result_dir / 'java-version').write_text('Oracle GraalVM 25')
                (result_dir / 'result.json').write_text(json.dumps({'jar_sha256': digest, 'label': 'candidate', 'results': results}))
                (result_dir / 'status').write_text(str(status))
                if create_timeout:
                    raise subprocess.TimeoutExpired('kubectl', 30)
            if args[0] == 'delete' and delete_failure:
                raise subprocess.TimeoutExpired('kubectl', 40)
            return types.SimpleNamespace(returncode=0, stdout='')
        stdout, stderr = io.StringIO(), io.StringIO()
        with mock.patch.object(bench, 'kubectl', side_effect=fake), contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            rc = bench.main()
        self.assertEqual(calls, ['create', 'delete'])
        return rc, json.loads(stdout.getvalue()), stderr.getvalue(), result_dir

    def test_missing_node_and_untrusted_alternate_fail_before_kubectl(self):
        with mock.patch.object(bench, 'NODE', ''), mock.patch.object(bench, 'kubectl') as kubectl:
            with self.assertRaisesRegex(ValueError, 'CLEVER_BENCH_NODE'):
                bench.main()
            kubectl.assert_not_called()
        self.args.api_server = 'known-alternate'
        with mock.patch.object(bench, 'ALTERNATE_API_SERVER', 'http://192.0.2.1:6443'), mock.patch.object(bench, 'kubectl') as kubectl:
            with self.assertRaisesRegex(ValueError, 'trusted HTTPS'):
                bench.main()
            kubectl.assert_not_called()

    def test_success_deletes_only_result_files(self):
        rc, output, _, directory = self.run_case()
        self.assertEqual(rc, 0)
        self.assertTrue(output['execution']['pod_cleanup_confirmed'])
        self.assertFalse(directory.exists())

    def test_benchmark_errors_are_returned(self):
        rc, output, _, directory = self.run_case(status=2)
        self.assertEqual(rc, 2)
        self.assertEqual(output['results'][0]['errors'], 1)
        self.assertFalse(directory.exists())

    def test_api_timeouts_preserve_result_and_recover_without_api(self):
        rc, output, stderr, directory = self.run_case(create_timeout=True, delete_failure=True)
        self.assertEqual(rc, 1)
        self.assertFalse(output['execution']['pod_cleanup_confirmed'])
        self.assertIn(str(directory), stderr)
        self.assertTrue((directory / 'result.json').is_file())
        self.args.recover = directory
        recovered = io.StringIO()
        with mock.patch.object(bench, 'kubectl', side_effect=AssertionError('unexpected API access')), contextlib.redirect_stdout(recovered):
            self.assertEqual(bench.main(), 0)
        self.assertFalse(json.loads(recovered.getvalue())['recovery']['jar_sha256_independently_verified'])

    def test_recovery_rejects_symlink(self):
        directory = self.root / 'snapshot-result-test'
        directory.mkdir(mode=0o700)
        (directory / 'status').symlink_to(self.root / 'db-password')
        with self.assertRaises(OSError):
            bench.read_result_file(directory, 'status', 16)

    def test_alternate_server_is_fixed_and_tls_is_not_disabled(self):
        with mock.patch.object(bench, 'API_SERVER', 'https://192.0.2.1:6443'), mock.patch.object(bench.subprocess, 'run') as run:
            run.return_value = types.SimpleNamespace(returncode=0)
            bench.kubectl('get', 'pod')
            argv = run.call_args.args[0]
            self.assertIn('--server=https://192.0.2.1:6443', argv)
            self.assertFalse(any('insecure-skip-tls-verify' in arg for arg in argv))


if __name__ == '__main__':
    unittest.main()
