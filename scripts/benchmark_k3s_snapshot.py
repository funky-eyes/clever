#!/usr/bin/env python3
"""Run the isolated snapshot diagnostic in a short-lived k3s Pod.

Run on the approved k3s host as the unprivileged owner of the fixture. This
creates only a uniquely named Pod in the existing validation namespace. Its
stdout is a single redacted result; only result, status and Java version leave the Pod emptyDir.
Set CLEVER_BENCH_NODE, CLEVER_BENCH_FIXTURE_ROOT and CLEVER_BENCH_JDK_HOME for
the authorized fixture. Set CLEVER_BENCH_ALTERNATE_API_SERVER only when using
the optional TLS-verified alternate API server.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import pwd
import secrets
import signal
import stat
import subprocess
import tempfile
import sys
import time
from urllib.parse import urlsplit

NAMESPACE = 'clever-prod-snapshot-validation'
NODE = os.environ.get('CLEVER_BENCH_NODE', '')
ROOT = Path(os.environ.get('CLEVER_BENCH_FIXTURE_ROOT', '/tmp/clever-prod-snapshot'))
GRAAL = Path(os.environ.get('CLEVER_BENCH_JDK_HOME', '/usr/install/graalvm-jdk-25'))
IMAGE = 'python:3.12-slim'
API_SERVER = None
ALTERNATE_API_SERVER = os.environ.get('CLEVER_BENCH_ALTERNATE_API_SERVER', '')
DATABASES = ('clever_snapshot', 'clever_snapshot_2', 'clever_snapshot_3', 'clever_baseline', 'clever_baseline_2', 'clever_baseline_3', 'clever_baseline_4')


def kubectl(*args: str, data: str | None = None, timeout: int = 30, check: bool = True) -> subprocess.CompletedProcess:
    server = ['--server=' + API_SERVER] if API_SERVER else []
    result = subprocess.run(['kubectl', *server, '-n', NAMESPACE, *args], input=data, text=True,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout, check=False)
    if check and result.returncode:
        # Never echo command output: API errors can contain credential-bearing objects.
        raise RuntimeError('kubectl operation failed: ' + (args[0] if args else 'unknown'))
    return result


def safe_file(path: Path, root: Path, suffix: str | None = None) -> Path:
    if path.is_symlink() or not path.is_file():
        raise ValueError('expected an existing regular non-symlink file')
    resolved = path.resolve(strict=True)
    if not resolved.is_relative_to(root.resolve(strict=True)):
        raise ValueError('file is outside the isolated fixture directory')
    if suffix and resolved.suffix != suffix:
        raise ValueError('unexpected file suffix')
    return resolved


def read_result_file(directory: Path, name: str, limit: int) -> str:
    """Read only a bounded regular result file without following symlinks."""
    if name not in ('status', 'java-version', 'result.json'):
        raise ValueError('invalid result file name')
    if directory.is_symlink() or directory.parent != ROOT:
        raise ValueError('invalid result directory')
    fd = os.open(directory / name, os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(fd, 'rb') as stream:
        if not stat.S_ISREG(os.fstat(stream.fileno()).st_mode):
            raise ValueError('result must be a regular file')
        data = stream.read(limit + 1)
    if len(data) > limit:
        raise ValueError('result file is too large')
    return data.decode('utf-8')


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--api-server', choices=('default', 'known-alternate'), default='default',
                        help='use the existing kubeconfig server or the fixed, TLS-verified cluster alternate')
    parser.add_argument('--recover', type=Path, help='read a retained non-sensitive result directory without API access')
    parser.add_argument('--jar', type=Path)
    parser.add_argument('--scripts', type=Path)
    parser.add_argument('--db-password-file', type=Path, default=ROOT / 'db-password')
    parser.add_argument('--database', choices=DATABASES, default='clever_snapshot')
    parser.add_argument('--label', choices=('candidate', 'baseline'))
    parser.add_argument('--requests', type=int, default=10_000)
    parser.add_argument('--warmup', type=int, default=2_000)
    parser.add_argument('--concurrency', type=int, default=16)
    parser.add_argument('--timeout', type=int, default=900)
    args = parser.parse_args()
    if not args.recover and (not args.jar or not args.scripts or not args.label):
        parser.error('--jar, --scripts and --label are required for a new run')
    if not (1 <= args.requests <= 100_000 and 0 <= args.warmup <= 20_000
            and 1 <= args.concurrency <= min(64, args.requests) and 30 <= args.timeout <= 1800):
        parser.error('workload or timeout outside bounded limits')
    return args


def main() -> int:
    args = parse_args()
    global API_SERVER
    API_SERVER = ALTERNATE_API_SERVER if args.api_server == 'known-alternate' else None
    if args.api_server == 'known-alternate':
        endpoint = urlsplit(API_SERVER)
        if (endpoint.scheme != 'https' or not endpoint.hostname or endpoint.username is not None
                or endpoint.password is not None or endpoint.path not in ('', '/')
                or endpoint.query or endpoint.fragment):
            raise ValueError('set CLEVER_BENCH_ALTERNATE_API_SERVER to a trusted HTTPS API server')
    if ROOT.is_symlink() or ROOT.resolve(strict=True) != ROOT or ROOT.stat().st_uid != os.getuid():
        raise ValueError('isolated fixture root is not an owned, non-symlink directory')
    if os.getuid() == 0 or pwd.getpwuid(os.getuid()).pw_name != 'tdops':
        raise ValueError('run only as the unprivileged tdops fixture owner')
    if args.recover:
        directory = args.recover
        if (directory.parent != ROOT or not directory.name.startswith('snapshot-result-') or
                directory.is_symlink() or not directory.is_dir() or directory.stat().st_uid != os.getuid() or
                stat.S_IMODE(directory.stat().st_mode) != 0o700):
            raise ValueError('recovery directory is not an owned, private result directory')
        status = read_result_file(directory, 'status', 16).strip()
        version = read_result_file(directory, 'java-version', 4096).strip()
        if status not in ('0', '2') or 'Oracle GraalVM 25' not in version:
            raise ValueError('retained result has invalid status or Java version')
        recovered = json.loads(read_result_file(directory, 'result.json', 2_000_000))
        if not isinstance(recovered, dict) or not isinstance(recovered.get('results'), list):
            raise ValueError('retained benchmark result is invalid')
        recovered['recovery'] = {'directory': str(directory), 'benchmark_exit_status': int(status),
                                 'java_version': version, 'jar_sha256_independently_verified': False,
                                 'pod_cleanup_confirmed': False}
        print(json.dumps(recovered, sort_keys=True), flush=True)
        return int(status)
    if not NODE:
        raise ValueError('set CLEVER_BENCH_NODE to the explicitly authorized test node')
    jar = safe_file(args.jar, ROOT, '.jar')
    password = safe_file(args.db_password_file, ROOT)
    if password != (ROOT / 'db-password').resolve(strict=True):
        raise ValueError('only the isolated database password file is permitted')
    scripts = args.scripts.resolve(strict=True)
    if args.scripts.is_symlink() or not scripts.is_dir() or not scripts.is_relative_to(ROOT.resolve(strict=True)):
        raise ValueError('scripts must be a real directory inside the fixture')
    script_names = ('benchmark_jvm_snapshot.py', 'benchmark_mcp_keepalive.py', 'jvm_driver_command.py',
                    'smoke_jvm_multi_replica.py', 'smoke_session_auth.py', 'verify_native_smoke_response.py',
                    'measure_jvm_mcp_load.py', 'measure_jvm_health_load.py', 'smoke_jvm_restart.py')
    script_paths = [safe_file(scripts / entry, ROOT, '.py') for entry in script_names]
    if not GRAAL.is_dir() or not (GRAAL / 'bin/java').is_file():
        raise ValueError('approved GraalVM installation is unavailable')
    # A local file hash is compared to the JVM fixture's independently reported hash.
    with jar.open('rb') as source:
        digest = hashlib.sha256()
        for block in iter(lambda: source.read(1024 * 1024), b''):
            digest.update(block)
    expected_sha = digest.hexdigest()
    name = 'snapshot-bench-' + secrets.token_hex(10)
    result_dir = Path(tempfile.mkdtemp(prefix='snapshot-result-', dir=ROOT))
    result_dir.chmod(0o700)
    print('Non-sensitive recovery directory: ' + str(result_dir), file=sys.stderr, flush=True)
    command = '''/graal/bin/java -version > /tmp/java-version 2>&1
cp /tmp/java-version /result/.java-version.tmp && mv /result/.java-version.tmp /result/java-version
if ! grep -q 'Oracle GraalVM 25' /tmp/java-version; then printf '80' > /result/.status.tmp; mv /result/.status.tmp /result/status; sleep 600; exit 80; fi
PATH=/graal/bin:$PATH python3 /scripts/benchmark_jvm_snapshot.py --jar /candidate/candidate.jar --db-password-file /credentials/db-password --database "$BENCH_DB" --label "$BENCH_LABEL" --requests "$BENCH_REQUESTS" --warmup "$BENCH_WARMUP" --concurrency "$BENCH_CONCURRENCY" > /tmp/result.json 2> /tmp/bench-error
rc=$?
if [ "$rc" = 0 ] || [ "$rc" = 2 ]; then cp /tmp/result.json /result/.result.tmp && mv /result/.result.tmp /result/result.json || rc=81; fi
printf '%s' "$rc" > /result/.status.tmp && mv /result/.status.tmp /result/status
sleep 600
'''
    def volume(volume_name: str, path: Path, kind: str) -> dict:
        return {'name': volume_name, 'hostPath': {'path': str(path), 'type': kind}}
    def mount(volume_name: str, path: str) -> dict:
        return {'name': volume_name, 'mountPath': path, 'readOnly': True}
    pod = {'apiVersion': 'v1', 'kind': 'Pod', 'metadata': {'name': name, 'namespace': NAMESPACE,
           'labels': {'app': 'isolated-snapshot-benchmark'}}, 'spec': {
        'nodeSelector': {'kubernetes.io/hostname': NODE}, 'hostNetwork': True,
        'dnsPolicy': 'ClusterFirstWithHostNet', 'restartPolicy': 'Never',
        'activeDeadlineSeconds': args.timeout + 120,
        'securityContext': {'runAsUser': os.getuid(), 'runAsGroup': os.getgid(), 'fsGroup': os.getgid(),
                            'runAsNonRoot': True, 'seccompProfile': {'type': 'RuntimeDefault'}},
        'containers': [{'name': 'benchmark', 'image': IMAGE, 'imagePullPolicy': 'Never',
            'command': ['/bin/sh', '-c', command],
            'env': [{'name': k, 'value': str(v)} for k, v in (
                ('BENCH_DB', args.database), ('BENCH_LABEL', args.label), ('BENCH_REQUESTS', args.requests),
                ('BENCH_WARMUP', args.warmup), ('BENCH_CONCURRENCY', args.concurrency),
                ('PYTHONDONTWRITEBYTECODE', '1'), ('PYTHONNOUSERSITE', '1'), ('HOME', '/tmp'))],
            'securityContext': {'allowPrivilegeEscalation': False, 'readOnlyRootFilesystem': True,
                                'capabilities': {'drop': ['ALL']}},
            'volumeMounts': [mount('graal', '/graal'), mount('jar', '/candidate/candidate.jar'),
                             mount('password', '/credentials/db-password'),
                             {'name': 'tmp', 'mountPath': '/tmp'}, {'name': 'result', 'mountPath': '/result'}] +
                            [mount('script-' + str(i), '/scripts/' + path.name)
                             for i, path in enumerate(script_paths)]}],
        'volumes': [volume('graal', GRAAL, 'Directory'), volume('jar', jar, 'File'),
                    volume('password', password, 'File'), volume('result', result_dir, 'Directory'),
                    {'name': 'tmp', 'emptyDir': {}}] +
                   [volume('script-' + str(i), path, 'File') for i, path in enumerate(script_paths)]}}
    attempted = False
    previous_handlers = {}
    output = None
    status = None
    primary_error = None
    cleanup_error = False
    def interrupted(signum, _frame):
        raise InterruptedError('benchmark interrupted')
    for sig in (signal.SIGINT, signal.SIGTERM):
        previous_handlers[sig] = signal.signal(sig, interrupted)
    try:
        attempted = True
        try:
            kubectl('create', '-f', '-', data=json.dumps(pod), timeout=30)
        except (OSError, RuntimeError, subprocess.SubprocessError):
            # An API timeout is ambiguous: the API may have accepted the Pod.
            # Continue polling the local result directory; no repeated creation.
            print('Pod creation was not confirmed; waiting for local result', file=sys.stderr, flush=True)
        deadline = time.monotonic() + args.timeout
        while time.monotonic() < deadline:
            if (result_dir / 'status').exists():
                break
            time.sleep(2)
        else:
            raise TimeoutError('benchmark did not write its local result before the deadline')
        status = read_result_file(result_dir, 'status', 16).strip()
        version = read_result_file(result_dir, 'java-version', 4096).strip()
        if 'Oracle GraalVM 25' not in version:
            raise RuntimeError('Pod JVM is not the required Oracle GraalVM 25')
        if status not in ('0', '2'):
            raise RuntimeError('isolated benchmark failed; credential-bearing logs were not retrieved')
        output = json.loads(read_result_file(result_dir, 'result.json', 2_000_000))
        if output.get('jar_sha256') != expected_sha or output.get('label') != args.label:
            raise RuntimeError('benchmark artifact identity mismatch')
        cases = output.get('results')
        expected = {(m, c) for m in ('tools/list', 'tools/call') for c in ('new', 'keepalive')}
        if not isinstance(cases, list) or len(cases) != 4 or {(r.get('method'), r.get('connection')) for r in cases} != expected:
            raise RuntimeError('benchmark returned incomplete scenarios')
        for result in cases:
            if (result.get('requests') != args.requests or
                    result.get('successes', -1) + result.get('errors', -1) != args.requests):
                raise RuntimeError('benchmark returned incomplete request accounting')
            resource = result.get('jvm_resources', {})
            if not resource.get('samples'):
                resource['availability'] = 'unavailable: no JVM process samples'
        output['execution'] = {'node_selector': NODE, 'node_observed': 'not independently verified',
                               'namespace': NAMESPACE, 'host_network_requested': True,
                               'pod': name, 'java_version': version, 'jar_sha256': expected_sha,
                               'resource_scope': 'JVM process as sampled in the benchmark Pod',
                               'benchmark_exit_status': int(status)}
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as exc:
        primary_error = exc
    finally:
        try:
            if attempted:
                cleanup = kubectl('delete', 'pod', name, '--ignore-not-found=true', '--wait=true', '--timeout=30s',
                                  check=False, timeout=40)
                cleanup_error = cleanup.returncode != 0
        except (OSError, subprocess.SubprocessError):
            cleanup_error = True
        finally:
            for sig, handler in previous_handlers.items():
                signal.signal(sig, handler)
    if output is not None:
        output['execution']['pod_cleanup_confirmed'] = not cleanup_error
        output['execution']['recovery_directory'] = str(result_dir) if cleanup_error else None
        print(json.dumps(output, sort_keys=True), flush=True)
    if cleanup_error:
        print('Pod cleanup not confirmed: ' + name + '; retained results: ' + str(result_dir), file=sys.stderr)
    if primary_error is not None:
        print('benchmark failed: ' + str(primary_error) + '; retained results: ' + str(result_dir), file=sys.stderr)
        return 1
    if cleanup_error:
        return 1
    # Once output is delivered and the Pod is gone, remove only expected files.
    for filename in ('status', 'java-version', 'result.json'):
        (result_dir / filename).unlink(missing_ok=True)
    result_dir.rmdir()
    return int(status)


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as exc:
        print('benchmark failed: ' + str(exc), file=sys.stderr)
        raise SystemExit(1)
