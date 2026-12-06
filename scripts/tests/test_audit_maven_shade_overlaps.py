"""Offline, strict Maven Shade overlap evidence regression tests."""
from pathlib import Path
import hashlib
import io
from contextlib import redirect_stdout
import json
import os
import sys
import tempfile
import unittest
import warnings
import zipfile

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
    "[WARNING] grpc-netty-shaded-1.83.1.jar, netty-codec-native-quic-4.2.21.Final-linux-x86_64.jar "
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
        self.jar_resources = [
            ("META-INF/NOTICE", b"retained notice"),
            ("META-INF/license/LICENSE.mvn-wrapper.txt", b"retained license"),
            ("META-INF/MANIFEST.MF", b"Manifest-Version: 1.0\n"),
        ]
        self.write_jar()
        self.log = self.root / "package.log"
        self.log.write_text(HEADER + COMPLETE + TRUNCATED + DONE, encoding="utf-8")

    def write_jar(self):
        with zipfile.ZipFile(self.jar, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            for name, content in self.jar_resources:
                archive.writestr(name, content)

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
        self.assertEqual(report["summary"]["visible_paths_present_in_shaded_jar"], 2)
        self.assertEqual(report["summary"]["visible_paths_missing_from_shaded_jar"], 1)
        self.assertEqual(report["summary"]["visible_legal_paths_present_in_shaded_jar"], 2)
        self.assertEqual(report["summary"]["visible_legal_paths_missing_from_shaded_jar"], 1)
        self.assertEqual(report["summary"]["groups_with_missing_visible_legal_paths"], 1)
        observations = [entry for group in report["groups"]
                        for entry in group["shaded_jar_observations"]]
        by_path = {entry["path"]: entry for entry in observations}
        self.assertEqual(by_path["META-INF/NOTICE"]["surviving_sha256"],
                         hashlib.sha256(b"retained notice").hexdigest())
        self.assertNotIn("surviving_sha256",
                         by_path["META-INF/license/LICENSE.boringssl.txt"])
        self.assertFalse(
            by_path["META-INF/license/LICENSE.boringssl.txt"]["present_in_shaded_jar"])
        self.assertTrue(
            by_path["META-INF/license/LICENSE.mvn-wrapper.txt"]["present_in_shaded_jar"])
        self.assertIn("META-INF/license/LICENSE.boringssl.txt",
                      [p for g in report["groups"] for p in g["listed_paths"]])
        self.assertTrue(any("unlisted paths" in n for n in report["limitations"]))

    def test_legal_survivor_snapshot_reflects_actual_jar_bytes(self):
        before = audit(self.log, self.jar, SHA)
        self.jar_resources[0] = ("META-INF/NOTICE", b"changed retained notice")
        self.jar_resources.append(("META-INF/license/LICENSE.boringssl.txt",
                                   b"boringssl original text remains unknown"))
        self.write_jar()
        after = audit(self.log, self.jar, SHA)
        self.assertNotEqual(before["shaded_jar"]["sha256"], after["shaded_jar"]["sha256"])
        self.assertEqual(after["summary"]["visible_legal_paths_missing_from_shaded_jar"], 0)
        self.assertEqual(after["summary"]["visible_legal_paths_present_in_shaded_jar"], 3)
        present = [entry for group in after["groups"]
                   for entry in group["shaded_jar_observations"]
                   if entry["path"] == "META-INF/NOTICE"]
        self.assertEqual(present[0]["surviving_sha256"],
                         hashlib.sha256(b"changed retained notice").hexdigest())
        self.assertNotIn("sources", present[0])

    def write_original_inventory(self, version="0.3.41"):
        def record(group, name, version, legal, classifier=""):
            return {"group": group, "name": name, "version": version,
                    "type": "jar", "classifier": classifier,
                    "jar": {"sha256": hashlib.sha256(name.encode()).hexdigest()},
                    "original_legal_resources": [
                        {"path": path, "bytes": len(data),
                         "sha256": hashlib.sha256(data).hexdigest()}
                        for path, data in legal.items()]}
        sources = [
            record("com.fasterxml.jackson.core", "jackson-annotations", "2.20",
                   {"META-INF/NOTICE": b"retained notice"}),
            record("com.fasterxml.jackson.core", "jackson-core", "2.20.0",
                   {"META-INF/NOTICE": b"different Jackson notice"}),
            record("io.grpc", "grpc-netty-shaded", "1.83.1",
                   {"META-INF/license/LICENSE.boringssl.txt": b"boringssl notice",
                    "META-INF/license/LICENSE.mvn-wrapper.txt": b"retained license"}),
            record("io.netty", "netty-codec-native-quic", "4.2.21.Final",
                   {"META-INF/license/LICENSE.boringssl.txt": b"different boringssl",
                    "META-INF/license/LICENSE.mvn-wrapper.txt": b"another license"},
                   "linux-x86_64"),
        ]
        report = {
            "format_version": 1, "verdict": "INVENTORY_ONLY_NOT_LEGAL_APPROVAL",
            "project": "icu.funkye.clever:clever-core:" + version,
            "maven": {"original_license_sources": sources},
        }
        inventory = self.root / "third-party-inventory.json"
        inventory.write_text(json.dumps(report), encoding="utf-8")
        return inventory, report

    def test_reconciles_each_colliding_original_even_if_a_path_survives(self):
        inventory, _ = self.write_original_inventory()
        report = audit(self.log, self.jar, SHA, inventory)
        self.assertEqual(report, audit(self.log, self.jar, SHA, inventory))
        self.assertEqual(report["original_maven_inventory_sha256"],
                         hashlib.sha256(inventory.read_bytes()).hexdigest())
        summary = report["summary"]
        self.assertEqual({key: summary[key] for key in (
            "original_exact", "original_changed", "original_missing",
            "original_unmapped", "original_path_unrecorded")},
            {"original_exact": 2, "original_changed": 2, "original_missing": 2,
             "original_unmapped": 0, "original_path_unrecorded": 0})
        observations = {item["path"]: item
                        for group in report["groups"]
                        for item in group["shaded_jar_observations"]}
        notice = observations["META-INF/NOTICE"]["original_source_comparisons"]
        self.assertEqual({item["state"] for item in notice},
                         {"retained_exact_original", "different_from_surviving_bytes"})
        boringssl = observations["META-INF/license/LICENSE.boringssl.txt"]
        self.assertEqual({item["state"] for item in boringssl["original_source_comparisons"]},
                         {"missing_from_shaded_jar"})
        self.assertEqual(report["summary"]["unlisted_paths_due_to_maven_abbreviation"], 34)
        self.assertIn("NOT_LEGAL_APPROVAL", report["verdict"])

    def test_original_source_incomplete_or_ambiguous_is_explicitly_unknown(self):
        inventory, payload = self.write_original_inventory()
        payload["maven"]["original_license_sources"].pop()
        inventory.write_text(json.dumps(payload), encoding="utf-8")
        result = audit(self.log, self.jar, SHA, inventory)
        self.assertEqual(result["summary"]["original_unmapped"], 2)
        missing = result["groups"][1]["shaded_jar_observations"] if (
            result["groups"][1]["listed_paths"][0] == "META-INF/license/LICENSE.boringssl.txt"
        ) else result["groups"][0]["shaded_jar_observations"]
        self.assertTrue(any(link["state"] == "unmapped_source_jar"
                            for item in missing for link in item.get("original_source_comparisons", [])))
        # Same artifact filename from two Maven coordinates has ambiguous provenance.
        duplicate = dict(payload["maven"]["original_license_sources"][0])
        duplicate["group"] = "org.other"
        payload["maven"]["original_license_sources"].append(duplicate)
        inventory.write_text(json.dumps(payload), encoding="utf-8")
        result = audit(self.log, self.jar, SHA, inventory)
        self.assertGreater(result["summary"]["original_unmapped"], 2)

    def test_rejects_malformed_or_untrusted_original_inventory(self):
        inventory, payload = self.write_original_inventory()
        for mutate in (
            lambda p: p.update(project="icu.funkye.clever:clever-core:0.3.40"),
            lambda p: p["maven"]["original_license_sources"][0]["original_legal_resources"][0].update(
                sha256="bad"),
            lambda p: p["maven"]["original_license_sources"][0]["original_legal_resources"].append(
                dict(p["maven"]["original_license_sources"][0]["original_legal_resources"][0])),
        ):
            original = json.loads(inventory.read_text())
            mutate(original)
            inventory.write_text(json.dumps(original), encoding="utf-8")
            with self.assertRaises(ShadeEvidenceError):
                audit(self.log, self.jar, SHA, inventory)
            inventory.write_text(json.dumps(payload), encoding="utf-8")
        inventory.unlink()
        inventory.symlink_to(self.log)
        with self.assertRaisesRegex(ShadeEvidenceError, "symlinked"):
            audit(self.log, self.jar, SHA, inventory)

    def test_unreadable_duplicate_and_oversized_jar_survivors_are_rejected(self):
        self.jar.write_bytes(b"not a ZIP")
        with self.assertRaisesRegex(ShadeEvidenceError, "Cannot inspect shaded JAR"):
            audit(self.log, self.jar, SHA)
        self.write_jar()

        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(self.jar, "a") as archive:
                archive.writestr("META-INF/NOTICE", b"duplicate notice")
        with self.assertRaisesRegex(ShadeEvidenceError, "Duplicate resource"):
            audit(self.log, self.jar, SHA)
        self.write_jar()

        self.jar_resources[0] = ("META-INF/NOTICE", b"X" * (2 * 1024 * 1024 + 1))
        self.write_jar()
        with self.assertRaisesRegex(ShadeEvidenceError, "Oversized surviving legal resource"):
            audit(self.log, self.jar, SHA)

    def test_timestamp_prefixed_github_logs_match_raw_maven_log(self):
        bare = HEADER + COMPLETE + TRUNCATED + DONE
        stamped = "".join("2026-10-15T00:00:00.123Z " + line + "\n"
                          for line in bare.splitlines())
        self.assertEqual(parse_warnings(bare), parse_warnings(stamped))

    def test_only_clever_core_shade_window_contributes_resource_collisions(self):
        external_header = "[INFO] --- shade:3.6.1:shade (default) @ unrelated-module ---\n"
        external = (
            "[WARNING] another.jar, unrelated.jar define 1 overlapping resource:\n"
            "[WARNING]   - META-INF/LICENSE.unrelated\n"
        )
        # External warnings may precede and follow the clever-core package.
        mixed = external_header + external + DONE + HEADER + COMPLETE + DONE + external_header + external + DONE
        expected = parse_warnings(HEADER + COMPLETE + DONE)
        self.assertEqual(parse_warnings(mixed), expected)
        self.assertEqual(len(expected), 1)
        self.assertEqual(expected[0]["listed_paths"], ["META-INF/NOTICE"])

    def test_missing_core_shade_or_multiple_core_executions_are_rejected(self):
        unrelated = "[INFO] --- shade:3.6.1:shade (default) @ other-module ---\n"
        for label, log, error in (
            ("no core", unrelated + COMPLETE + DONE, "did not complete"),
            ("two core executions", HEADER + COMPLETE + DONE + HEADER + DONE,
             "exactly one clever-core"),
            ("other shade starts before core completion",
             HEADER + COMPLETE + unrelated + DONE, "did not complete"),
        ):
            with self.subTest(label=label):
                with self.assertRaisesRegex(ShadeEvidenceError, error):
                    parse_warnings(log)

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

    def test_snapshot_audit_binds_the_full_version_to_the_inventory(self):
        for version in ("0.3.41-SNAPSHOT", "0.3.42-RC2"):
            with self.subTest(version=version):
                candidate = self.jar.with_name(f"clever-core-{version}.jar")
                candidate.write_bytes(self.jar.read_bytes())
                inventory, _ = self.write_original_inventory(version)
                report = audit(self.log, candidate, SHA, inventory)
                self.assertEqual(report["shaded_jar"]["filename"], candidate.name)
                self.assertEqual(report["summary"]["overlap_groups"], 2)
                release_inventory, _ = self.write_original_inventory("0.3.41")
                with self.assertRaises(ShadeEvidenceError):
                    audit(self.log, candidate, SHA, release_inventory)

    def test_rejects_noncanonical_snapshot_filenames(self):
        for name in ("original-clever-core-0.3.41-SNAPSHOT.jar", "clever-core-0.3.41-snapshot.jar",
                     "clever-core-0.3.41-SNAPSHOT-sources.jar"):
            with self.subTest(name=name):
                candidate = self.root / name
                candidate.write_bytes(self.jar.read_bytes())
                with self.assertRaisesRegex(ShadeEvidenceError, "exact-version"):
                    audit(self.log, candidate, SHA)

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


    def test_cli_logs_specific_mismatched_legal_sources_without_copying_text(self):
        inventory, _ = self.write_original_inventory()
        output = self.root / "shade-review-with-originals.json"
        args = ["--build-log", str(self.log), "--jar", str(self.jar),
                "--candidate-sha", SHA, "--inventory", str(inventory),
                "--output", str(output)]
        captured = io.StringIO()
        with redirect_stdout(captured):
            self.assertEqual(main(args), 0)
        rendered = captured.getvalue()
        self.assertIn("SHADE_LEGAL_ORIGIN_SUMMARY", rendered)
        self.assertIn("SHADE_LEGAL_REVIEW", rendered)
        self.assertIn('"state": "different_from_surviving_bytes"', rendered)
        self.assertIn('"state": "missing_from_shaded_jar"', rendered)
        self.assertIn('"source_jar": "jackson-core-2.20.0.jar"', rendered)
        self.assertIn("omitted paths=34", rendered)
        self.assertNotIn("different Jackson notice", rendered)
        self.assertEqual(json.loads(output.read_text())["summary"]["original_changed"], 2)

    def test_jvm_ci_compares_real_original_jars_with_packaged_shade_log(self):
        root = Path(__file__).resolve().parents[2]
        path = root / ".github/workflows/graalvm-jvm.yml"
        if not path.is_file():
            self.skipTest("full checkout required")
        source = path.read_text(encoding="utf-8")
        self.assertIn('mvn -B -ntp -DskipTests package 2>&1 | tee', source)
        self.assertEqual(source.count(
            "name: Reconcile real Shade legal collisions with source JARs"), 1)
        self.assertIn("--build-log \"$RUNNER_TEMP/clever-pr-package.log\"", source)
        self.assertIn("--inventory \"$RUNNER_TEMP/clever-original-legal/original-maven-legal-evidence.json\"",
                      source)
        self.assertLess(source.index("name: Package JVM JAR"),
                        source.index("name: Validate original Maven legal evidence"))
        self.assertLess(source.index("name: Validate original Maven legal evidence"),
                        source.index("name: Reconcile real Shade legal collisions"))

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
                self.assertIn("--inventory \"$RUNNER_TEMP/clever-third-party-inventory.json\"", text)
                self.assertIn("clever-shade-overlaps.json >> clever-third-party-inventory.sha256", text)
                self.assertLess(text.index("name: Fingerprint packaged JVM binary resources"),
                                text.index("name: Record shaded dependency resource overlaps"))
                self.assertLess(text.index("name: Record shaded dependency resource overlaps"),
                                text.index("name: Verify third-party audit evidence before upload"))
                self.assertLess(text.index("name: Verify third-party audit evidence before upload"),
                                text.index("name: Upload verified third-party audit artifact"))
                self.assertLess(text.index("name: Upload verified third-party audit artifact"),
                                text.index("name: Verify downloaded third-party audit evidence"))


if __name__ == "__main__":
    unittest.main()
