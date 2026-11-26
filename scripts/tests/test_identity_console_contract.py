"""Fail-closed identity console contract; no browser storage of secret fields."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]
FRONT = ROOT / "console/src/main/frontend"


def java_compact(text):
    # Spotless may wrap Java calls; ignore whitespace only outside literals.
    return re.sub(r'("(?:\\.|[^"\\])*"|\s+)', lambda match: match.group() if match.group().startswith('"') else '', text)


class IdentityConsoleContractTest(unittest.TestCase):
    def test_identity_routes_follow_backend_and_authorization(self):
        page = (FRONT / "src/pages/IdentityPage.tsx").read_text()
        api = (ROOT / "core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java").read_text()
        main = (FRONT / "src/main.tsx").read_text()
        parser = (FRONT / "src/identity-data.ts").read_text()
        self.assertIn(java_compact('router.get("/users", secure("users.read", this::listUsers))'), java_compact(api))
        self.assertIn(java_compact('router.get("/teams", secure("teams.read", this::listTeams))'), java_compact(api))
        self.assertIn(java_compact('router.post("/users", secure("users.create"'), java_compact(api))
        self.assertIn(java_compact('router.post("/teams", secure("teams.create"'), java_compact(api))
        self.assertIn(java_compact('if (!request.principal().adminBypass())'), java_compact(api))
        self.assertIn(java_compact('hasTeamPermission(principal, "teams.read", team.id())'), java_compact(api))
        self.assertGreaterEqual(api.count('hasTeamPermission(request.principal(), "teams.read", teamId)'), 2)
        for path in ('/users', '/teams'):
            self.assertIn(f"api('{path}', {{ signal: controller.signal }})", page)
            self.assertIn(f"await api('{path}', {{", page)
        self.assertIn('controller.abort()', page)
        self.assertIn('if (controller.signal.aborted) return', page)
        self.assertIn('setUserReadable(false)', page)
        self.assertIn('setTeamReadable(false)', page)
        self.assertIn('readUsers(body)', page)
        self.assertIn('readTeams(body)', page)
        self.assertIn('readList(response,', parser)
        self.assertIn('is_admin: false,', parser)
        self.assertIn("setFieldValue('password', undefined)", page)
        self.assertIn('autoComplete="new-password"', page)
        self.assertNotIn('localStorage', page)
        self.assertNotIn('sessionStorage', page)
        self.assertNotRegex(page, r'<(input|button|form|select|table|textarea)\b')
        self.assertIn("import { IdentityPage }", main)
        self.assertIn("{ key: 'identity', label: t('navIdentity') }", main)
        self.assertIn("<IdentityPage api={api}", main)
        # Login, manual clear and current-session revocation reset navigation.
        self.assertEqual(3, main.count("setActiveSection('gateways')"))

    def test_team_membership_capability_isolation_and_safe_role_contract(self):
        api = (ROOT / "core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java").read_text()
        page = (FRONT / "src/pages/IdentityPage.tsx").read_text()
        modal = (FRONT / "src/pages/TeamMembersModal.tsx").read_text()
        parser = (FRONT / "src/identity-data.ts").read_text()
        self.assertIn(java_compact('visible.put("can_manage_members", hasTeamPermission(principal, "teams.manage_members", team.id()))'), java_compact(api))
        self.assertIn(java_compact('hasTeamPermission(request.principal(), "teams.manage_members", team.id())'), java_compact(api))
        self.assertIn(java_compact('router.get("/teams/{id}/members", secure("teams.read", this::listMembers))'), java_compact(api))
        self.assertIn(java_compact('router.post("/teams/{id}/members", secure("teams.manage_members"'), java_compact(api))
        self.assertIn(java_compact('router.delete("/teams/{id}/members/{user}", secure("teams.manage_members"'), java_compact(api))
        self.assertIn('team.can_manage_members === true && loaded', modal)
        self.assertIn('readTeamMembers(body, team.id)', modal)
        self.assertIn('encodeURIComponent(team.id)', modal)
        self.assertIn('encodeURIComponent(userId)', modal)
        self.assertIn("cache: 'no-store'", modal)
        self.assertIn('controller.abort()', modal)
        self.assertIn("selected.role === 'team_admin'", modal)
        self.assertIn('role: AssignableTeamRole', parser)
        self.assertIn("fields.role !== 'viewer' && fields.role !== 'developer'", parser)
        self.assertIn('response.length > 50_000', parser)
        self.assertIn('row.team_id === teamId', parser)
        self.assertIn('<TeamMembersModal key={selectedTeam.id} api={api}', page)
        self.assertNotIn('localStorage', modal)
        self.assertNotIn('sessionStorage', modal)

    def test_pending_external_oidc_requires_exact_team_and_verified_identity(self):
        panel = (FRONT / "src/pages/PendingExternalMembersPanel.tsx").read_text()
        modal = (FRONT / "src/pages/TeamMembersModal.tsx").read_text()
        parser = (FRONT / "src/identity-data.ts").read_text()
        api = (ROOT / "core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java").read_text()
        seed = (ROOT / "core/src/main/java/icu/funkye/clever/auth/PendingExternalMemberSeed.java").read_text()
        self.assertIn('readPendingExternalMembers(body, teamId)', panel)
        self.assertIn('pendingExternalPayload(values)', panel)
        self.assertIn('mayMutate = canManage && loaded', panel)
        self.assertIn('controller.abort()', panel)
        self.assertIn("cache: 'no-store'", panel)
        self.assertIn('encodeURIComponent(record.id)', panel)
        # Legacy elevated pending identities cannot be redeemed; removing them is the recovery path.
        self.assertIn('identityExternalLegacyAdminRemoveConfirm', panel)
        self.assertIn('onConfirm={() => remove(member)}', panel)
        self.assertNotIn("record.role === 'team_admin') return", panel)
        self.assertIn('PendingExternalMembersPanel', modal)
        self.assertIn('row.team_id !== teamId', parser)
        self.assertIn("fields.role !== 'viewer' && fields.role !== 'developer'", parser)
        self.assertIn("row.match_type === 'subject'", parser)
        self.assertIn('Exactly one of subject or verified_email is required', seed)
        self.assertIn(java_compact('router.get("/teams/{id}/external-members", secure("teams.read", this::listExternalMembers))'), java_compact(api))
        self.assertIn(java_compact('router.post("/teams/{id}/external-members",'), java_compact(api))
        self.assertIn(java_compact('router.delete("/teams/{id}/external-members/{pending}",'), java_compact(api))
        self.assertNotIn('localStorage', panel)
        self.assertNotIn('sessionStorage', panel)

    def test_atomic_team_role_replacement_requires_current_scope_and_avoids_additive_grants(self):
        api = (ROOT / "core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java").read_text()
        store = (ROOT / "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java").read_text()
        role_ui = (FRONT / "src/pages/TeamMembersModal.tsx").read_text()
        parser = (FRONT / "src/identity-data.ts").read_text()
        self.assertIn(java_compact('router.put("/teams/{id}/members/{user}/role"'), java_compact(api))
        self.assertIn(java_compact('hasTeamPermission(request.principal(), "teams.manage_members", teamId)'), java_compact(api))
        self.assertIn(java_compact('identities.replaceTeamMemberRole('), java_compact(api))
        self.assertIn(java_compact('lockMembership(connection, teamId, userId)'), java_compact(store))
        self.assertIn('Team role has changed; refresh before updating', store)
        self.assertIn('Elevated team roles require a separate privileged review', store)
        self.assertIn('DELETE FROM clever_user_role WHERE user_id=? AND scope_type=? AND scope_id=?', store)
        self.assertIn(java_compact('ensureRoleAssignment(connection, userId, nextRole, RoleCatalog.Scope.TEAM, teamId)'), java_compact(store))
        self.assertIn('replaceTeamMemberRolePayload(', role_ui)
        self.assertIn("method: 'PUT'", role_ui)
        self.assertIn("expected_role: roleTarget.role", role_ui)
        self.assertIn('member.role === \'viewer\' || member.role === \'developer\'', role_ui)
        self.assertIn("fields.expected_role !== 'viewer'", parser)
        self.assertIn("fields.role !== 'developer'", parser)
        self.assertNotIn('localStorage', role_ui)
        self.assertNotIn('sessionStorage', role_ui)

    def test_http_conflict_and_revoked_management_capability_reconcile_from_server(self):
        main = (FRONT / "src/main.tsx").read_text()
        page = (FRONT / "src/pages/IdentityPage.tsx").read_text()
        modal = (FRONT / "src/pages/TeamMembersModal.tsx").read_text()
        data = (FRONT / "src/identity-data.ts").read_text()
        error = (FRONT / "src/api-error.ts").read_text()
        self.assertIn('throw new ApiHttpError(response.status, detail,', main)
        self.assertIn("reason instanceof ApiHttpError && reason.status === status", error)
        self.assertIn('reconcileSelectedTeam(current, visibleTeams)', page)
        self.assertIn('setSelectedTeam(null)', page)
        self.assertIn('activeApi.current !== api', page)
        self.assertIn('setSelectedTeam(current => reconcileSelectedTeam(current, visibleTeams))', page)
        self.assertIn('visibleTeams.find(team => team.id === selected.id) ?? null', data)
        self.assertIn('isApiHttpErrorStatus(reason, 409)', modal)
        self.assertIn('isApiHttpErrorStatus(reason, 403)', modal)
        self.assertIn("setNotice('identityRoleConflict')", modal)
        self.assertIn("setNotice('identityRoleAccessChanged')", modal)
        self.assertIn('setPermissionInvalidated(true)', modal)
        self.assertIn('team.can_manage_members === true && loaded && !permissionInvalidated', modal)
        self.assertIn('setRoleTarget(null)', modal)
        self.assertIn('setRevision(value => value + 1)', modal)
        self.assertIn('onChanged()', modal)
        self.assertNotIn('localStorage', error)
        self.assertNotIn('sessionStorage', error)
        self.assertTrue((FRONT / "tests/api-error.test.mjs").is_file())

    def test_last_team_administrator_is_protected_with_interactive_handoff(self):
        api = (ROOT / "core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java").read_text()
        jdbc = (ROOT / "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java").read_text()
        interface = (ROOT / "core/src/main/java/icu/funkye/clever/auth/IdentityStore.java").read_text()
        modal = (FRONT / "src/pages/TeamMembersModal.tsx").read_text()
        data = (FRONT / "src/identity-data.ts").read_text()
        self.assertIn(java_compact('router.post("/teams/{id}/admin-transfer"'), java_compact(api))
        self.assertIn(java_compact('principal.managementSession()'), java_compact(api))
        self.assertIn(java_compact('fromUserId.equals(principal.subject())'), java_compact(api))
        self.assertIn(java_compact('can_transfer_admin'), java_compact(api))
        self.assertIn(java_compact('identities.removeTeamMemberPreservingAdmin'), java_compact(api))
        self.assertIn(java_compact('identities.transferTeamAdministrator'), java_compact(api))
        self.assertIn(java_compact('lockTeamForAdminMutation(connection, teamId)'), java_compact(jdbc))
        self.assertIn(java_compact('teamAdminCount(connection, teamId) <= 1'), java_compact(jdbc))
        self.assertIn('Cannot remove the last team administrator', jdbc)
        self.assertIn(java_compact('ensureRoleAssignment(connection, toUserId, "team_admin"'), java_compact(jdbc))
        self.assertIn('removeTeamMemberPreservingAdmin(', interface)
        self.assertIn('transferTeamAdministrator(', interface)
        self.assertIn('member.can_transfer_admin === true', modal)
        self.assertIn('transferTeamAdminPayload({', modal)
        self.assertIn("method: 'POST'", modal)
        self.assertIn('admin-transfer', modal)
        self.assertIn('optionalBoolean(row.can_transfer_admin)', data)
        self.assertIn('fromId === toId', data)
        self.assertIn('selected.role === \'team_admin\'', modal)
        self.assertNotIn('localStorage', modal)
        self.assertNotIn('sessionStorage', modal)

    def test_privileged_role_routes_require_reviewed_interactive_grants(self):
        api = (ROOT / "core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java").read_text()
        store = (ROOT / "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java").read_text()
        pending = (FRONT / "src/pages/PendingExternalMembersPanel.tsx").read_text()
        self.assertIn(java_compact('seeds.stream().anyMatch(seed -> !ordinaryTeamRole(seed.role()))'), java_compact(api))
        self.assertIn(java_compact('members.stream().anyMatch(seed -> !ordinaryTeamRole(seed.role()))'), java_compact(api))
        self.assertIn(java_compact('if (!ordinaryTeamRole(seed.role()))'), java_compact(api))
        self.assertIn(java_compact('privilegedRole(seed.role()) && !request.principal().managementSession()'), java_compact(api))
        self.assertIn(java_compact('assignments.stream().anyMatch(seed -> privilegedRole(seed.role()))'), java_compact(api))
        self.assertIn(java_compact('createAdmin ||'), java_compact(api))
        self.assertIn(java_compact('"platform_admin".equals(role) || "team_admin".equals(role)'), java_compact(api))
        self.assertIn('Privileged pending OIDC membership requires interactive approval', store)
        self.assertIn(java_compact('pending.stream().anyMatch(member -> !"viewer".equals(member.role())'), java_compact(store))
        self.assertIn('identityExternalLegacyAdminRemoveConfirm', pending)
        self.assertNotIn("member.role !== 'team_admin' ? (", pending)

    def test_complete_bilingual_strings_and_node_data_contract(self):
        locale = (FRONT / "src/i18n.ts").read_text()
        package = (FRONT / "package.json").read_text()
        for key in ('navIdentity', 'identityTitle', 'identityDescription', 'identityUsers',
                    'identityTeams', 'identityUsersRestricted', 'identityCreateUser',
                    'identityCreateTeam', 'identityNoAdminGrant', 'identityEmailInvalid',
                    'identityInitialPassword', 'identityUserCreated', 'identityTeamCreated',
                    'identityViewMembers', 'identityMemberList', 'identityMemberRole',
                    'identityAddMember', 'identityRemoveMember', 'identityMembersReadOnly',
                    'identityChangeRole', 'identitySaveRole', 'identityRoleUpdated',
                    'identityTransferAdmin', 'identityTransferTarget', 'identityTransferAdminWarning',
                    'identityNoSuccessor', 'identityAdminTransferred',
                    'identityRoleConflict', 'identityRoleAccessChanged',
                    'identityRoleReplaceWarning',
                    'identityExternalTitle', 'identityExternalIssuer', 'identityExternalSubject',
                    'identityExternalVerifiedEmail', 'identityExternalAdd', 'identityExternalHint',
                    'identityExternalLegacyAdminRemoveConfirm'):
            with self.subTest(key=key):
                self.assertEqual(2, len(re.findall(r'^\s*' + key + r':', locale, re.M)))
        self.assertIn('node --test tests/*.test.mjs', package)
        self.assertTrue((FRONT / "tests/identity-data.test.mjs").is_file())
        self.assertEqual('6.6.5', __import__('json').loads(package)['dependencies']['antd'])


if __name__ == "__main__":
    unittest.main()
