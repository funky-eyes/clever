"""Fail-closed bilingual UI / five-language guide contract (stdlib only)."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]
FRONT = ROOT / "console/src/main/frontend"
DOCS = ROOT / "docs/guide"
LOCALES = ("en-US", "zh-CN", "ja-JP", "ko-KR", "zh-TW")


class MultilingualGuideTest(unittest.TestCase):
    def test_five_operator_guides_are_substantive_and_consistent(self):
        index = (DOCS / "README.md").read_text(encoding="utf-8")
        required = (
            "./bin/clever run", "./bin/clever start", "./bin/clever status",
            "./bin/clever stop", "./bin/clever restart",
            "jvm.tar.gz", "aot-linux-amd64.tar.gz", "clever.cmd", "macOS", "Windows",
            "/console/", "CLEVER_DB_URL", "CLEVER_AUTH_REQUIRED",
            "/gateways", "2026-07-28", "LICENSE", "NOTICE",
        )
        for lang in LOCALES:
            with self.subTest(locale=lang):
                path = DOCS / lang / "README.md"
                self.assertTrue(path.is_file(), lang)
                source = path.read_text(encoding="utf-8")
                self.assertGreater(len(source), 2500)
                self.assertGreaterEqual(source.count("\n## "), 9)
                for marker in required:
                    self.assertIn(marker, source)
                self.assertIn(f"{lang}/README.md", index)
                for other in LOCALES:
                    self.assertIn(f"../{other}/README.md", source)
                for relative in re.findall(r"\]\(([^)]+\.md)\)", source):
                    self.assertTrue((path.parent / relative).is_file(),
                                    f"broken {lang} documentation link: {relative}")

    def test_antd_i18n_and_token_memory_boundary(self):
        package = (FRONT / "package.json").read_text(encoding="utf-8")
        lockfile = (FRONT / "package-lock.json").read_text(encoding="utf-8")
        ui = (FRONT / "src/main.tsx").read_text(encoding="utf-8")
        i18n = (FRONT / "src/i18n.ts").read_text(encoding="utf-8")
        self.assertIn('"antd": "6.6.5"', package)
        self.assertIn('"version": "6.6.5"', lockfile)
        self.assertIn("npm run verify:i18n", package)
        self.assertIn("antd/locale/en_US", ui)
        self.assertIn("antd/locale/zh_CN", ui)
        self.assertRegex(ui, r"value=\{locale\}\s+onChange=\{onLocaleChange\}")
        self.assertIn("document.documentElement.lang = locale", ui)
        self.assertIn("clever.console.locale", ui)
        self.assertNotIn("localStorage.setItem('token'", ui)
        self.assertNotIn("localStorage.setItem('access_token'", ui)
        self.assertIn("'en-US':", i18n)
        self.assertIn("'zh-CN':", i18n)
        self.assertIn("Record<MessageKey, string>", i18n)
        self.assertIn("return _complete[locale][key]", i18n)


if __name__ == "__main__":
    unittest.main()
