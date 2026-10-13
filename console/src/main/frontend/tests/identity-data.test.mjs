import test from 'node:test';
import assert from 'node:assert/strict';
import {
  addTeamMemberPayload, newUserPayload, pendingExternalPayload, replaceTeamMemberRolePayload,
  transferTeamAdminPayload,
  readPendingExternalMembers, readTeamMembers, readTeams, readUsers, reconcileSelectedTeam,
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

test('OIDC pending member parser rejects cross-team and ambiguous identity representations', () => {
  const subject = { id: 'pending-1', team_id: team.id, issuer: 'https://idp.example.com/realms/acme',
    match_type: 'subject', subject: 'User/Opaque-Sub', role: 'viewer', created_at: 1700000000000 };
  const email = { id: 'pending-2', team_id: team.id, issuer: 'https://idp.example.com/realms/acme',
    match_type: 'verified_email', verified_email: 'person@example.com',
    role: 'developer', created_at: 1700000000000 };
  assert.deepEqual(readPendingExternalMembers({ external_members: [subject, email], total: 2 }, team.id),
    [subject, email]);
  assert.deepEqual(readPendingExternalMembers({ external_members: [], total: 0 }, team.id), []);
  for (const row of [
    { ...subject, team_id: 'other-team' },
    { ...subject, match_type: 'verified_email' },
    { ...subject, verified_email: 'person@example.com' },
    { ...email, subject: 'forged' },
    { ...email, created_at: '1700000000000' },
    { ...email, issuer: null },
  ]) assert.throws(() => readPendingExternalMembers({ external_members: [row], total: 1 }, team.id),
    TypeError);
  for (const response of [null, [], { external_members: [], total: 1 },
    { external_members: {}, total: 0 }, { external_members: [subject], total: '1' }]) {
    assert.throws(() => readPendingExternalMembers(response, team.id), TypeError);
  }
});

test('pending OIDC invitations require HTTPS issuer, exactly one match rule and safe role', () => {
  const issuer = 'https://idp.example.com/realms/acme';
  assert.deepEqual(pendingExternalPayload({
    issuer: ' ' + issuer + ' ', match_type: 'subject', identifier: 'Opaque Sub/123 ', role: 'viewer',
  }), { issuer, subject: 'Opaque Sub/123 ', role: 'viewer' });
  assert.deepEqual(pendingExternalPayload({
    issuer, match_type: 'verified_email', identifier: ' PERSON@EXAMPLE.COM ', role: 'developer',
  }), { issuer, verified_email: 'person@example.com', role: 'developer' });
  for (const invalid of [
    { issuer: 'http://idp.example.com', match_type: 'subject', identifier: 'sub', role: 'viewer' },
    { issuer: 'https://user@idp.example.com', match_type: 'subject', identifier: 'sub', role: 'viewer' },
    { issuer: issuer + '?x=1', match_type: 'subject', identifier: 'sub', role: 'viewer' },
    { issuer, match_type: 'subject', identifier: ' ', role: 'viewer' },
    { issuer, match_type: 'verified_email', identifier: 'not-an-email', role: 'viewer' },
    { issuer, match_type: 'subject', identifier: 'sub', role: 'team_admin' },
    { issuer, match_type: 'unknown', identifier: 'sub', role: 'viewer' },
  ]) assert.throws(() => pendingExternalPayload(invalid), TypeError);
});

test('atomic role replacement uses expected role and rejects privileged or malformed grants', () => {
  assert.deepEqual(replaceTeamMemberRolePayload({ expected_role: 'developer', role: 'viewer' }),
    { expected_role: 'developer', role: 'viewer' });
  assert.deepEqual(replaceTeamMemberRolePayload({ expected_role: 'viewer', role: 'developer' }),
    { expected_role: 'viewer', role: 'developer' });
  for (const invalid of [
    { expected_role: 'team_admin', role: 'viewer' },
    { expected_role: 'developer', role: 'team_admin' },
    { expected_role: 'viewer', role: 'platform_admin' },
    { expected_role: '', role: 'viewer' },
    { expected_role: 'developer', role: null },
    { expected_role: undefined, role: 'developer' },
  ]) assert.throws(() => replaceTeamMemberRolePayload(invalid), TypeError);
});

test('selected-team reconciliation uses fresh authoritative capabilities and closes hidden teams', () => {
  const previouslyGranted = { ...team, can_manage_members: true };
  const nowReadOnly = { ...team, can_manage_members: false };
  assert.deepEqual(reconcileSelectedTeam(previouslyGranted, [nowReadOnly]), nowReadOnly);
  assert.equal(reconcileSelectedTeam(previouslyGranted, []), null);
  assert.equal(reconcileSelectedTeam(previouslyGranted, [{ ...team, id: 'another' }]), null);
  assert.equal(reconcileSelectedTeam(null, [previouslyGranted]), null);
  assert.deepEqual(reconcileSelectedTeam(nowReadOnly, [previouslyGranted]), previouslyGranted);
});

test('per-member administrator transfer capability is typed and never inferred from role alone', () => {
  const admin = { team_id: team.id, user_id: 'u-admin', username: 'owner',
    role: 'team_admin', joined_at: 1700000000000, can_transfer_admin: true };
  const readonly = { ...admin, can_transfer_admin: false };
  assert.deepEqual(readTeamMembers([admin], team.id), [admin]);
  assert.deepEqual(readTeamMembers([readonly], team.id), [readonly]);
  assert.deepEqual(readTeamMembers([{ ...admin, can_transfer_admin: undefined }], team.id),
    [{ ...admin, can_transfer_admin: undefined }]);
  for (const invalid of [
    { ...admin, can_transfer_admin: 'true' },
    { ...admin, can_transfer_admin: 1 },
    { ...admin, team_id: 'another-team' },
  ]) assert.throws(() => readTeamMembers([invalid], team.id), TypeError);
});

test('administrator handoff payload requires two distinct immutable user identifiers', () => {
  assert.deepEqual(transferTeamAdminPayload({
    from_user_id: ' owner-id ', to_user_id: 'successor-id ',
  }), { from_user_id: 'owner-id', to_user_id: 'successor-id' });
  for (const invalid of [
    { from_user_id: '', to_user_id: 'next' },
    { from_user_id: 'owner', to_user_id: 'owner' },
    { from_user_id: 'owner', to_user_id: ' ' },
    { from_user_id: 'x'.repeat(257), to_user_id: 'target' },
    { from_user_id: 'source', to_user_id: 'y'.repeat(257) },
    { from_user_id: null, to_user_id: 'target' },
    { from_user_id: 'source', to_user_id: null },
  ]) assert.throws(() => transferTeamAdminPayload(invalid), TypeError);
});
