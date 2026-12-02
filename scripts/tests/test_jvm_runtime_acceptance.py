"""Verify the shared strict smoke launcher works for JAR and Native inputs.

The launch checks use disposable fake executables; the Storage Matrix workflow
runs the actual GraalVM 25 JAR against MySQL and a live QUIC/MCP server.
"""

import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import textwrap
import unittest

ROOT = Path(__file__).resolve().parents[2]
SMOKE = ROOT / "scripts" / "smoke-native.sh"
MATRIX = ROOT / ".github" / "workflows" / "storage-matrix.yml"


class JvmRuntimeSmokeLaunchTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.work = Path(self.temp.name)
        (self.work / "bin").mkdir()
        self.marker = self.work / "launched.txt"
        with socket.socket() as port:
            port.bind(("127.0.0.1", 0))
            self.port = port.getsockname()[1]
        self.env = os.environ.copy()
        self.env.update(
            CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN="smoke-only-unit-test",
            CLEVER_AUTH_REQUIRED="true",
            CLEVER_SMOKE_SESSION_LOGIN="false",
            CLEVER_HTTP3_ENABLED="false",
            CLEVER_SMOKE_HTTP3_PORT="",
            CLEVER_SMOKE_INSECURE_TLS="false",
            CLEVER_TLS_CERT="",
            CLEVER_TLS_KEY="",
            CLEVER_PORT=str(self.port),
            CLEVER_SMOKE_BASE_URL="http://127.0.0.1:" + str(self.port),
            CLEVER_SMOKE_LOG=str(self.work / "startup.log"),
            CLEVER_SMOKE_DURATION_SECONDS="15",
            SMOKE_TEST_LAUNCH_ARGS=str(self.marker),
            PATH=str(self.work / "bin") + os.pathsep + os.environ.get("PATH", ""),
        )

    def script(self, jar_or_executable, **overrides):
        env = self.env.copy()
        env.update(overrides)
        return subprocess.run(["sh", str(SMOKE), str(jar_or_executable)],
                              cwd=ROOT, env=env, capture_output=True,
                              text=True, timeout=5)

    def test_jvm_launch_uses_java_jar_without_native_only_flag(self):
        jar = self.work / "clever-test.jar"
        jar.write_bytes(b"not a real jar; launcher contract only")
        fake_java = self.work / "bin" / "java"
        fake_java.write_text("#!/bin/sh\nprintf '%s\\n' \"$@\" > \"$SMOKE_TEST_LAUNCH_ARGS\"\nexit 17\n")
        fake_java.chmod(0o755)
        result = self.script(jar, CLEVER_SMOKE_RUNTIME="jvm")
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("did not become healthy", result.stderr)
        self.assertEqual(["-jar", str(jar)], self.marker.read_text().splitlines())

    def test_jvm_mysql_smoke_uses_separate_classpath_driver(self):
        jar = self.work / "clever-test.jar"
        jar.write_bytes(b"dummy jar")
        driver = self.work / "operator mysql.jar"
        driver.write_bytes(b"dummy connector")
        fake_java = self.work / "bin/java"
        fake_java.write_text("#!/bin/sh\nprintf '%s\\n' \"$@\" > \"$SMOKE_TEST_LAUNCH_ARGS\"\nexit 17\n")
        fake_java.chmod(0o755)
        result = self.script(jar, CLEVER_SMOKE_RUNTIME="jvm",
                             CLEVER_MYSQL_DRIVER_JAR=str(driver))
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertEqual(self.marker.read_text().splitlines(),
                         ["-cp", str(jar) + ":" + str(driver),
                          "icu.funkye.clever.CleverApplication"])
        self.marker.unlink()
        bad = self.work / "linked.jar"
        bad.symlink_to(driver)
        failed = self.script(jar, CLEVER_SMOKE_RUNTIME="jvm",
                             CLEVER_MYSQL_DRIVER_JAR=str(bad))
        self.assertEqual(failed.returncode, 2, failed.stderr)
        self.assertIn("CLEVER_MYSQL_DRIVER_JAR", failed.stderr)
        self.assertFalse(self.marker.exists())

    def test_readiness_probe_is_proxy_free_and_time_bounded(self):
        jar = self.work / "clever-test.jar"
        jar.write_bytes(b"not a real jar; launcher contract only")
        fake_java = self.work / "bin" / "java"
        fake_java.write_text("#!/bin/sh\nsleep 1\nexit 17\n")
        fake_java.chmod(0o755)
        fake_curl = self.work / "bin" / "curl"
        fake_curl.write_text("#!/bin/sh\nprintf '%s\\n' \"$@\" >> \"$SMOKE_TEST_CURL_ARGS\"\nexit 7\n")
        fake_curl.chmod(0o755)
        curl_args = self.work / "curl-args.txt"
        result = self.script(
            jar, CLEVER_SMOKE_RUNTIME="jvm",
            SMOKE_TEST_CURL_ARGS=str(curl_args),
        )
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("did not become healthy", result.stderr)
        argv = curl_args.read_text().splitlines()
        self.assertEqual(
            ["--noproxy", "*", "--connect-timeout", "2", "--max-time", "5"],
            argv[:6],
        )
        self.assertIn("http://127.0.0.1:" + str(self.port) + "/health", argv)

    def test_native_launch_retains_strict_missing_registration_flag(self):
        binary = self.work / "mock-native"
        binary.write_text("#!/bin/sh\nprintf '%s\\n' \"$@\" > \"$SMOKE_TEST_LAUNCH_ARGS\"\nexit 17\n")
        binary.chmod(0o755)
        result = self.script(binary, CLEVER_SMOKE_RUNTIME="native")
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertEqual(["-XX:MissingRegistrationReportingMode=Exit"],
                         self.marker.read_text().splitlines())

    def test_mismatched_artifacts_and_unknown_runtime_fail_closed(self):
        jar = self.work / "sample.jar"
        jar.write_bytes(b"jar")
        for runtime, path, expected in (
            ("jvm", sys.executable, "requires a .jar artifact"),
            ("native", str(jar), "missing or not executable"),
            ("garbage", sys.executable, "must be native or jvm"),
        ):
            with self.subTest(runtime=runtime):
                result = self.script(path, CLEVER_SMOKE_RUNTIME=runtime)
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertIn(expected, result.stderr)
                self.assertFalse(self.marker.exists())

    def test_smoke_timeout_must_be_bounded(self):
        jar = self.work / "sample.jar"
        jar.write_bytes(b"jar")
        fake_java = self.work / "bin" / "java"
        fake_java.write_text("#!/bin/sh\nexit 17\n")
        fake_java.chmod(0o755)
        for duration in ("", "10", "181", "-1", "foo", "999999999"):
            with self.subTest(duration=duration):
                result = self.script(jar, CLEVER_SMOKE_RUNTIME="jvm",
                                     CLEVER_SMOKE_DURATION_SECONDS=duration)
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertIn("CLEVER_SMOKE_DURATION_SECONDS", result.stderr)

    def test_matrix_runs_real_mysql_strict_jar_smoke_without_native_build(self):
        source = MATRIX.read_text()
        self.assertIn("mysql:\n        image: mysql:8.4", source)
        self.assertIn("Package JVM JAR without repeating tests", source)
        self.assertIn("CLEVER_SMOKE_RUNTIME: jvm", source)
        self.assertIn("CLEVER_DB_DIALECT: mysql", source)
        self.assertIn("clever_jvm_runtime", source)
        self.assertIn("CLEVER_HTTP3_ENABLED: 'true'", source)
        self.assertIn("CLEVER_SMOKE_HTTP3_PORT: '18443'", source)
        self.assertIn("CLEVER_SMOKE_LOCAL_TOOL: 'true'", source)
        self.assertIn("CLEVER_SMOKE_SESSION_LOGIN: 'true'", source)
        self.assertIn("aioquic==1.3.0", source)
        self.assertIn('CLEVER_SMOKE_DISTRIBUTION=true ./scripts/smoke-native.sh "$install/bin/clever"', source)
        self.assertIn('cp "$CLEVER_MYSQL_DRIVER_JAR" "$install/libs/mysql-connector-j-9.7.0.jar"', source)
        self.assertIn("unset CLEVER_MYSQL_DRIVER_JAR", source)
        self.assertLess(source.index("unset CLEVER_MYSQL_DRIVER_JAR"),
                        source.index('CLEVER_SMOKE_DISTRIBUTION=true ./scripts/smoke-native.sh'))
        self.assertNotIn("./scripts/build-native.sh", source)
        self.assertLess(source.index("Run real PostgreSQL and MySQL acceptance tests"),
                        source.index("Package JVM JAR without repeating tests"))
        self.assertLess(source.index("Package JVM JAR without repeating tests"),
                        source.index("Smoke packaged JVM JAR on real MySQL"))
        self.assertIn("-DskipTests", source)
        self.assertIn("--kill-after=10s", SMOKE.read_text())
        self.assertIn("set -- java -jar \"$EXE\"", SMOKE.read_text())
        self.assertIn('set -- "$EXE" -XX:MissingRegistrationReportingMode=Exit',
                      SMOKE.read_text())


    def test_mysql_matrix_smoke_uses_only_the_packaged_jar(self):
        step = MATRIX.read_text().split("      - name: Smoke packaged JVM JAR on real MySQL", 1)[1]
        step = step.split("\n      # Two independent JVM processes", 1)[0]
        script = textwrap.dedent(step.split("        run: |\n", 1)[1])
        target = self.work / "core" / "target"
        target.mkdir(parents=True)
        launcher = self.work / "distribution" / "bin" / "clever"
        launcher.parent.mkdir(parents=True)
        launcher.write_text("#!/bin/sh\nexit 0\n")
        fake_smoke = self.work / "scripts" / "smoke-native.sh"
        fake_smoke.parent.mkdir()
        fake_smoke.write_text(
            "#!/bin/sh\nset -eu\n"
            'test "$CLEVER_SMOKE_DISTRIBUTION" = true\n'
            'test "${CLEVER_MYSQL_DRIVER_JAR-unset}" = unset\n'
            'test -s "$1"\n'
            'cat "$(dirname "$1")/../lib/clever-core.jar" > "$SMOKE_TEST_LAUNCH_ARGS"\n'
            'exit "$FAKE_SMOKE_STATUS"\n'
        )
        fake_maven = self.work / "bin" / "mvn"
        fake_maven.write_text("#!/bin/sh\necho 'Maven must not run during smoke' >&2\nexit 97\n")
        for executable in (fake_smoke, fake_maven):
            executable.chmod(0o755)
        driver = self.work / "mysql.jar"
        driver.write_bytes(b"mock driver")
        summary = self.work / "summary.txt"
        env = dict(self.env, RUNNER_TEMP=str(self.work), GITHUB_STEP_SUMMARY=str(summary),
                   CLEVER_MYSQL_DRIVER_JAR=str(driver), FAKE_SMOKE_STATUS="0")

        def run_smoke():
            return subprocess.run(["bash", "-c", script], cwd=self.work, env=env,
                                  capture_output=True, text=True, timeout=5)

        jar = target / "clever-core-mock.jar"
        decoy = target / "clever-core-other.jar"
        for artifacts in ({}, {jar: b""}, {jar: b"test bytes", decoy: b"other bytes"}):
            with self.subTest(artifacts=list(artifacts)):
                for artifact, contents in artifacts.items():
                    artifact.write_bytes(contents)
                result = run_smoke()
                self.assertEqual(1, result.returncode, result)
                self.assertIn("Expected exactly one nonempty packaged Clever JAR", result.stderr)
                self.assertFalse(self.marker.exists())
                self.assertFalse(summary.exists())
                for artifact in artifacts:
                    artifact.unlink()

        jar.write_bytes(b"candidate bytes")
        env["FAKE_SMOKE_STATUS"] = "19"
        failure = run_smoke()
        self.assertEqual(1, failure.returncode, failure)
        self.assertIn("Starting installed JVM MySQL smoke", failure.stdout)
        self.assertIn("Installed JVM MySQL smoke failed", failure.stderr)
        self.assertFalse(summary.exists())

        env["FAKE_SMOKE_STATUS"] = "0"
        success = run_smoke()
        self.assertEqual(0, success.returncode, success)
        self.assertEqual(b"candidate bytes", self.marker.read_bytes())
        self.assertIn("PASSED real MySQL", summary.read_text())


if __name__ == "__main__":
    unittest.main()
