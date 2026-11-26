import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequestScope } from '../src/request-scope.ts';

test('identity change aborts pending calls and forbids stale write follow-up requests', async () => {
  let finish;
  const calls = [];
  const old = createRequestScope((path, init) => {
    calls.push({ path, signal: init.signal });
    return new Promise(resolve => { finish = resolve; });
  });
  let state = 'new identity';
  const pending = (async () => {
    try {
      await old.request('/write', { method: 'POST' });
      await old.request('/refresh');
      state = 'old identity';
    } catch (e) { assert.equal(e.name, 'AbortError'); }
    finally { if (old.isActive()) state = 'stale cleanup'; }
  })();
  old.dispose();
  assert.equal(calls[0].signal.aborted, true);
  finish({ ok: true });
  await pending;
  assert.equal(state, 'new identity');
  assert.equal(calls.length, 1);
  await assert.rejects(old.request('/after-disposal'), { name: 'AbortError' });
});
