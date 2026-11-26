import test from 'node:test';
import assert from 'node:assert/strict';
import { auditExportPath, readAuditExportPage, readRawAuditExport } from '../src/audit-export-data.ts';

const row = (id, timestamp) => ({ id, timestamp, content_sha256: 'a'.repeat(64), action: 'read', context: { source: 'fixture' } });
const first = { schema: 'clever.audit.export.v1', order: 'timestamp_asc_id_asc', snapshot_to: 100,
  items: [row('first', 50), row('second', 60)], count: 2, limit: 250, has_more: true,
  next_cursor: { to: 100, after_timestamp: 60, after_id: 'second' } };
const last = { ...first, items: [row('third', 70)], count: 1, has_more: false, next_cursor: null };

test('export preserves filters, snapshot and cursor across separately downloadable pages', () => {
  const filters = { action: 'create', success: false, userId: ' user+id ' };
  const path = new URL('https://clever.invalid' + auditExportPath(filters, first.next_cursor));
  assert.equal(path.pathname, '/audit/export');
  assert.equal(path.searchParams.get('limit'), '250');
  assert.equal(path.searchParams.get('action'), 'create');
  assert.equal(path.searchParams.get('success'), 'false');
  assert.equal(path.searchParams.get('user_id'), 'user+id');
  assert.equal(path.searchParams.get('to'), '100');
  assert.equal(path.searchParams.get('after_timestamp'), '60');
  assert.equal(path.searchParams.get('after_id'), 'second');
  assert.deepEqual(readAuditExportPage(first), first);
  assert.deepEqual(readAuditExportPage(last, first.next_cursor), last);
  assert.throws(() => auditExportPath({}, { ...first.next_cursor, after_timestamp: 101 }), TypeError);
});

test('malformed, repeated or cross-snapshot pages cannot advance or be downloaded', () => {
  const bad = [null, {}, { ...first, schema: 'other' }, { ...first, count: 5 },
    { ...first, items: [row('x', 101)] }, { ...first, items: [{ ...row('x', 50), content_sha256: 'bad' }] },
    { ...first, next_cursor: { ...first.next_cursor, after_id: 'wrong' } },
    { ...first, next_cursor: { ...first.next_cursor, to: 99 } },
    { ...last, next_cursor: first.next_cursor },
    { ...first, items: [], count: 0 }, { ...first, items: [row('a', 60), row('b', 50)] }];
  for (const value of bad) assert.throws(() => readAuditExportPage(value), TypeError);
  assert.throws(() => readAuditExportPage({ ...last, snapshot_to: 101 }, first.next_cursor), TypeError);
  assert.throws(() => readAuditExportPage({ ...last, items: [row('second', 60)] }, first.next_cursor), TypeError);
});

test('download preserves the original text including integers beyond JavaScript precision', () => {
  const original = JSON.stringify(last).replace('"source":"fixture"', '"source":9223372036854775807');
  assert.equal(readRawAuditExport(original, first.next_cursor).raw, original);
  assert.throws(() => readRawAuditExport(JSON.parse(original)), TypeError);
  assert.throws(() => readRawAuditExport('{'), SyntaxError);
});
