import test from 'node:test';
import assert from 'node:assert/strict';
import { grantPlatformViewer } from '../src/user-role-data.ts';
import { readActiveSessions } from '../src/session-data.ts';
const valid = {sessions:[], count:0};
test('ordinary additive grant is issued only after a session-only check', async () => {
  const calls = [];
  const api = async (path, init) => { calls.push([path, init]); return path === '/auth/sessions' ? valid : {}; };
  await grantPlatformViewer(api, 'user/1', new AbortController().signal, readActiveSessions);
  assert.equal(calls[0][0], '/auth/sessions');
  assert.equal(calls[1][0], '/users/user%2F1/roles');
  assert.deepEqual(JSON.parse(calls[1][1].body), {role:'platform_viewer', scope:'global'});
});
test('non-session denial, malformed session response, or cancellation sends no role write', async () => {
  for (const value of [null, {}, {sessions:[],count:1}]) {
    const calls = [];
    await assert.rejects(grantPlatformViewer(async path => { calls.push(path); return value; }, 'u', new AbortController().signal, readActiveSessions));
    assert.deepEqual(calls, ['/auth/sessions']);
  }
  const calls = [];
  await assert.rejects(grantPlatformViewer(async path => { calls.push(path); throw new Error('401'); }, 'u', new AbortController().signal, readActiveSessions));
  assert.deepEqual(calls, ['/auth/sessions']);
  const abort = new AbortController();
  await assert.rejects(grantPlatformViewer(async () => { abort.abort(); return valid; }, 'u', abort.signal, readActiveSessions), {name:'AbortError'});
});
