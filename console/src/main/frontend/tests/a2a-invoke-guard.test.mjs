import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createA2AInvokeGuard, displayA2AInvocation, isA2AInvocationSuccess } from '../src/a2a-invoke-guard.ts';
const storage = () => { const values = new Map(); return { getItem: k => values.get(k) ?? null, setItem: (k, v) => values.set(k, v), removeItem: k => values.delete(k) }; };

test('unknown invocation blocks all later calls until explicit review', () => {
  const guard = createA2AInvokeGuard(storage());
  const ticket = guard.begin();
  assert.notEqual(ticket, null);
  assert.equal(guard.begin(), null);
  guard.unknown(ticket);
  assert.equal(guard.needsReview(), true);
  assert.equal(guard.begin(), null);
  assert.equal(guard.acknowledge(), true);
  assert.notEqual(guard.begin(), null);
});

test('a late success from an aborted call cannot clear a newer uncertainty', () => {
  const guard = createA2AInvokeGuard(storage());
  const first = guard.begin();
  guard.unknown(first);
  guard.succeeded(first);
  assert.equal(guard.needsReview(), true);
  guard.acknowledge();
  const second = guard.begin();
  guard.unknown(first);
  assert.equal(guard.blocked(), true);
  guard.succeeded(second);
  assert.equal(guard.blocked(), false);
});

test('only a visible response is considered confirmed', () => {
  assert.equal(displayA2AInvocation({ result: 'ok' }), '{\n  "result": "ok"\n}');
  assert.equal(displayA2AInvocation('agent response'), 'agent response');
  for (const value of [undefined, null, '', '  ', true, 1]) assert.throws(() => displayA2AInvocation(value));
  const circular = {}; circular.self = circular;
  assert.throws(() => displayA2AInvocation(circular));
});

test('page ties dispatch, interruption and explicit review to shared guard', () => {
  const page = readFileSync(new URL('../src/pages/A2APage.tsx', import.meta.url), 'utf8');
  assert.match(page, /a2aInvokeGuard\.begin\(\)/);
  assert.match(page, /a2aInvokeGuard\.unknown\(pendingInvoke\.current\)/);
  assert.match(page, /a2aInvokeGuard\.unknown\(ticket\)/);
  assert.match(page, /a2aInvokeGuard\.acknowledge\(\)/);
  assert.match(page, /disabled=\{invokeUnknown \|\| invokeStorageUnavailable\}/);
});


test('reload retains only boolean pending marker and storage errors block dispatch', () => {
  const store = storage();
  const first = createA2AInvokeGuard(store);
  assert.notEqual(first.begin(), null);
  const reloaded = createA2AInvokeGuard(store);
  assert.equal(reloaded.needsReview(), true);
  assert.equal(reloaded.begin(), null);
  assert.equal(reloaded.acknowledge(), true);
  assert.notEqual(reloaded.begin(), null);
  const denied = createA2AInvokeGuard(null);
  assert.equal(denied.storageAvailable(), false);
  assert.equal(denied.begin(), null);
  const broken = createA2AInvokeGuard({ getItem: () => null, setItem: () => { throw new Error(); }, removeItem: () => {} });
  assert.equal(broken.begin(), null);
  assert.equal(broken.storageAvailable(), false);
});


test('only a plausible JSON-RPC result envelope unlocks, without claiming ID correlation', () => {
  assert.equal(isA2AInvocationSuccess({jsonrpc:'2.0', id:'generated', result:null}), true);
  for (const value of ['not JSON', null, [], {jsonrpc:'2.0', id:'generated', error:{code:-1,message:'error'}}, {jsonrpc:'2.0', id:'generated', result:{}, error:{}}, {jsonrpc:'2.0', result:{}}, {jsonrpc:'1.0', id:'generated', result:{}}, {jsonrpc:'2.0', id:42, result:{}}])
    assert.equal(isA2AInvocationSuccess(value), false);
  const page = readFileSync(new URL('../src/pages/A2APage.tsx', import.meta.url), 'utf8');
  assert.match(page, /if \(isA2AInvocationSuccess\(result\)\) a2aInvokeGuard\.succeeded\(ticket\)/);
  assert.match(page, /else a2aInvokeGuard\.unknown\(ticket\)/);
});
