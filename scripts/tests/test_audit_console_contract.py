"""Audit administration UI security, pagination and language contract."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]
FRONT = ROOT / "console/src/main/frontend"


class AuditConsoleContractTest(unittest.TestCase):
    def test_audit_page_is_read_only_and_server_authorized(self):
        ui = (FRONT / "src/main.tsx").read_text()
        page = (FRONT / "src/pages/AuditPage.tsx").read_text()
        parser = (FRONT / "src/audit-data.ts").read_text()
        self.assertIn("import { AuditPage }", ui)
        self.assertIn("{ key: 'audit', label: t('navAudit'), disabled: !token }", ui)
        self.assertIn("activeSection === 'gateways'", ui)
        self.assertIn("setActiveSection('gateways')", ui)
        self.assertGreaterEqual(ui.count("setActiveSection('gateways')"), 3,
                                "Login, credential replacement and logout must clear old audit view")
        self.assertIn("api(path, { signal: controller.signal })", page)
        self.assertIn("controller.abort()", page)
        self.assertIn("controller.signal.aborted", page)
        self.assertIn("if (!authenticated)", page)
        self.assertNotIn("localStorage", page)
        self.assertNotIn("sessionStorage", page)
        self.assertIn("auditSearchPath(offset", page)
        self.assertIn("readAuditPage(response)", page)
        self.assertNotIn("method: 'POST'", page)
        self.assertNotIn("method: 'DELETE'", page)
        self.assertIn("AUDIT_PAGE_SIZE + 1", parser)
        self.assertIn("params.set('user_id', filters.userId.trim())", parser)
        self.assertIn("value.items.length > AUDIT_PAGE_SIZE", parser)
        self.assertIn("count is the returned item count", parser)
        self.assertNotIn("Authorization", parser)

    def test_audit_messages_and_node_contract_tests_are_bilingual(self):
        lang = (FRONT / "src/i18n.ts").read_text()
        package = (FRONT / "package.json").read_text()
        for key in (
            "navAudit", "auditTitle", "auditDescription", "auditTime",
            "auditAction", "auditResource", "auditUser", "auditResult",
            "auditSuccess", "auditFailure", "auditRequest", "auditReview",
            "auditEmpty", "auditPrevious", "auditNext", "auditPage",
            "auditUserFilter", "auditAllActions", "auditAllResults",
            "auditAction_create", "auditAction_read", "auditAction_update",
            "auditAction_delete", "auditAction_execute", "auditAction_access",
            "auditAction_export", "auditAction_import",
        ):
            self.assertEqual(2, len(re.findall(r"^\s*" + key + r":", lang, re.M)), key)
        self.assertIn('node --test tests/*.test.mjs', package)
        self.assertTrue((FRONT / "tests/audit-data.test.mjs").is_file())
        self.assertIn('"antd": "6.6.5"', package)


if __name__ == "__main__":
    unittest.main()
