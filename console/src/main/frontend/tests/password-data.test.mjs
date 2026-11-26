import test from 'node:test';
import assert from 'node:assert/strict';
import { consumeResetToken } from '../src/password-data.ts';

test('a valid mail link is consumed into memory and removed from browser history', () => {
  const token = 'A'.repeat(43);
  const calls = [];
  assert.equal(consumeResetToken({ pathname: '/console/reset-password/' + token }, { replaceState: (...args) => calls.push(args) }), token);
  assert.deepEqual(calls, [[null, '', '/console/']]);
});
test('other paths and invalid tokens never enter the reset flow', () => {
  const history = { replaceState: () => { throw Error('unexpected'); } };
  for (const pathname of ['/console/', '/console/reset-password/../../x', '/console/reset-password/short', '/console/reset-password/' + 'A'.repeat(44)]) {
    assert.equal(consumeResetToken({ pathname }, history), null);
  }
});
