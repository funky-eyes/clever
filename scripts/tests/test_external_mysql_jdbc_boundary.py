"""JVM GA: keep GPLv2 MySQL Connector/J outside Clever's distributed JAR.

Integration CI still starts real MySQL with a separately resolved local driver.
"""
from pathlib import Path
import os
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from jvm_driver_command import jvm_command


class ExternalMysqlDriverTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.jar = self.root / "clever-core.jar"
        self.jar.write_bytes(b"dummy Clever JAR")
        self.driver = self.root / "mysql-connector-j-9.7.0.jar"
        self.driver.write_bytes(b"operator-provided JDBC driver")

    def test_default_jvm_launch_stays_java_jar_for_postgresql(self):
        with patch.dict(os.environ, {"CLEVER_MYSQL_DRIVER_JAR": ""}):
            self.assertEqual(jvm_command(self.jar), ["java", "-jar", str(self.jar)])

    def test_explicit_external_driver_uses_classpath_not_java_jar(self):
        with patch.dict(os.environ, {"CLEVER_MYSQL_DRIVER_JAR": str(self.driver)}):
            self.assertEqual(jvm_command(self.jar), [
                "java", "-cp", str(self.jar) + ":" + str(self.driver),
                "icu.funkye.clever.CleverApplication"])

    def test_extracted_distribution_auto_loads_operator_libs_without_override(self):
        package_root = self.root / "clever installation"
        (package_root / "lib").mkdir(parents=True)
        (package_root / "libs").mkdir()
        packaged = package_root / "lib/clever-core.jar"
        packaged.write_bytes(self.jar.read_bytes())
        with patch.dict(os.environ, {"CLEVER_MYSQL_DRIVER_JAR": ""}):
            self.assertEqual(jvm_command(packaged),
                             ["java", "-jar", str(packaged)])
            mysql = package_root / "libs/mysql-connector-j-9.7.0.jar"
            mysql.write_bytes(b"operator-provided")
            self.assertEqual(jvm_command(packaged), [
                "java", "-cp", str(packaged) + ":" + str(package_root / "libs") + "/*",
                "icu.funkye.clever.CleverApplication"])
            mysql.unlink()
            mysql.symlink_to(self.driver)
            with self.assertRaisesRegex(ValueError, "libs must contain"):
                jvm_command(packaged)
            mysql.unlink()
            (package_root / "libs").chmod(0o777)
            with self.assertRaisesRegex(ValueError, "libs must be"):
                jvm_command(packaged)

    def test_invalid_or_symlinked_driver_is_not_silently_accepted(self):
        alias = self.root / "linked.jar"
        alias.symlink_to(self.driver)
        for value in ("driver.jar", str(alias), str(self.root / "missing.jar"),
                      str(self.root / "bad:driver.jar"), str(self.root / "bad.txt"),
                      str(self.root / "missing\n.jar")):
            with self.subTest(value=value), patch.dict(os.environ, {
                    "CLEVER_MYSQL_DRIVER_JAR": value}):
                with self.assertRaisesRegex(ValueError, "CLEVER_MYSQL_DRIVER_JAR"):
                    jvm_command(self.jar)

    def test_shade_excludes_connector_while_maven_retains_it_for_ci(self):
        pom = (ROOT / "core/pom.xml").read_text()
        self.assertIn("<exclude>com.mysql:mysql-connector-j</exclude>", pom)
        self.assertIn("<artifactSet>", pom)
        self.assertIn('<artifactId>mysql-connector-j</artifactId><scope>runtime</scope>', pom)
        for name in ("storage-matrix.yml", "jvm-release-candidate.yml", "release-candidate.yml"):
            with self.subTest(workflow=name):
                workflow = (ROOT / ".github/workflows" / name).read_text()
                self.assertIn("Verify external MySQL driver boundary for JVM smoke", workflow)
                self.assertIn("CLEVER_MYSQL_DRIVER_JAR=$driver", workflow)
                self.assertIn("MySQL Connector/J must not be redistributed", workflow)

    def test_both_smoke_and_distribution_launchers_use_external_classpath(self):
        for path in ("scripts/smoke-native.sh", "distribution/bin/clever"):
            with self.subTest(path=path):
                text = (ROOT / path).read_text()
                self.assertIn("CLEVER_MYSQL_DRIVER_JAR", text)
                self.assertIn("icu.funkye.clever.CleverApplication", text)
                self.assertIn("-cp", text)
                self.assertIn("-jar", text)
        for path in ("scripts/smoke_jvm_restart.py",
                     "scripts/smoke_jvm_multi_replica.py",
                     "scripts/smoke_jvm_candidate_upgrade.py"):
            self.assertIn("jvm_command(", (ROOT / path).read_text())


if __name__ == "__main__":
    unittest.main()
