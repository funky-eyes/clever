import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createToolInvokeGuard } from '../src/tool-invoke-guard.ts';
import { executeTool, ToolOutcomeUnknownError, toolRequest } from '../src/tool-invoke-data.ts';
const memory = () => { const data = new Map(); return { getItem: k => data.get(k) ?? null, setItem: (k, v) => data.set(k, v), removeItem: k => data.delete(k) }; };

test('pending and lost requests survive remount or reload until explicit review', () => {
  const store = memory();
  const guard = createToolInvokeGuard(store);
  const ticket = guard.begin(); assert.notEqual(ticket, null);
  const reopened = createToolInvokeGuard(store);
  assert.equal(reopened.needsReview(), true);
  assert.equal(reopened.begin(), null);
  guard.unknown(ticket); guard.succeeded(ticket);
  assert.equal(guard.needsReview(), true);
  assert.equal(reopened.acknowledge(), true);
  assert.notEqual(reopened.begin(), null);
});

test('unavailable or failing storage refuses dispatch', () => {
  const none = createToolInvokeGuard(null);
  assert.equal(none.begin(), null); assert.equal(none.storageAvailable(), false);
  const fail = createToolInvokeGuard({ getItem: () => null, setItem: () => { throw Error(); }, removeItem: () => {} });
  assert.equal(fail.begin(), null); assert.equal(fail.storageAvailable(), false);
});

test('only post-dispatch errors are unknown; bad input causes no API call', async () => {
  const signal = new AbortController().signal;
  let calls = 0;
  const api = async () => { calls++; throw new Error('network loss'); };
  assert.throws(() => toolRequest('x', { type: 'object' }, '[]', 'id'), /invalid_arguments/);
  assert.equal(calls, 0);
  await assert.rejects(executeTool(api, 'x', { type: 'object' }, '{}', 'id', signal), ToolOutcomeUnknownError);
  assert.equal(calls, 1);
});

test('component marks interruption and non-success result unknown', () => {
  const page = readFileSync(new URL('../src/pages/ToolInvoke.tsx', import.meta.url), 'utf8');
  assert.match(page, /toolInvokeGuard\.unknown\(pending\.current\)/);
  assert.match(page, /parsed\.status === 'success'/);
  assert.match(page, /toolInvokeGuard\.unknown\(ticket\)/);
  assert.match(page, /toolInvokeGuard\.acknowledge\(\)/);
  assert.match(page, /disabled=\{outcomeUnknown \|\| storageUnavailable\}/);
});
