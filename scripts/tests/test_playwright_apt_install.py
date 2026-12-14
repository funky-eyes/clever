"""Exercise the CI browser installer without touching the host package manager."""

import os
from pathlib import Path
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "install-playwright-ubuntu.sh"


class PlaywrightAptInstallTest(unittest.TestCase):
    def test_workflow_does_not_use_unisolated_package_sources(self):
        workflow = (ROOT / ".github" / "workflows" / "storage-matrix.yml").read_text()
        self.assertNotIn('install --with-deps chromium', workflow)
        self.assertIn('bash scripts/install-playwright-ubuntu.sh', workflow)

    def test_uses_isolated_ubuntu_source_and_downloads_as_caller(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "ubuntu.sources"
            source.write_text("Types: deb\nURIs: http://archive.ubuntu.com/ubuntu\n")
            log = root / "events"
            fakebin = root / "bin"
            fakebin.mkdir()
            sudo = fakebin / "sudo"
            sudo.write_text('#!/bin/sh\nprintf "sudo\\n" >> "$EVENT_LOG"\nexec "$@"\n')
            sudo.chmod(0o755)
            node = fakebin / "node"
            node.write_text('''#!/bin/sh
printf '%s|%s|%s\n' "$2" "$3" "${APT_CONFIG:-none}" >> "$EVENT_LOG"
if [ "$2" = install-deps ]; then
  cat "$APT_CONFIG" >> "$EVENT_LOG"
  cat "$(dirname "$APT_CONFIG")/sources/ubuntu.sources" >> "$EVENT_LOG"
fi
''')
            node.chmod(0o755)
            env = dict(os.environ, PATH=str(fakebin) + os.pathsep + os.environ["PATH"],
                       EVENT_LOG=str(log), CLEVER_UBUNTU_APT_SOURCE=str(source),
                       CLEVER_PLAYWRIGHT_MODULE=str(root / "playwright"),
                       PLAYWRIGHT_BROWSERS_PATH=str(root / "browsers"), TMPDIR=tmp)
            subprocess.run(["bash", str(SCRIPT)], env=env, check=True, capture_output=True, text=True)
            events = log.read_text()
            self.assertIn("sudo\ninstall-deps|chromium|", events)
            self.assertIn('Dir::Etc::sourcelist "/dev/null";', events)
            self.assertIn("URIs: http://archive.ubuntu.com/ubuntu", events)
            self.assertIn("install|chromium|none", events)
            self.assertEqual(list(root.glob("clever-playwright-apt.*")), [])

    def test_missing_source_fails_before_sudo_or_node(self):
        with tempfile.TemporaryDirectory() as tmp:
            env = dict(os.environ, CLEVER_UBUNTU_APT_SOURCE=str(Path(tmp) / "missing"),
                       CLEVER_PLAYWRIGHT_MODULE=str(Path(tmp) / "module"),
                       PLAYWRIGHT_BROWSERS_PATH=str(Path(tmp) / "browsers"), TMPDIR=tmp)
            result = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("Ubuntu APT source", result.stderr)
            self.assertEqual(list(Path(tmp).glob("clever-playwright-apt.*")), [])

    def test_unrelated_source_is_rejected_and_failed_install_cleans_up(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "ubuntu.sources"
            source.write_text("URIs: https://packages.microsoft.com/ubuntu\n")
            log = root / "events"
            fakebin = root / "bin"
            fakebin.mkdir()
            sudo = fakebin / "sudo"
            sudo.write_text('#!/bin/sh\necho called >> "$EVENT_LOG"\nexit 73\n')
            sudo.chmod(0o755)
            node = fakebin / "node"
            node.write_text('#!/bin/sh\necho download >> "$EVENT_LOG"\n')
            node.chmod(0o755)
            env = dict(os.environ, PATH=str(fakebin) + os.pathsep + os.environ["PATH"], EVENT_LOG=str(log),
                       CLEVER_UBUNTU_APT_SOURCE=str(source), CLEVER_PLAYWRIGHT_MODULE=str(root / "module"),
                       PLAYWRIGHT_BROWSERS_PATH=str(root / "browsers"), TMPDIR=tmp)
            bad_source = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
            self.assertNotEqual(bad_source.returncode, 0)
            self.assertFalse(log.exists())
            source.write_text("URIs: http://archive.ubuntu.com/ubuntu\n")
            failed = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
            self.assertEqual(failed.returncode, 73)
            self.assertEqual(log.read_text(), "called\n")
            self.assertEqual(list(root.glob("clever-playwright-apt.*")), [])


if __name__ == "__main__":
    unittest.main()
