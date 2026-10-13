import test from 'node:test';
import assert from 'node:assert/strict';
import { readActiveSessions, shortSessionId } from '../src/session-data.ts';

const current = { session_id: '7fa9ab09-9486-41d5-9d45-5c90234c1234',
  issued_at: 1710000000, expires_at: 1710003600, current: true };
const other = { session_id: '93829900-3482-4ad4-b9ae-900342174222',
  issued_at: 1710000100, expires_at: 1710007200, current: false };

test('active sessions accept exact AuthApi envelopes without bearer tokens', () => {
  assert.deepEqual(readActiveSessions({ sessions: [current, other], count: 2 }), [current, other]);
  assert.deepEqual(readActiveSessions({ sessions: [], count: 0 }), []);
  assert.equal(shortSessionId(current.session_id), '7fa9ab09…1234');
  assert.equal(shortSessionId('short'), '••••');
});

test('session parsing rejects malformed, repeated or credential-bearing data', () => {
  for (const response of [
    null, [], {},
    { sessions: {}, count: 0 }, { sessions: [], count: -1 },
    { sessions: [current], count: 2 }, { sessions: [], count: '0' },
    { sessions: [current, current], count: 2 },
    { sessions: [{ ...current, session_id: null }], count: 1 },
    { sessions: [{ ...current, current: 'true' }], count: 1 },
    { sessions: [{ ...current, issued_at: 1710000000.2 }], count: 1 },
    { sessions: [{ ...current, expires_at: 1709990000 }], count: 1 },
    { sessions: [{ ...current, issued_at: Number.NaN }], count: 1 },
    { sessions: [{ ...current, expires_at: '1710003600' }], count: 1 },
    { sessions: Array(101).fill(current), count: 101 },
  ]) assert.throws(() => readActiveSessions(response), TypeError);
});
