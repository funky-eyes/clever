"""stdlib-only anti-white-screen smoke for packaged Ant Design frontend assets."""
from pathlib import Path
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from verify_console_assets import AssetError, extract_assets

VALID = (b'<!doctype html><html><head>'
         b'<script type="module" src="/console/assets/index-a123.js"></script>'
         b'<link rel="stylesheet" href="/console/assets/index-b456.css">'
         b'</head><body></body></html>')


class ConsoleAssetContractTest(unittest.TestCase):
    def test_packaged_console_assets_are_same_origin_and_bounded(self):
        self.assertEqual(
            ["/console/assets/index-a123.js", "/console/assets/index-b456.css"],
            extract_assets(VALID),
        )

    def test_rejects_unbuilt_and_missing_asset_types(self):
        for html in (
            b"<html><body>Not built</body></html>",
            b'<script src="/console/assets/index.js"></script>',
            b'<link rel="stylesheet" href="/console/assets/index.css">',
            b'not-a-valid-template',
            b'\xff',
        ):
            with self.subTest(html=html[:50]), self.assertRaises(AssetError):
                extract_assets(html)

    def test_rejects_external_query_traversal_and_duplicate_assets(self):
        for path in (
            "//example.com/console/assets/a.js",
            "https://example.com/console/assets/a.js",
            "/assets/a.js",
            "/console/assets/../../admin.js",
            "/console/assets/a.js?token=secret",
            "/console/assets/a.js#hash",
            "/console/assets/a%2ejs",
        ):
            with self.subTest(path=path), self.assertRaises(AssetError):
                extract_assets(VALID.replace(b"/console/assets/index-a123.js", path.encode()))
        with self.assertRaises(AssetError):
            extract_assets(VALID.replace(
                b"</head>", b'<script src="/console/assets/index-a123.js"></script></head>'
            ))

    def test_duplicate_script_or_link_attributes_fail_closed(self):
        for old, new in (
            (b'src="/console/assets/index-a123.js"',
             b'src="https://invalid.example/evil.js" src="/console/assets/index-a123.js"'),
            (b'href="/console/assets/index-b456.css"',
             b'href="https://invalid.example/evil.css" href="/console/assets/index-b456.css"'),
            (b'rel="stylesheet"', b'rel="alternate" rel="stylesheet"'),
        ):
            with self.subTest(new=new), self.assertRaises(AssetError):
                extract_assets(VALID.replace(old, new))

    def test_modulepreload_js_is_required_and_restricted_to_console(self):
        html = VALID.replace(
            b"</head>",
            b'<link rel="modulepreload" href="/console/assets/vendor-c789.js"></head>',
        )
        self.assertEqual(
            ["/console/assets/index-a123.js", "/console/assets/index-b456.css",
             "/console/assets/vendor-c789.js"],
            extract_assets(html),
        )
        with self.assertRaises(AssetError):
            extract_assets(html.replace(b"/console/assets/vendor-c789.js",
                                        b"https://invalid.example/vendor.js"))

    def test_live_jvm_smoke_requires_asset_status_mime_and_nonempty_body(self):
        shell = (ROOT / "scripts/smoke-native.sh").read_text()
        self.assertIn('python3 scripts/verify_console_assets.py --html "$CONSOLE"', shell)
        self.assertIn('smoke_curl -sS -o /dev/null', shell)
        self.assertIn("-w '%{http_code}|%{content_type}|%{size_download}'", shell)
        self.assertIn('if [ "$asset_status" != "200" ]', shell)
        self.assertIn('if [ "$asset_bytes" -lt 1 ]', shell)
        self.assertIn("text/css", shell)
        self.assertIn("javascript", shell)
        self.assertLess(
            shell.index('python3 scripts/verify_console_assets.py --html "$CONSOLE"'),
            shell.index("MCP_AUTH_PROBE="),
        )


if __name__ == "__main__":
    unittest.main()
