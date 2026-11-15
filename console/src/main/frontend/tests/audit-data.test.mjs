import test from 'node:test';
import assert from 'node:assert/strict';
import { AUDIT_PAGE_SIZE, auditSearchPath, readAuditPage } from '../src/audit-data.ts';

const row = i => ({ id: 'a-' + i, timestamp: 1700000000000 + i,
  action: 'create', success: true, requires_review: false });

test('audit query is bounded, encoded and never carries bearer data', () => {
  const path = auditSearchPath(40, { action: 'create', success: false, userId: ' user+one@example.com ' });
  const url = new URL('https://clever.invalid' + path);
  assert.equal(url.pathname, '/audit');
  assert.equal(url.searchParams.get('limit'), String(AUDIT_PAGE_SIZE + 1));
  assert.equal(url.searchParams.get('offset'), '40');
  assert.equal(url.searchParams.get('action'), 'create');
  assert.equal(url.searchParams.get('success'), 'false');
  assert.equal(url.searchParams.get('user_id'), 'user+one@example.com');
  assert.equal(auditSearchPath(0), '/audit?limit=21&offset=0');
  for (const offset of [-1, 100001, 2.5, NaN]) {
    assert.throws(() => auditSearchPath(offset), RangeError);
  }
  assert.throws(() => auditSearchPath(0, { action: 'unsafe' }), RangeError);
});

test('audit pagination uses one extra record rather than count as total', () => {
  const first = readAuditPage({ items: Array.from({ length: 21 }, (_, i) => row(i)), count: 21 });
  assert.equal(first.rows.length, 20);
  assert.equal(first.hasNext, true);
  const last = readAuditPage({ items: [row(22)], count: 100000 });
  assert.equal(last.rows.length, 1);
  assert.equal(last.hasNext, false);
  assert.deepEqual(readAuditPage({ items: [], count: 0 }), { rows: [], hasNext: false });
});

test('malformed or cross-shaped audit data fail closed', () => {
  const invalid = [null, [], {}, { items: 'bad' }, { items: [null] },
    { items: [{ id: '1', timestamp: 'yesterday', action: 'delete', success: true, requires_review: false }] },
    { items: [{ ...row(1), success: 'true' }] },
    { items: Array.from({ length: 22 }, (_, i) => row(i)) }];
  for (const x of invalid) assert.throws(() => readAuditPage(x), TypeError);
});
