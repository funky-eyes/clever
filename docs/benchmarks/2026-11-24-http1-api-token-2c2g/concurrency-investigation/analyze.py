from pathlib import Path
from datetime import datetime
import csv
import json

root = Path(__file__).resolve().parent

def metrics(path):
    result = {}
    for line in path.read_text().splitlines():
        if line and not line.startswith('#') and ' ' in line:
            key, value = line.rsplit(' ', 1)
            try:
                result[key] = float(value)
            except ValueError:
                pass
    return result

with (root / 'gateway-cgroup.csv').open() as f:
    samples = [{key: int(value) for key, value in row.items()}
               for row in csv.DictReader(f) if all(row.values())]

for concurrency in (2, 4, 8, 16):
    for run in (1, 2):
        name = f'sustain-c{concurrency}-r{run}'
        result = json.loads((root / 'results' / (name + '.json')).read_text())
        before = metrics(root / 'results' / (name + '-before.metrics'))
        after = metrics(root / 'results' / (name + '-after.metrics'))
        def timing(phase):
            labels = '{protocol="http1",phase="' + phase + '"}'
            count = after['clever_transport_duration_seconds_count' + labels] - before['clever_transport_duration_seconds_count' + labels]
            total = after['clever_transport_duration_seconds_sum' + labels] - before['clever_transport_duration_seconds_sum' + labels]
            if count != result['successes']:
                raise ValueError(f'{name}: duration count {count} differs from successes')
            return 1000 * total / count
        key = 'clever_mcp_requests_total{method="tools/call",outcome="success"}'
        count = after[key] - before[key]
        if count != result['successes']:
            raise ValueError(f'{name}: request count {count} differs from successes')
        start = datetime.fromisoformat(result['started_utc']).timestamp()
        end = datetime.fromisoformat(result['ended_utc']).timestamp()
        rows = [row for row in samples if start <= row['epoch_ns']/1e9 <= end]
        if len(rows) < 2:
            raise ValueError(f'{name}: insufficient cgroup samples')
        first, last = rows[0], rows[-1]
        delta = (last['epoch_ns'] - first['epoch_ns'])/1e9
        cores = (last['cpu_usage_us'] - first['cpu_usage_us'])/1e6/delta
        periods = last['cpu_periods'] - first['cpu_periods']
        throttled = last['cpu_throttled_periods'] - first['cpu_throttled_periods']
        print(f'{name:15} qps={count/result["elapsed_seconds"]:7.1f} '
              f'request={timing("request"):5.3f}ms local={timing("request_local"):5.3f}ms '
              f'client={result["latency_ms"]["mean"]:5.3f}ms cpu={cores:.2f} '
              f'throttled={throttled}/{periods}')
