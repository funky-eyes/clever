import { test } from 'node:test';
import { strict as assert } from 'node:assert';
import { readCallerToken, readTokens, tokenPayload } from '../src/token-data.ts';
import { createTokenAccessGuard, createTokenIssueGuard, isTokenAccessDenied, shouldHandleTokenListFailure, tokenIssueGuard } from '../src/token-issue-guard.ts';

test('token requests explicitly restrict empty team scope and reject empty permissions', () => {
  assert.deepEqual(tokenPayload({ name: 'x', permissions: ' tools.read, servers.use ', validity: 30, validityUnit: 'days' }), { name: 'x', permissions: ['tools.read', 'servers.use'], teams: [], expires_in_seconds: 2592000 });
  assert.deepEqual(tokenPayload({ name: 'x', permissions: 'a', teams: 'red, blue', validity: 1, validityUnit: 'minutes' }).teams, ['red', 'blue']);
  assert.throws(() => tokenPayload({ name: 'x', permissions: ' , ', validity: 1, validityUnit: 'days' }));
});

test('validity accepts minute precision and long durations without rounding unsafe numbers', () => {
  const fields = { name: 'x', permissions: 'tools.read', validity: 1, validityUnit: 'minutes' };
  assert.equal(tokenPayload(fields).expires_in_seconds, 60);
  assert.equal(tokenPayload({ ...fields, validity: 2, validityUnit: 'hours' }).expires_in_seconds, 7200);
  assert.equal(tokenPayload({ ...fields, validity: 5000, validityUnit: 'days' }).expires_in_seconds, 432000000);
  assert.equal(tokenPayload({ ...fields, validity: 2, validityUnit: 'years' }).expires_in_seconds, 63072000);
  for (const validity of [0, -1, 1.5, Number.MAX_SAFE_INTEGER, Infinity, NaN]) assert.throws(() => tokenPayload({ ...fields, validity }));
  assert.throws(() => tokenPayload({ ...fields, validityUnit: 'invalid' }));
});

test('token listings reject malformed permission and team scopes', () => {
  const row = { id: 'id', name: 'name', subject: 'user', permissions: ['tools.read'], teams: null, expires_at: 1, is_active: true, is_revoked: false };
  assert.deepEqual(readTokens({ tokens: [row] }), [row]);
  assert.throws(() => readTokens({ tokens: [{ ...row, teams: [1] }] }));
  assert.throws(() => readTokens({ tokens: [{ ...row, permissions: 'tools.read' }] }));
});

test('uncertain issuance blocks retries until a later list is successfully parsed', () => {
  const guard = createTokenIssueGuard();
  const first = guard.begin();
  assert.notEqual(first, null);
  assert.equal(guard.begin(), null);
  guard.listLoaded(); // An old list that finishes while issuance is pending cannot unlock it.
  assert.equal(guard.blocked(), true);
  guard.unknown(first);
  assert.equal(guard.needsReview(), true);
  guard.reviewed();
  assert.equal(guard.needsReview(), true);
  assert.equal(guard.begin(), null);
  assert.throws(() => readTokens({ tokens: 'invalid' }));
  assert.equal(guard.blocked(), true);
  readTokens({ tokens: [] });
  guard.listLoaded();
  assert.equal(guard.needsReview(), true);
  guard.reviewed();
  assert.equal(guard.needsReview(), false);
  const second = guard.begin();
  assert.notEqual(second, null);
  guard.unknown(first); // A late completion from the aborted request cannot affect the new issue.
  assert.equal(guard.blocked(), true);
  guard.success(second);
  assert.equal(guard.blocked(), false);
});

test('aborted issuance remains blocked across navigation but not a different login', () => {
  const api = async () => null;
  const otherApi = async () => null;
  const guard = tokenIssueGuard(api);
  const issue = guard.begin();
  assert.notEqual(issue, null);
  guard.unknown(issue);
  assert.equal(tokenIssueGuard(api).blocked(), true);
  assert.equal(tokenIssueGuard(otherApi).blocked(), false);
  tokenIssueGuard(api).listLoaded();
  assert.equal(tokenIssueGuard(api).blocked(), false);
});

test('authorization denial invalidates older reads and only a fresh list restores controls', () => {
  assert.equal(isTokenAccessDenied(401), true);
  assert.equal(isTokenAccessDenied(403), true);
  assert.equal(isTokenAccessDenied(400), false);
  assert.equal(isTokenAccessDenied(500), false);
  assert.equal(shouldHandleTokenListFailure(false, 401), true);
  assert.equal(shouldHandleTokenListFailure(false, 403), true);
  assert.equal(shouldHandleTokenListFailure(false, 500), false);
  assert.equal(shouldHandleTokenListFailure(true, 500), true);
  const guard = createTokenAccessGuard();
  assert.equal(guard.canManage(), false);
  const initial = guard.startRead();
  assert.equal(guard.loaded(initial), true);
  assert.equal(guard.canManage(), true);
  const stale = guard.startRead();
  guard.deny();
  assert.equal(guard.canManage(), false);
  assert.equal(guard.loaded(stale), false);
  assert.equal(guard.canManage(), false);
  const fresh = guard.startRead();
  assert.equal(guard.loaded(fresh), true);
  assert.equal(guard.canManage(), true);
});

test('caller token editor accepts only its authoritative version and scope', () => {
  const detail = {
    id: 'id', name: 'caller', subject: 'owner', permissions: ['llm.invoke'], teams: ['team'],
    expires_at: 1, is_active: false, is_revoked: false, suspended: true, version: 3,
    allowed_model_ids: ['chat'],
  };
  assert.deepEqual(readCallerToken(detail, 'id', 'team'), {
    token: detail, ids: ['chat'], version: 3, suspended: true,
  });
  assert.throws(() => readCallerToken(detail, 'different', 'team'));
  assert.throws(() => readCallerToken(detail, 'id', null));
  assert.throws(() => readCallerToken({ ...detail, version: '3' }, 'id', 'team'));
  assert.throws(() => readCallerToken({ ...detail, allowed_model_ids: ['chat', 'chat'] }, 'id', 'team'));
});
