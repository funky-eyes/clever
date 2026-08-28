#!/usr/bin/env sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
META="$ROOT/core/src/main/resources/META-INF/native-image/icu.funkye/clever"
python3 - "$META" <<'PY'
import json, pathlib, sys
root = pathlib.Path(sys.argv[1])
proxy = json.loads((root / 'proxy-config.json').read_text())
resource = json.loads((root / 'resource-config.json').read_text())
expected = {
    ('java.sql.Connection',),
    ('java.sql.Statement',),
    ('java.sql.PreparedStatement',),
    ('java.sql.CallableStatement',),
}
actual = {tuple(x) for x in proxy}
missing = expected - actual
if missing:
    raise SystemExit(f'missing proxy registrations: {sorted(missing)}')
patterns = {x['pattern'] for x in resource['resources']['includes']}
for required in ('META-INF/services/.*', r'.*\.sql', 'static/.*'):
    if required not in patterns:
        raise SystemExit(f'missing resource pattern: {required}')
print('native-image metadata: OK')
PY
