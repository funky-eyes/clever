"""Security and loopback contracts for the disposable Docker example."""
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import patch
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = Path(__file__).resolve().parents[2]
DEMO_DIR = ROOT / 'examples' / 'docker-quickstart'
spec = importlib.util.spec_from_file_location('clever_docker_demo', DEMO_DIR / 'demo.py')
demo = importlib.util.module_from_spec(spec)
spec.loader.exec_module(demo)


class DemoContracts(unittest.TestCase):
    def test_child_cannot_inherit_production_settings_or_java_agents(self):
        inherited = {'CLEVER_AUTH_REQUIRED': 'false', 'CLEVER_DB_URL': 'jdbc:postgresql://real/db',
                     'CLEVER_CONFIG_FILE': '/secret/config', 'CLEVER_JWT_SECRET': 'real-secret',
                     'JAVA_TOOL_OPTIONS': '-javaagent:/tmp/x', '_JAVA_OPTIONS': '-Dsecret=x',
                     'JDK_JAVA_OPTIONS': '-Xmx1g', 'PATH': '/usr/bin'}
        with patch.dict(os.environ, inherited, clear=True):
            result = demo.child_environment('example-password')
        self.assertEqual(result['CLEVER_AUTH_REQUIRED'], 'true')
        self.assertEqual(result['CLEVER_HOST'], '0.0.0.0')
        self.assertTrue(result['CLEVER_DB_URL'].startswith('jdbc:h2:mem:'))
        self.assertNotEqual(result['CLEVER_JWT_SECRET'], 'real-secret')
        for key in ('CLEVER_CONFIG_FILE', 'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS'):
            self.assertNotIn(key, result)

    def test_new_session_retry_only_on_authentication_rejection(self):
        def http_error(status, detail):
            body = io.BytesIO(json.dumps({'detail': detail}).encode())
            return urllib.error.HTTPError('http://127.0.0.1/mcp', status, 'error', {}, body)

        expected = {'message': 'Hello from Clever!'}
        with patch.object(demo, 'invoke', side_effect=[http_error(401, 'Invalid session'), expected]) as call:
            with patch.object(demo.time, 'sleep'):
                self.assertEqual(demo.invoke_when_session_visible('session'), expected)
            self.assertEqual(call.call_count, 2)
        for error in [http_error(401, 'Bad credentials'), http_error(503, 'Unavailable')]:
            with self.subTest(status=error.code), patch.object(demo, 'invoke', side_effect=error) as call:
                with self.assertRaises(urllib.error.HTTPError):
                    demo.invoke_when_session_visible('session')
                self.assertEqual(call.call_count, 1)

    def test_http_redirect_does_not_forward_credentials(self):
        received = []

        class Target(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                received.append(self.headers.get('Authorization'))
                self.send_response(200)
                self.end_headers()

        target = ThreadingHTTPServer(('127.0.0.1', 0), Target)

        class Redirect(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                self.send_response(302)
                self.send_header('Location', f'http://127.0.0.1:{target.server_port}/')
                self.end_headers()

        source = ThreadingHTTPServer(('127.0.0.1', 0), Redirect)
        for server in (target, source):
            threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), demo.NoRedirect())
            req = urllib.request.Request(f'http://127.0.0.1:{source.server_port}/', data=b'{}',
                                         headers={'Authorization': 'Bearer test-secret'})
            with self.assertRaises(urllib.error.HTTPError) as caught:
                opener.open(req, timeout=3)
            self.assertEqual(caught.exception.code, 302)
            self.assertEqual(received, [])
        finally:
            for server in (source, target):
                server.shutdown()
                server.server_close()

    def test_script_refuses_remote_or_old_engines_before_download(self):
        with tempfile.TemporaryDirectory() as tmp:
            bindir = Path(tmp)
            docker = bindir / 'docker'
            docker.write_text('''#!/bin/sh
case "$1" in
  context) printf '%s\\n' "$TEST_ENDPOINT" ;;
  version) printf '%s\\n' "$TEST_VERSION" ;;
  *) echo "unexpected docker call" >&2; exit 99 ;;
esac
''')
            docker.chmod(0o755)
            curl = bindir / 'curl'
            curl.write_text('#!/bin/sh\necho unexpected-download >&2\nexit 99\n')
            curl.chmod(0o755)
            env = dict(os.environ, PATH=str(bindir) + os.pathsep + '/usr/bin:/bin',
                       TEST_ENDPOINT='unix:///var/run/docker.sock', TEST_VERSION='28.0.0')
            env.pop('DOCKER_HOST', None)
            for overrides, message in [
                ({'DOCKER_HOST': 'tcp://example.invalid:2375'}, 'DOCKER_HOST'),
                ({'TEST_ENDPOINT': 'ssh://remote.invalid'}, 'local Unix-socket'),
                ({'TEST_VERSION': '27.5.1'}, '28 or newer'),
                ({'TEST_VERSION': 'unknown'}, 'Cannot determine'),
            ]:
                with self.subTest(overrides=overrides):
                    result = subprocess.run(['sh', str(DEMO_DIR / 'run.sh')],
                                            env={**env, **overrides}, capture_output=True, text=True)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn(message, result.stderr)
                    self.assertNotIn('unexpected-download', result.stderr)


if __name__ == '__main__':
    unittest.main()
