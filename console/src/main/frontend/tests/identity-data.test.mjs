import test from 'node:test';
import assert from 'node:assert/strict';
import { newUserPayload, readTeams, readUsers } from '../src/identity-data.ts';

const user = { id: 'u-1', username: 'alice', enabled: true, is_admin: false,
  created_at: 1700000000000, email: null };
const team = { id: 't-1', name: 'operators', member_count: 2, created_at: 1700000000000 };

test('list parser matches IdentityAdminApi and refuses malformed responses', () => {
  assert.deepEqual(readUsers({ users: [user], total: 1 }), [user]);
  assert.deepEqual(readTeams({ teams: [team], total: 1 }), [team]);
  assert.deepEqual(readTeams({ teams: [], total: 0 }), []);
  for (const invalid of [
    null, [], {}, { users: [], total: 1 },
    { users: [user], total: 20 },
    { users: [{ ...user, is_admin: 'true' }], total: 1 },
    { users: [{ ...user, created_at: NaN }], total: 1 },
  ]) assert.throws(() => readUsers(invalid), TypeError);
  for (const invalid of [
    undefined, { teams: [], total: '0' },
    { teams: [{ ...team, member_count: -1 }], total: 1 },
    { teams: [{ ...team, name: '' }], total: 1 },
  ]) assert.throws(() => readTeams(invalid), TypeError);
});

test('new users are never implicitly granted platform administrator privileges', () => {
  const payload = newUserPayload({
    username: ' alice ', email: ' alice@example.com ',
    display_name: ' Alice ', password: 'correct horse battery staple',
    is_admin: true,
  });
  assert.equal(payload.is_admin, false);
  assert.equal(payload.username, 'alice');
  assert.equal(payload.email, 'alice@example.com');
  assert.equal(payload.display_name, 'Alice');
  assert.equal(payload.password, 'correct horse battery staple');
  assert.deepEqual(newUserPayload({ username: 'bob', password: 'opaque' }),
    { username: 'bob', password: 'opaque', is_admin: false });
});
