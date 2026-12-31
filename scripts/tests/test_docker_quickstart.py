"""Security and loopback contracts for the disposable Docker example."""
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import tarfile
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
        listing = {'jsonrpc': '2.0', 'id': 1, 'result': {'tools': [{'name': demo.TOOL}]}}
        probes = [http_error(401, 'Invalid session'), http_error(401, 'Unauthorized'), listing]
        with patch.object(demo, 'post', side_effect=probes) as post, patch.object(
                demo, 'invoke', return_value=expected) as call, patch.object(demo.time, 'sleep'):
            self.assertEqual(demo.invoke_when_session_visible('session'), expected)
            self.assertEqual(['tools/list'] * 3, [entry.args[-1] for entry in post.call_args_list])
            call.assert_called_once_with('session')
        for error in [http_error(401, 'Bad credentials'), http_error(503, 'Unavailable'), http_error(403, 'Forbidden')]:
            with self.subTest(status=error.code), patch.object(demo, 'post', side_effect=error) as post, \
                    patch.object(demo, 'invoke') as call:
                with self.assertRaises(urllib.error.HTTPError):
                    demo.invoke_when_session_visible('session')
                self.assertEqual(post.call_count, 1)
                call.assert_not_called()
        with patch.object(demo, 'post', return_value=listing), patch.object(
                demo, 'invoke', side_effect=http_error(401, 'Invalid session')) as call:
            with self.assertRaises(urllib.error.HTTPError):
                demo.invoke_when_session_visible('session')
            call.assert_called_once_with('session')

    def test_new_session_cannot_dispatch_after_missing_tool_or_deadline(self):
        listing = {'jsonrpc': '2.0', 'id': 1, 'result': {'tools': []}}
        with patch.object(demo, 'post', return_value=listing), patch.object(demo, 'invoke') as call, \
                patch.object(demo.time, 'monotonic', side_effect=[0, 0, 25, 25]), patch.object(demo.time, 'sleep'):
            with self.assertRaises(RuntimeError):
                demo.invoke_when_session_visible('session')
            call.assert_not_called()

    def test_unexpected_discovery_and_shutdown_stop_before_dispatch(self):
        bad = urllib.error.HTTPError('http://127.0.0.1/mcp', 401, 'error', {}, io.BytesIO(b'not JSON'))
        with patch.object(demo, 'invoke') as call:
            with patch.object(demo, 'post', side_effect=bad), self.assertRaises(urllib.error.HTTPError):
                demo.invoke_when_session_visible('session')
            with patch.object(demo, 'post', return_value={'error': {}}), self.assertRaises(RuntimeError):
                demo.invoke_when_session_visible('session')
            stopping = threading.Event()
            empty = {'jsonrpc': '2.0', 'id': 1, 'result': {'tools': []}}
            with patch.object(demo, 'post', return_value=empty) as post, patch.object(
                    stopping, 'wait', side_effect=lambda delay: stopping.set()):
                self.assertIsNone(demo.invoke_when_session_visible('session', stopping))
                self.assertEqual(1, post.call_count)
            call.assert_not_called()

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
case "$1:$2" in
  context:show) printf '%s\\n' test-context ;;
  context:inspect) printf '%s\\n' "$TEST_ENDPOINT" ;;
  "--host:$TEST_ENDPOINT") [ "$3" = version ] && printf '%s\\n' "$TEST_VERSION" ;;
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


class DockerPinnedEndpointTests(unittest.TestCase):
    def test_verified_candidate_uses_local_archive_and_rejects_bad_inputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            docker = folder / 'docker'
            docker.write_text("""#!/bin/sh
case "$1:$2" in
  context:show) echo selected-local ;;
  context:inspect) echo unix:///tmp/docker.sock ;;
  --host:unix:///tmp/docker.sock)
    case "$3" in
      version) echo 28.0.4 ;;
      build) for last do :; done
             test -s "$last/clever-jvm.tar.gz" || exit 99
             echo "$*" >> "$DOCKER_LOG" ;;
      run) echo "$*" >> "$DOCKER_LOG" ;;
      *) exit 98 ;;
    esac ;;
  *) exit 97 ;;
esac
""")
            docker.chmod(0o755)
            downloader = folder / 'curl'
            downloader.write_text('#!/bin/sh\necho unexpected-download >&2\nexit 99\n')
            downloader.chmod(0o755)
            log = folder / 'calls'
            env = dict(os.environ, PATH=tmp + os.pathsep + '/usr/bin:/bin', DOCKER_LOG=str(log))
            env.pop('DOCKER_HOST', None)
            name = 'clever-0.4.0-jvm-linux-amd64'
            archive = folder / (name + '.tar.gz')
            def fixture(version='0.4.0', runtime='jvm', platform='linux-amd64', source=''):
                data = (f'version={version}\nruntime={runtime}\nplatform={platform}\n'
                        f'sha={"a"*40}\ntree={"b"*40}\n{source}').encode()
                with tarfile.open(archive, 'w:gz') as bundle:
                    info = tarfile.TarInfo(name + '/meta/manifest.properties')
                    info.size = len(data)
                    bundle.addfile(info, io.BytesIO(data))
                return hashlib.sha256(archive.read_bytes()).hexdigest()

            def launch(*args):
                return subprocess.run(['sh', str(DEMO_DIR / 'run.sh'), *args],
                                      env=env, capture_output=True, text=True, timeout=10)

            digest = fixture()
            for args in [('--candidate',), ('--candidate', archive, '0' * 64),
                         ('--candidate', archive, 'invalid'), ('--other', archive, digest)]:
                result = launch(*args)
                self.assertNotEqual(result.returncode, 0)
                self.assertNotIn('unexpected-download', result.stderr)
                self.assertFalse(log.exists())
            for changes in [dict(version='0.4.0-SNAPSHOT'), dict(runtime='aot'),
                            dict(platform='portable'), dict(source='source=worktree\n')]:
                with self.subTest(changes=changes):
                    result = launch('--candidate', archive, fixture(**changes))
                    self.assertNotEqual(result.returncode, 0)
                    self.assertNotIn('unexpected-download', result.stderr)
                    self.assertFalse(log.exists())
            digest = fixture()
            result = launch('--candidate', archive, digest)
            self.assertEqual(0, result.returncode, result.stderr)
            build, run = log.read_text().splitlines()
            self.assertIn('--build-arg CLEVER_SHA256=' + digest, build)
            self.assertIn('clever-local-demo:0.4.0', build)
            self.assertIn('127.0.0.1:6011:6011 clever-local-demo:0.4.0', run)

    def test_checked_socket_is_used_for_version_build_and_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            bindir = Path(tmp)
            docker = bindir / 'docker'
            docker.write_text('''#!/bin/sh
printf '%s:%s:%s:%s:%s\n' "$1" "$2" "$3" "${DOCKER_CONTEXT-unset}" "${BUILDX_BUILDER-unset}" >> "$DOCKER_LOG"
case "$1:$2" in
  context:show) printf '%s\n' selected-local ;;
  context:inspect) printf '%s\n' 'unix:///tmp/docker demo.sock' ;;
  version:*) printf '%s\n' 28.0.4 ;;
  build:*) ;;
  run:*) ;;
  '--host:unix:///tmp/docker demo.sock')
    case "$3" in
      version) printf '%s\n' 28.0.4 ;;
      build) ;;
      run) [ "$4" = --rm ] && [ "$9" = --publish ] && [ "${10}" = 127.0.0.1:6011:6011 ] ;;
      *) exit 98 ;;
    esac ;;
  *) exit 99 ;;
esac
''')
            downloader = bindir / 'curl'
            downloader.write_text('#!/bin/sh\nfor last do :; done\n: > "$last"\n')
            checksum = bindir / 'sha256sum'
            checksum.write_text('#!/bin/sh\necho ec99d0c8ec34e99df8fd90872f14100a7d0d41ff9ec2b8cd3866b194c1e2352c\n')
            for tool in (docker, downloader, checksum):
                tool.chmod(0o755)
            log = bindir / 'docker.log'
            env = dict(os.environ, PATH=str(bindir) + os.pathsep + '/usr/bin:/bin',
                       DOCKER_CONTEXT='selected-local', BUILDX_BUILDER='other-builder', DOCKER_LOG=str(log))
            env.pop('DOCKER_HOST', None)
            run = subprocess.run(['sh', str(DEMO_DIR / 'run.sh')],
                                 env=env, capture_output=True, text=True)
            self.assertEqual(run.returncode, 0, run.stderr)
            calls = log.read_text().splitlines()
            self.assertEqual(calls[-3:], [
                '--host:unix:///tmp/docker demo.sock:version:unset:unset',
                '--host:unix:///tmp/docker demo.sock:build:unset:unset',
                '--host:unix:///tmp/docker demo.sock:run:unset:unset',
            ])


if __name__ == '__main__':
    unittest.main()
