import test from 'node:test';
import assert from 'node:assert/strict';
import {
  addTeamMemberPayload, newUserPayload, readTeamMembers, readTeams, readUsers,
} from '../src/identity-data.ts';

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

test('team capability, membership response isolation, and safe role assignments', () => {
  const scoped = { ...team, can_manage_members: true };
  assert.deepEqual(readTeams({ teams: [scoped], total: 1 }), [scoped]);
  assert.deepEqual(readTeams({ teams: [team], total: 1 }), [team]);
  assert.throws(() => readTeams({
    teams: [{ ...team, can_manage_members: 'true' }], total: 1,
  }), TypeError);

  const member = { team_id: team.id, user_id: 'u-1', username: 'alice',
    email: 'alice@example.com', role: 'viewer', joined_at: 1700000000000 };
  assert.deepEqual(readTeamMembers([member], team.id), [member]);
  assert.deepEqual(readTeamMembers([], team.id), []);
  for (const malformed of [
    null, {}, { members: [member], total: 1 },
    [{ ...member, team_id: 'other-team' }],
    [{ ...member, role: '' }],
    [{ ...member, joined_at: '1700000000000' }],
    [{ ...member, user_id: null }],
  ]) assert.throws(() => readTeamMembers(malformed, team.id), TypeError);

  assert.deepEqual(addTeamMemberPayload({ identifier: ' alice@example.com ', role: 'viewer' }),
    { identifier: 'alice@example.com', role: 'viewer' });
  assert.throws(() => addTeamMemberPayload({ identifier: 'bob', role: 'team_admin' }), TypeError);
  assert.throws(() => addTeamMemberPayload({ identifier: '  ', role: 'developer' }), TypeError);
});
