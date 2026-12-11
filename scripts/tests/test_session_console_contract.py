"""Self-session administration must remain session-only, fail-closed, and client-memory-only."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]
FRONT = ROOT / "console/src/main/frontend"


class SessionConsoleContractTest(unittest.TestCase):
    def test_backend_sessions_only_and_ownership(self):
        api = (ROOT / "core/src/main/java/icu/funkye/clever/auth/AuthApi.java").read_text()
        for method, path, handler in (
                ('get', '/auth/sessions', 'listSessions'),
                ('delete', '/auth/sessions/{sessionId}', 'revokeSession'),
                ('post', '/auth/logout-all', 'logoutAll')):
            with self.subTest(path=path):
                self.assertRegex(
                    api,
                    rf'router\.{method}\(\s*"{re.escape(path)}",\s*'
                    rf'securityAudit\.authentication\(Operation\.LOCAL_SESSION,\s*this::{handler}\)\)')
        self.assertIn('if (!"session".equals(claims.tokenUse()))', api)
        self.assertIn('sessions.listActiveForUser(active.userId(), 100)', api)
        self.assertIn('sessions.revokeForUser(sessionId, active.userId())', api)
        self.assertIn('sessions.revokeAllForUser(active.userId())', api)
        self.assertIn('body.put("count", records.size())', api)
        self.assertIn('item.put("current", record.jti().equals(active.jti()))', api)
        self.assertIn('"cache-control", "no-store"', api)
        self.assertNotIn('item.put("access_token"', api)

    def test_ui_discards_credentials_after_current_session_revoked(self):
        main = (FRONT / "src/main.tsx").read_text()
        page = (FRONT / "src/pages/SessionsPage.tsx").read_text()
        parser = (FRONT / "src/session-data.ts").read_text()
        self.assertIn("import { SessionsPage }", main)
        self.assertIn("{ key: 'sessions', label: t('navSessions') }", main)
        self.assertIn("<SessionsPage api={api}", main)
        self.assertIn("setToken('');", main)
        self.assertIn("setActiveSection('gateways');", main)
        self.assertIn("onCurrentRevoked={onCurrentRevoked}", main)
        self.assertIn("api('/auth/sessions', { signal: controller.signal, cache: 'no-store' })", page)
        self.assertIn("'/auth/sessions/' + encodeURIComponent(session.session_id)", page)
        self.assertIn("api('/auth/logout-all', { method: 'POST', signal })", page)
        self.assertIn('if (session.current)', page)
        self.assertIn('onCurrentRevoked();', page)
        self.assertIn('controller.abort()', page)
        self.assertIn('readActiveSessions(body)', page)
        self.assertIn('response.count !== response.sessions.length', parser)
        self.assertIn('row.expires_at <= row.issued_at', parser)
        self.assertNotIn('localStorage', page)
        self.assertNotIn('sessionStorage', page)
        self.assertNotIn('access_token', page)
        self.assertNotIn('authorization:', page)

    def test_session_i18n_and_data_contract_are_bilingual(self):
        locale = (FRONT / "src/i18n.ts").read_text()
        for key in ('navSessions', 'sessionsTitle', 'sessionsDescription', 'sessionsIdentifier',
                    'sessionsCurrent', 'sessionsIssuedAt', 'sessionsExpiresAt',
                    'sessionsRevoke', 'sessionsRevokeAll', 'sessionsRevokeAllConfirm',
                    'sessionsRevokeConfirm', 'sessionsRevokeCurrentConfirm',
                    'sessionsCurrentRevoked', 'sessionsSessionOnly', 'sessionsEmpty'):
            with self.subTest(key=key):
                self.assertEqual(2, len(re.findall(r'^\s*' + key + r':', locale, re.M)))
        self.assertTrue((FRONT / "tests/session-data.test.mjs").is_file())


if __name__ == "__main__":
    unittest.main()
