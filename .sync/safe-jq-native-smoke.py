import json
import os
import select
import struct
import subprocess
import sys

exe = sys.argv[1]
p = subprocess.Popen([exe, '--internal-jq-worker'], stdin=subprocess.PIPE,
                     stdout=subprocess.PIPE, stderr=subprocess.PIPE, env={})


def read_exact(length, timeout_seconds=5):
    data = bytearray()
    while len(data) < length:
        ready, _, _ = select.select([p.stdout], [], [], timeout_seconds)
        if not ready:
            p.kill()
            raise SystemExit(f'native jq worker response timed out after {timeout_seconds}s')
        chunk = os.read(p.stdout.fileno(), length - len(data))
        if not chunk:
            stderr = p.stderr.read().decode(errors='replace')[:500]
            raise SystemExit(f'native jq worker closed early: stderr={stderr}')
        data.extend(chunk)
    return bytes(data)


def request(payload):
    raw = json.dumps(payload, separators=(',', ':')).encode()
    p.stdin.write(struct.pack('>I', len(raw)))
    p.stdin.write(raw)
    p.stdin.flush()
    size = struct.unpack('>I', read_exact(4))[0]
    if size <= 0 or size > 2 * 1024 * 1024:
        p.kill()
        raise SystemExit(f'invalid native jq worker response length: {size}')
    return json.loads(read_exact(size))


try:
    first = request({
        'filter': '.items[].id',
        'max_output_bytes': 1048576,
        'input': {'items': [{'id': 2}, {'id': 4}]},
    })
    regex = request({
        'filter': '.name | test("^a"; "i")',
        'max_output_bytes': 1048576,
        'input': {'name': 'Alice'},
    })
    denied = request({
        'filter': 'env | keys',
        'max_output_bytes': 1048576,
        'input': {},
    })
    if first != {'ok': True, 'result': [2, 4]}:
        raise SystemExit(f'unexpected jq field result: {first!r}')
    if regex != {'ok': True, 'result': [True]}:
        raise SystemExit(f'unexpected jq regex result: {regex!r}')
    if denied != {'ok': False, 'error': 'invalid'}:
        raise SystemExit(f'unsafe jq builtin was not rejected: {denied!r}')
    p.stdin.close()
    code = p.wait(timeout=5)
    if code != 0:
        raise SystemExit(f'native jq worker exited with {code}: {p.stderr.read().decode(errors="replace")[:500]}')
    print('safe-jq native worker smoke: OK')
finally:
    if p.poll() is None:
        p.kill()
        try:
            p.wait(timeout=2)
        except subprocess.TimeoutExpired:
            pass
