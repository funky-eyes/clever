import test from 'node:test';
import assert from 'node:assert/strict';
import { readHealth, readPrometheus, parseRuntimeSample, appendRuntimeSample, createDashboardScope, trendSegments } from '../src/observability-data.ts';
test('health protocol is kept separate from an application version', () => {
  assert.deepEqual(readHealth({ status:'UP', name:'clever', protocol:'2026-07-28' }), { status:'UP', name:'clever', protocol:'2026-07-28' });
  for (const invalid of [null, {}, { status:'UP', name:'clever', protocol:1 }]) assert.throws(() => readHealth(invalid));
});
test('runtime samples report rates only across valid samples of the same process', () => {
  const sample = (at, start, total, errors) => parseRuntimeSample(`clever_process_start_time_seconds ${start}\nclever_jvm_memory_used_bytes 100\nclever_mcp_requests_total{method="tools/call",outcome="success"} ${total-errors}\nclever_mcp_requests_total{method="tools/call",outcome="internal_error"} ${errors}\n`, at);
  let history = appendRuntimeSample([], sample(1000, 20, 10, 1));
  assert.equal(history[0].mcpRate, null);
  history = appendRuntimeSample(history, sample(3000, 20, 16, 3));
  assert.equal(history[1].mcpRate, 3);
  assert.equal(history[1].mcpErrorRate, 100 / 3);
  history = appendRuntimeSample(history, sample(4000, 21, 1, 0));
  assert.equal(history.length, 1);
  assert.equal(history[0].mcpRate, null);
  history = appendRuntimeSample(history, sample(5000, 21, 0, 0));
  assert.equal(history[1].mcpRate, null);
  assert.equal(parseRuntimeSample('', 1).jdbcActive, null);
});
test('a reset or removal of one counter series cannot be hidden by growth in another', () => {
  const sample = (at, a, b) => parseRuntimeSample(`clever_process_start_time_seconds 20\nclever_mcp_requests_total{method="a",outcome="success"} ${a}\n${b === null ? '' : `clever_mcp_requests_total{method="b",outcome="success"} ${b}\n`}`, at);
  const first = appendRuntimeSample([], sample(1000, 100, 10));
  assert.equal(appendRuntimeSample(first, sample(2000, 1, 200)).at(-1).mcpRate, null);
  assert.equal(appendRuntimeSample(first, sample(2000, 200, null)).at(-1).mcpRate, null);
  assert.equal(appendRuntimeSample(first, sample(2000, 200, 20)).at(-1).mcpRate, 110);
});
test('duplicate or invalid counter series make rate unavailable but retain valid gauges', () => {
  const invalid = parseRuntimeSample('clever_jvm_memory_used_bytes 42\nclever_mcp_requests_total{method="a",outcome="success"} 1\nclever_mcp_requests_total{method="a",outcome="success"} 2\n', 1000);
  assert.equal(invalid.heapUsed, 42);
  assert.equal(invalid.mcpTotal, null);
  assert.equal(parseRuntimeSample('clever_mcp_requests_total{method="a",outcome="success"} NaN\n', 0).mcpTotal, null);
});
test('trend uses elapsed time and breaks at absent samples', () => {
  const points = [{ at: 1000, value: 1 }, { at: 2000, value: 2 }, { at: 11000, value: 1 }];
  assert.match(trendSegments(points)[0], /^0\.00,[^ ]+ 20\.00,[^ ]+ 200\.00,/);
  assert.deepEqual(trendSegments([{ at: 0, value: 1 }, { at: 1, value: null }, { at: 2, value: 2 }]), []);
  assert.deepEqual(trendSegments([{ at: 2, value: 1 }, { at: 1, value: 2 }]), []);
});
test('dashboard timeout aborts even when API ignores signal and permits a fresh request', async () => {
  let late, signal;
  const scope = createDashboardScope((path, init) => {
    if (path === '/slow') { signal = init.signal; return new Promise(resolve => { late = resolve; }); }
    return Promise.resolve('fresh');
  }, 10);
  await assert.rejects(scope.request('/slow'), { name: 'TimeoutError' });
  assert.equal(signal.aborted, true);
  assert.equal(await scope.request('/fresh'), 'fresh');
  late('stale');
  scope.dispose();
});
test('disposing dashboard scope aborts pending request and suppresses late completion', async () => {
  let late, signal;
  const scope = createDashboardScope((_path, init) => { signal = init.signal; return new Promise(resolve => { late = resolve; }); });
  const pending = scope.request('/metrics');
  await Promise.resolve();
  scope.dispose();
  assert.equal(signal.aborted, true);
  late('stale');
  await assert.rejects(pending, { name: 'AbortError' });
  await assert.rejects(scope.request('/metrics'), { name: 'AbortError' });
});
test('metrics preserve Prometheus text and reject an HTML success response', () => {
  const metrics = '# HELP clever_http_requests_total Requests\n# TYPE clever_http_requests_total counter\nclever_http_requests_total{route="/mcp",method="POST"} 2\n';
  assert.equal(readPrometheus(metrics), metrics);
  assert.equal(readPrometheus(null), '');
  assert.throws(() => readPrometheus('<html>unavailable</html>'));
  assert.throws(() => readPrometheus({}));
});
