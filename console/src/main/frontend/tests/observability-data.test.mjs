import test from 'node:test';
import assert from 'node:assert/strict';
import { readHealth, readPrometheus } from '../src/observability-data.ts';
test('health protocol is kept separate from an application version', () => {
  assert.deepEqual(readHealth({ status:'UP', name:'clever', protocol:'2026-07-28' }), { status:'UP', name:'clever', protocol:'2026-07-28' });
  for (const invalid of [null, {}, { status:'UP', name:'clever', protocol:1 }]) assert.throws(() => readHealth(invalid));
});
test('metrics preserve Prometheus text and reject an HTML success response', () => {
  const metrics = '# HELP clever_http_requests_total Requests\n# TYPE clever_http_requests_total counter\nclever_http_requests_total{route="/mcp",method="POST"} 2\n';
  assert.equal(readPrometheus(metrics), metrics);
  assert.equal(readPrometheus(null), '');
  assert.throws(() => readPrometheus('<html>unavailable</html>'));
  assert.throws(() => readPrometheus({}));
});
