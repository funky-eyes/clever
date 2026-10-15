"""Offline, strict Maven Shade overlap evidence regression tests."""
from pathlib import Path
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from audit_maven_shade_overlaps import ShadeEvidenceError, audit, main, parse_warnings

SHA = "a" * 40
HEADER = "[INFO] --- shade:3.6.1:shade (default) @ clever-core ---\n"
DONE = "[INFO] Replacing original artifact with shaded artifact.\n"
COMPLETE = (
    "[WARNING] jackson-annotations-2.20.jar, jackson-core-2.20.0.jar "
    "define 1 overlapping resource: \n"
    "[WARNING]   - META-INF/NOTICE\n"
)
TRUNCATED = (
    "[WARNING] grpc-netty-shaded-1.83.1.jar, netty-codec-native-quic-4.2.19.Final-linux-x86_64.jar "
    "define 36 overlapping resources: \n"
    "[WARNING]   - META-INF/license/LICENSE.boringssl.txt\n"
    "[WARNING]   - META-INF/license/LICENSE.mvn-wrapper.txt\n"
    "[WARNING]   - 34 more...\n"
)


class MavenShadeOverlapAuditTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.jar = self.root / "clever-core-0.3.41.jar"
        self.jar.write_bytes(b"exact shaded candidate bytes")
        self.log = self.root / "package.log"
        self.log.write_text(HEADER + COMPLETE + TRUNCATED + DONE, encoding="utf-8")

    def test_captures_visible_legal_collisions_and_truncated_resources(self):
        report = audit(self.log, self.jar, SHA)
        self.assertEqual(report, audit(self.log, self.jar, SHA))
        self.assertEqual(report["candidate_sha"], SHA)
        self.assertEqual(report["verdict"], "SHADE_RESOURCE_COLLISIONS_REVIEW_REQUIRED_NOT_LEGAL_APPROVAL")
        self.assertEqual(report["summary"]["overlap_groups"], 2)
        self.assertEqual(report["summary"]["listed_resource_paths"], 3)
        self.assertEqual(report["summary"]["unlisted_paths_due_to_maven_abbreviation"], 34)
        self.assertEqual(report["summary"]["groups_with_visible_legal_notice_paths"], 2)
        self.assertEqual(report["summary"]["groups_with_incomplete_listings"], 1)
        self.assertIn("META-INF/license/LICENSE.boringssl.txt",
                      [p for g in report["groups"] for p in g["listed_paths"]])
        self.assertTrue(any("unlisted paths" in n for n in report["limitations"]))

    def test_timestamp_prefixed_github_logs_match_raw_maven_log(self):
        bare = HEADER + COMPLETE + TRUNCATED + DONE
        stamped = "".join("2026-10-15T00:00:00.123Z " + line + "\n"
                          for line in bare.splitlines())
        self.assertEqual(parse_warnings(bare), parse_warnings(stamped))

    def test_valid_shade_with_no_overlaps_is_not_a_license_approval(self):
        self.log.write_text(HEADER + DONE)
        result = audit(self.log, self.jar, SHA)
        self.assertEqual(result["groups"], [])
        self.assertIn("NOT_LEGAL_APPROVAL", result["verdict"])

    def test_missing_start_or_completion_fails_closed(self):
        for source in (COMPLETE + DONE, HEADER + COMPLETE, ""):
            with self.subTest(source=source[:20]):
                self.log.write_text(source)
                with self.assertRaisesRegex(ShadeEvidenceError, "did not complete"):
                    audit(self.log, self.jar, SHA)

    def test_missing_warnings_or_abbreviation_mismatch_fails_closed(self):
        for broken in (
            "[WARNING] a.jar and b.jar define 1 overlapping resource:\n"
            "[WARNING]   - META-INF/NOTICE\n",
            "[WARNING] a.jar, b.jar define 2 overlapping resources:\n"
            "[WARNING]   - META-INF/LICENSE\n",
            "[WARNING] a.jar, b.jar define 2 overlapping resources:\n"
            "[WARNING]   - META-INF/LICENSE\n[WARNING]   - 2 more...\n",
            "[WARNING] a.jar, b.jar define 2 overlapping resources:\n"
            "[WARNING]   - META-INF/LICENSE\n[WARNING]   - META-INF/LICENSE\n",
            "[WARNING] a.jar, b.jar define 1 overlapping resource:\n"
            "[WARNING]   - 1 more...\n[WARNING]   - 1 more...\n",
        ):
            with self.subTest(content=broken[:60]):
                self.log.write_text(HEADER + broken + DONE)
                with self.assertRaises(ShadeEvidenceError):
                    audit(self.log, self.jar, SHA)

    def test_bad_dependency_origins_or_resource_paths_rejected(self):
        for warn in (
            "[WARNING] ../../evil.jar, expected.jar define 1 overlapping resource:\n"
            "[WARNING]   - META-INF/LICENSE\n",
            "[WARNING] a.jar, a.jar define 1 overlapping resource:\n"
            "[WARNING]   - META-INF/LICENSE\n",
            "[WARNING] a.jar, b.jar define 1 overlapping resource:\n"
            "[WARNING]   - ../LICENSE\n",
            "[WARNING] a.jar, b.jar define 1 overlapping resource:\n"
            "[WARNING]   - /etc/passwd\n",
        ):
            with self.subTest(warn=warn[:55]):
                self.log.write_text(HEADER + warn + DONE)
                with self.assertRaises(ShadeEvidenceError):
                    audit(self.log, self.jar, SHA)

    def test_rejects_wrong_candidate_sha_noncanonical_jar_and_symlinked_log(self):
        with self.assertRaisesRegex(ShadeEvidenceError, "candidate SHA"):
            audit(self.log, self.jar, "not-a-sha")
        jar = self.root / "wrong-name.jar"
        jar.write_bytes(b"bad name")
        with self.assertRaisesRegex(ShadeEvidenceError, "exact-version"):
            audit(self.log, jar, SHA)
        original = self.root / "real.log"
        self.log.rename(original)
        self.log.symlink_to(original)
        with self.assertRaisesRegex(ShadeEvidenceError, "symlinked"):
            audit(self.log, self.jar, SHA)

    def test_cli_writes_once_without_mutating_existing_evidence(self):
        output = self.root / "shade-audit.json"
        args = ["--build-log", str(self.log), "--jar", str(self.jar),
                "--candidate-sha", SHA, "--output", str(output)]
        self.assertEqual(main(args), 0)
        self.assertEqual(main(args), 1)
        self.assertEqual(json.loads(output.read_text())["summary"]["overlap_groups"], 2)


    def test_rc_capture_is_piped_fail_closed_without_new_maven_build(self):
        checkout = Path(__file__).resolve().parents[2]
        for name in ("jvm-release-candidate.yml", "release-candidate.yml"):
            path = checkout / ".github/workflows" / name
            if not path.is_file():
                self.skipTest("full checkout required for RC workflow contract")
            with self.subTest(workflow=name):
                text = path.read_text()
                self.assertEqual(text.count("name: Record shaded dependency resource overlaps"), 1)
                self.assertIn("set -euo pipefail\n          mvn -B -ntp", text)
                self.assertIn('2>&1 | tee "$RUNNER_TEMP/clever-jvm-package.log"', text)
                self.assertEqual(text.count("mvn -B -ntp -DskipTests"), 1)
                self.assertIn("--candidate-sha \"$EXPECTED_SHA\"", text)
                self.assertIn("clever-shade-overlaps.json >> clever-third-party-inventory.sha256", text)
                self.assertLess(text.index("name: Fingerprint packaged JVM binary resources"),
                                text.index("name: Record shaded dependency resource overlaps"))
                self.assertLess(text.index("name: Record shaded dependency resource overlaps"),
                                text.index("name: Preserve separate SHA-bound third-party audit Draft"))


if __name__ == "__main__":
    unittest.main()
