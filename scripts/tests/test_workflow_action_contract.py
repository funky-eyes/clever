"""Static GitHub Actions Node 24 and release-trigger policy guards.

All checks are stdlib-only, so the regular GraalVM 25 JVM CI can run them without
downloading an action or building a Native Image.
"""

from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = ROOT / ".github" / "workflows"
CHECKOUT = "d23441a48e516b6c34aea4fa41551a30e30af803"
CACHE = "0400d5f644dc74513175e3cd8d07132dd4860809"
UPLOAD = "b7c566a772e6b6bfb58ed0dc250532a479d7789f"
DOWNLOAD = "37930b1c2abaa49bbe596cd826c3c89aef350131"
GRAALVM = "27b360dbb857524eaf0b4c4cef364d38e5b4f173"
CODECOV = "303a32d7a59b442fa8d48b6a1cc6825c09c847a5"
EXPECTED_ACTIONS = {
    "actions/checkout": CHECKOUT,
    "actions/cache": CACHE,
    "actions/upload-artifact": UPLOAD,
    "actions/download-artifact": DOWNLOAD,
    "graalvm/setup-graalvm": GRAALVM,
    "codecov/codecov-action": CODECOV,
}
USE = re.compile(r"^\s*uses:\s*([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)@([^\s#]+)", re.M)


def workflow_shell_commands(workflow: str) -> list[str]:
    """Extract commands from step run blocks, joining continued shell lines."""
    commands: list[str] = []
    block = False
    pending = ""
    for line in workflow.splitlines():
        directive = re.match(r"^ {8}run:[ \t]*(.*)$", line)
        if directive:
            block = directive.group(1).strip() in ("|", "|-", "|+", ">", ">-", ">+")
            if not block and directive.group(1).strip():
                commands.append(directive.group(1).strip())
            continue
        if not block:
            continue
        if line.strip() and len(line) - len(line.lstrip(" ")) <= 8:
            if pending:
                commands.append(pending.strip())
                pending = ""
            block = False
            continue
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if stripped.endswith("\\"):
            pending += stripped[:-1].rstrip() + " "
        else:
            commands.append(pending + stripped)
            pending = ""
    if pending:
        commands.append(pending.strip())
    return commands


def native_build_invocations(workflow: str) -> list[str]:
    """Reject actual native commands without confusing permission inventories."""
    forbidden = re.compile(
        r"^(?:(?:[A-Za-z_][A-Za-z_0-9]*=[^ ]+)[ ]+)*"
        r"(?:(?:(?:bash|sh)[ ]+)?(?:\./)?scripts/build-native\.sh(?=[ ;]|$)"
        r"|(?:mvn|\./mvnw)[ ]+.*(?:^|[ ])-P(?:native(?:[, ]|$)|[^ ]*,native(?:[, ]|$)))"
    )
    return [cmd for cmd in workflow_shell_commands(workflow) if forbidden.search(cmd)]


class WorkflowActionIntegrityTest(unittest.TestCase):
    def test_release_candidate_cross_factory_tests_have_distinct_created_databases(self):
        for name in ("jvm-release-candidate.yml", "release-candidate.yml"):
            with self.subTest(workflow=name):
                text = (WORKFLOWS / name).read_text()
                test_step = text.index("- name: Run full JVM and real-database acceptance suite")
                commands = workflow_shell_commands(text[:test_step])
                for engine, program in (("POSTGRES", "psql"), ("MYSQL", "mysql")):
                    prefix = f"CLEVER_TEST_{engine}_"
                    urls = []
                    for key in ("URL", "SECOND_URL"):
                        match = re.search(r"^      " + prefix + key + r": (\S+)$", text, re.M)
                        self.assertIsNotNone(match, prefix + key)
                        value = match.group(1)
                        self.assertTrue(value.startswith("jdbc:"))
                        urls.append(urlsplit(value.removeprefix("jdbc:")))
                    primary, secondary = urls
                    self.assertEqual((primary.scheme, primary.hostname, primary.port, primary.query),
                                     (secondary.scheme, secondary.hostname, secondary.port, secondary.query))
                    self.assertNotEqual(primary.path, secondary.path)
                    database = secondary.path.removeprefix("/")
                    self.assertRegex(database, r"^[a-z][a-z0-9_]*$")
                    service = "postgres" if engine == "POSTGRES" else "mysql"
                    service_command = 'docker exec "${{ job.services.' + service + '.id }}" ' + program + ' '
                    creation = [cmd for cmd in commands
                                if cmd.startswith(service_command)
                                and f"CREATE DATABASE {database}" in cmd]
                    self.assertEqual(len(creation), 1, f"{name}: {engine} secondary database")
                    self.assertNotRegex(creation[0], r"(?i)\bDROP\s+DATABASE\b")

    def test_native_compilation_excludes_non_postgresql_database_drivers(self):
        ns = {"m": "http://maven.apache.org/POM/4.0.0"}
        root = ET.parse(ROOT / "core/pom.xml").getroot()
        profiles = {profile.findtext("m:id", namespaces=ns): profile
                    for profile in root.findall("m:profiles/m:profile", ns)}
        for profile_id in ("native", "release-aot"):
            enabled = profiles[profile_id].find(
                "m:build/m:plugins/m:plugin[m:artifactId='native-maven-plugin']", ns)
            self.assertIsNotNone(enabled, profile_id)
            self.assertEqual("true", enabled.findtext("m:extensions", namespaces=ns))
            self.assertIsNone(enabled.find("m:configuration", ns))
        plugin = next(item for item in root.findall("m:build/m:pluginManagement/m:plugins/m:plugin", ns)
                      if item.findtext("m:artifactId", namespaces=ns) == "native-maven-plugin")
        exclusions = {(item.findtext("m:groupId", namespaces=ns),
                       item.findtext("m:artifactId", namespaces=ns))
                      for item in plugin.findall("m:configuration/m:exclusions/m:exclusion", ns)}
        self.assertIn(("com.mysql", "mysql-connector-j"), exclusions)
        self.assertIn(("com.h2database", "h2"), exclusions)
        self.assertNotIn(("org.postgresql", "postgresql"), exclusions)
        self.assertEqual("${project.build.outputDirectory}",
                         plugin.findtext("m:configuration/m:classesDirectory", namespaces=ns))

    def workflows(self):
        return sorted(WORKFLOWS.glob("*.yml"))

    def test_all_action_uses_are_pinned_to_reviewed_full_commit(self):
        paths = self.workflows()
        self.assertEqual(
            {
                "docker-quickstart.yml",
                "graalvm-jvm.yml",
                "jvm-release-candidate.yml",
                "native-image.yml",
                "portable-jvm.yml",
                "release-candidate.yml",
                "spotless-check.yml",
                "storage-matrix.yml",
                "validate-resource-policy-041.yml",
            },
            {path.name for path in paths},
            "review new/removed workflows before extending action policy",
        )
        for path in paths:
            content = path.read_text()
            uses = list(USE.findall(content))
            self.assertTrue(uses, path.name)
            for action, revision in uses:
                with self.subTest(workflow=path.name, action=action):
                    self.assertIn(action, EXPECTED_ACTIONS)
                    self.assertRegex(revision, r"^[0-9a-f]{40}$")
                    self.assertEqual(EXPECTED_ACTIONS[action], revision)

    def test_every_checkout_disables_persisted_credentials(self):
        for path in self.workflows():
            with self.subTest(workflow=path.name):
                content = path.read_text()
                checkouts = content.split(f"uses: actions/checkout@{CHECKOUT}")[1:]
                expected = {"graalvm-jvm.yml": 3, "storage-matrix.yml": 2,
                            "jvm-release-candidate.yml": 2, "release-candidate.yml": 2}.get(path.name, 1)
                self.assertEqual(expected, len(checkouts))
                for checkout in checkouts:
                    options = checkout.split("\n      - name:", 1)[0]
                    self.assertIn("persist-credentials: false", options)

    def test_build_and_test_jobs_wait_for_spotless(self):
        entrypoints = {
            "graalvm-jvm.yml": ("jvm", "storage"),
            "jvm-release-candidate.yml": ("jvm-candidate",),
            "native-image.yml": ("native-image",),
            "release-candidate.yml": ("exact-candidate",),
            "validate-resource-policy-041.yml": ("validate",),
        }
        for name, gated_jobs in entrypoints.items():
            with self.subTest(workflow=name):
                source = (WORKFLOWS / name).read_text()
                job_list = re.split(r"^  ([\w-]+):\n", source.split("\njobs:\n", 1)[1], flags=re.M)
                jobs = dict(zip(job_list[1::2], job_list[2::2]))
                routine = name == "graalvm-jvm.yml"
                expected_jobs = {"spotless", *gated_jobs}
                if routine:
                    expected_jobs.update({"changes", "windows-probe"})
                    probe = jobs.get("windows-probe", "")
                    self.assertIn("    needs: [changes, spotless]", probe)
                    self.assertIn("needs.changes.outputs.installer == 'true'", probe)
                    self.assertIn("inputs.suite != 'storage'", probe)
                    self.assertIn("runs-on: windows-2025", probe)
                    self.assertIn("scripts/tests/check_compact_object_headers.py", probe)
                    self.assertNotIn("continue-on-error", probe)
                if routine or name.endswith("release-candidate.yml"):
                    expected_jobs.add("portable")
                    portable = jobs.get("portable", "")
                    self.assertIn("    needs: " + gated_jobs[0] + "\n", portable)
                    self.assertIn("uses: ./.github/workflows/portable-jvm.yml", portable)
                    self.assertIn("outputs.launcher_artifact", portable)
                    self.assertNotIn("continue-on-error", portable)
                    self.assertNotIn("-jvm-linux-amd64", source)
                    self.assertNotIn("-$runtime-linux-amd64", source)
                self.assertEqual(expected_jobs, jobs.keys())
                self.assertIn("    uses: ./.github/workflows/spotless-check.yml\n", jobs["spotless"])
                if routine:
                    self.assertIn("    needs: changes\n", jobs["spotless"])
                    self.assertIn("    if: needs.changes.outputs.docs_only != 'true'\n", jobs["spotless"])
                    self.assertIn("docs_only: ${{ steps.detect.outputs.docs_only }}", jobs["changes"])
                    self.assertIn("fetch-depth: 0", jobs["changes"])
                    self.assertIn("run: python3 scripts/ci_docs_only.py", jobs["changes"])
                    self.assertIn("test_ci_docs_only.py", jobs["changes"])
                    self.assertNotRegex(jobs["changes"], r"(?m)^    (if|continue-on-error):")
                    self.assertNotRegex(jobs["spotless"], r"(?m)^    continue-on-error:")
                else:
                    self.assertNotRegex(jobs["spotless"], r"(?m)^    (if|continue-on-error):")
                for job in gated_jobs:
                    if routine:
                        self.assertIn("    needs: [changes, spotless]\n", jobs[job])
                        excluded = "storage" if job == "jvm" else "jvm"
                        self.assertIn("    if: needs.changes.outputs.docs_only != 'true'"
                                      f" && inputs.suite != '{excluded}'\n", jobs[job])
                    else:
                        self.assertIn("    needs: spotless\n", jobs[job])
                    self.assertNotRegex(jobs[job], r"(?m)^    if:.*\b(always|cancelled|failure)\(")
                if name.endswith("release-candidate.yml"):
                    ref = "ref: ${{ inputs.expected_sha || github.sha }}\n"
                    self.assertIn(ref, jobs["spotless"])
                    self.assertIn(ref, jobs[gated_jobs[0]])

    def test_spotless_runs_once_on_the_routine_ci_triggers(self):
        routine = (WORKFLOWS / "graalvm-jvm.yml").read_text()
        spotless = (WORKFLOWS / "spotless-check.yml").read_text()
        storage = (WORKFLOWS / "storage-matrix.yml").read_text()
        bases = "[main, feat/dual-jvm-aot-distribution]"
        self.assertIn(f"    branches: {bases}\n", routine)
        self.assertIn(f"    branches-ignore: {bases}\n", spotless)
        self.assertIn("  push:\n    branches: [main]\n", routine)
        self.assertNotIn("\n  push:", spotless)
        self.assertIn("    uses: ./.github/workflows/storage-matrix.yml\n", routine)
        self.assertIn("\non:\n  workflow_call:\n\n", storage)
        self.assertIn("  workflow_call:\n", spotless)
        self.assertIn("          ref: ${{ inputs.ref }}\n", spotless)
        self.assertIn("        run: mvn -B -ntp spotless:check\n", spotless)

    def test_storage_matrix_parallel_jobs_keep_the_required_aggregate(self):
        storage = (WORKFLOWS / "storage-matrix.yml").read_text()
        jobs = dict(re.findall(r"(?ms)^  ([a-z][a-z0-9-]*):\n(.*?)(?=^  [a-z][a-z0-9-]*:\n|\Z)", storage))
        runtime = jobs["runtime-acceptance"]
        snapshot = jobs["snapshot-contracts"]
        aggregate = jobs["cross-database"]
        self.assertNotRegex(runtime, r"(?m)^    needs:")
        self.assertNotRegex(snapshot, r"(?m)^    needs:")
        for job in (runtime, snapshot):
            self.assertIn("postgres:16", job)
            self.assertIn("mysql:8.4", job)
        self.assertIn("Run real PostgreSQL and MySQL acceptance tests", runtime)
        self.assertIn("Smoke packaged JVM JAR on real MySQL", runtime)
        azure = '"$CLEVER_SMOKE_PYTHON" scripts/smoke_llm_azure.py core/target/clever-core-*.jar'
        self.assertEqual(1, storage.count(azure))
        self.assertIn(azure, runtime)
        self.assertLess(runtime.index("openai=="), runtime.index(azure))
        self.assertNotIn("Verify snapshot and OAuth contracts on both databases", runtime)
        self.assertEqual(1, storage.count("Verify snapshot and OAuth contracts on both databases"))
        self.assertIn("Verify snapshot and OAuth contracts on both databases", snapshot)
        self.assertIn("if passed != methods or len(cases) != len(methods)", snapshot)
        self.assertIn("needs: [runtime-acceptance, snapshot-contracts]", aggregate)
        self.assertIn("if: ${{ always() }}", aggregate)
        self.assertIn('test "$RUNTIME_RESULT" = success && test "$SNAPSHOT_RESULT" = success', aggregate)

    def test_chat_storage_matrix_checks_every_screening_backend_on_both_databases(self):
        runtime = (WORKFLOWS / "storage-matrix.yml").read_text().split("  snapshot-contracts:", 1)[0]
        methods = re.findall(r"LlmChatExtensionsHttpTest#([a-zA-Z+]+)", runtime)
        self.assertEqual(len(methods), 1)
        expected = {engine + suffix for engine in ("postgres", "mysql")
                    for suffix in ("", "OpenAi", "Lakera", "Presidio", "Custom")}
        self.assertCountEqual(methods[0].split("+"), expected)
        verification = runtime.split("Verify Chat, usage", 1)[1].split("      # Only", 1)[0]
        self.assertIn("('OpenAi', 'Lakera', 'Presidio', 'Custom')", verification)
        self.assertIn("if passed != expected or len(cases) != len(expected)", verification)

    def test_llm_snapshot_contracts_run_once_and_require_both_database_reports(self):
        storage = (WORKFLOWS / "storage-matrix.yml").read_text()
        snapshot = storage.split("  snapshot-contracts:", 1)[1].split("  cross-database:", 1)[0]
        self.assertIn("CLEVER_SNAPSHOT_ISOLATED_DB: 'true'", snapshot)
        for suite in ("LlmHttpPluginCrossDatabaseTest", "LlmCooldownHttpCrossDatabaseTest"):
            with self.subTest(suite=suite):
                selector = f"{suite}#postgres+mysql"
                self.assertEqual(1, storage.count(selector))
                self.assertIn(selector, snapshot)
                self.assertIn(f"'{suite}': {{'postgres', 'mysql'}}", snapshot)

    def test_only_reviewed_workflows_upload_artifacts(self):
        for name in ("native-image.yml", "graalvm-jvm.yml"):
            with self.subTest(workflow=name):
                text = (WORKFLOWS / name).read_text()
                expected = 2 if name == "graalvm-jvm.yml" else 1
                self.assertEqual(expected, text.count(f"uses: actions/upload-artifact@{UPLOAD}"))
        for name in ("storage-matrix.yml", "validate-resource-policy-041.yml"):
            self.assertNotIn("actions/upload-artifact", (WORKFLOWS / name).read_text())

    def test_portable_smoke_reuses_one_archive_on_native_hosts(self):
        workflow = (WORKFLOWS / "portable-jvm.yml").read_text()
        self.assertIn("workflow_call:", workflow)
        for runner in ("ubuntu-24.04", "macos-15", "windows-2025"):
            self.assertIn(runner, workflow)
        self.assertIn("artifact-ids: ${{ inputs.artifact }}", workflow)
        self.assertIn("scripts/tests/check_portable_jvm.py", workflow)
        self.assertIn("version: '25.4'", workflow)
        for unexpected in ("mvn ", "continue-on-error", "build-native", "upload-artifact@"):
            self.assertNotIn(unexpected, workflow)

    def test_release_workflows_use_read_only_artifact_storage(self):
        for name in ("jvm-release-candidate.yml", "release-candidate.yml"):
            with self.subTest(workflow=name):
                source = (WORKFLOWS / name).read_text()
                self.assertIn("permissions:\n  contents: read\n\n", source)
                self.assertNotIn("contents: write", source)
                self.assertNotIn("GH_TOKEN:", source)
                self.assertNotIn("gh release", source)
                self.assertNotIn("git/refs", source)
                self.assertNotIn("git tag", source)
                self.assertNotIn("scripts/preserve_third_party_audit.sh", source)
                self.assertEqual(2, source.count(f"uses: actions/upload-artifact@{UPLOAD}"))
                self.assertEqual(2, source.count(f"uses: actions/download-artifact@{DOWNLOAD}"))
                self.assertEqual(2, source.count("if-no-files-found: error"))
                self.assertEqual(2, source.count("retention-days: 14"))
                for artifact in ("candidate_artifact", "audit_artifact"):
                    self.assertIn(
                        "artifact-ids: ${{ steps." + artifact + ".outputs.artifact-id }}", source)

    def test_native_build_cannot_be_triggered_by_development_push_or_pr(self):
        native = (WORKFLOWS / "native-image.yml").read_text()
        self.assertIn("  workflow_dispatch:", native)
        self.assertNotIn("  pull_request:", native)
        self.assertNotIn("  push:", native)

        release = (WORKFLOWS / "release-candidate.yml").read_text()
        self.assertIn("  push:\n    tags:\n      - 'rc-*'", release)
        self.assertNotIn("  pull_request:", release)
        self.assertNotIn("    branches:", release)
        for name in ("graalvm-jvm.yml", "storage-matrix.yml"):
            content = (WORKFLOWS / name).read_text()
            self.assertEqual([], native_build_invocations(content),
                             f"{name}: Native compilation cannot run on PR/main push")

    def test_script_executable_mode_inventory_is_not_native_invocation(self):
        # The regular JVM workflow lists Native scripts only to check 100755.
        workflow = (WORKFLOWS / "graalvm-jvm.yml").read_text()
        self.assertIn("scripts/build-native.sh", workflow)
        self.assertEqual([], native_build_invocations(workflow))
        mode_list = ("      - name: Verify script permissions\n"
                     "        run: |\n"
                     "          for script in \\\n"
                     "            scripts/build-native.sh \\\n"
                     "            scripts/smoke-native.sh; do\n"
                     "            test -x \"$script\"\n"
                     "          done\n")
        self.assertEqual([], native_build_invocations(mode_list))

    def test_real_native_build_commands_are_still_rejected(self):
        examples = (
            "./scripts/build-native.sh",
            "sh ./scripts/build-native.sh",
            "bash scripts/build-native.sh",
            "mvn -B -ntp -Pnative package",
            "mvn -B -ntp \\\n            -Pnative package",
            "./mvnw -B -Pnative package",
            "CLEVER_REUSE_JVM_TEST_OUTPUT=1 ./scripts/build-native.sh",
            "mvn -B -ntp -Pfoo,native package",
        )
        for command in examples:
            with self.subTest(command=command):
                workflow = "      - name: Forbidden Native build\n        run: |\n          " + command + "\n"
                self.assertTrue(native_build_invocations(workflow))


    def test_jvm_commands_and_mentions_do_not_execute_native(self):
        examples = (
            'echo "scripts/build-native.sh"',
            'mode=$(git ls-files --stage -- scripts/build-native.sh)',
            'mvn -B -ntp test',
            'python3 scripts/check-native-transport-dependencies.py',
        )
        for command in examples:
            with self.subTest(command=command):
                workflow = "      - name: Static check\n        run: |\n          " + command + "\n"
                self.assertEqual([], native_build_invocations(workflow))

    def test_release_verifier_runs_before_exact_candidate_upload(self):
        workflow = (WORKFLOWS / "release-candidate.yml").read_text()
        verifier = "      - name: Verify exact RC artifacts and provenance"
        upload = "      - name: Upload verified JVM and AOT candidate artifact"
        self.assertIn(verifier, workflow)
        self.assertLess(workflow.index(verifier), workflow.index(upload))
        self.assertIn("scripts/verify_release_artifacts.py", workflow)
        self.assertIn('--netty-version "$NETTY_VERSION"', workflow)
        self.assertIn("netty_version=$NETTY_VERSION", workflow)
        self.assertIn("steps.candidate.outputs.netty_version", workflow)
        self.assertEqual(1, workflow.count("python3 scripts/check-native-transport-dependencies.py"))
        self.assertLess(
            workflow.index("python3 scripts/check-native-transport-dependencies.py"),
            workflow.index("      - name: Run full JVM and real-database acceptance suite"),
        )
        self.assertIn("release-candidate.txt \\", workflow)
        self.assertIn("actions/download-artifact@", workflow)
        self.assertIn('diff -qr candidate-upload "$RUNNER_TEMP/native-downloaded"', workflow)
        # Native RC checksum file covers the two deployable tarballs as well
        # as raw evidence. Validate it both locally and after artifact download.
        self.assertIn(") >> release-artifacts/release-checksums.sha256", workflow)
        self.assertIn('"clever-$EXPECTED_VERSION-jvm.tar.gz"', workflow)
        self.assertIn('"clever-$EXPECTED_VERSION-aot-linux-amd64.tar.gz"', workflow)
        self.assertIn("--distributions-dir dist-artifacts", workflow)
        self.assertIn('--distributions-dir "$RUNNER_TEMP/native-downloaded"', workflow)
        self.assertLess(
            workflow.index("Prepare verified JVM and AOT archives for Native smoke"),
            workflow.index("Record exact candidate identity and checksums"),
        )

    def test_release_candidate_keeps_jvm_and_native_runtime_smoke_gates(self):
        release = (WORKFLOWS / "release-candidate.yml").read_text()
        ordered_steps = (
            "Verify exact SHA and frozen release version",
            "Run full JVM and real-database acceptance suite",
            "Smoke packaged JVM artifact on GraalVM 25",
            "Build exact Native Image",
            "Smoke Native Image against fresh PostgreSQL",
            "Verify exact RC artifacts and provenance",
            "Assemble and verify JVM and AOT deployment distributions",
            "Upload verified JVM and AOT candidate artifact",
            "Download verified JVM and AOT candidate artifact",
            "Verify downloaded six-file JVM and AOT candidate artifact",
        )
        positions = [release.index("      - name: " + name) for name in ordered_steps]
        self.assertEqual(sorted(positions), positions)

        def step(name):
            marker = "      - name: " + name + "\n"
            self.assertEqual(1, release.count(marker), name)
            body = release.split(marker, 1)[1].split("\n      - name:", 1)[0]
            self.assertRegex(body, r"(?m)^ {8}(?:run|uses):")
            self.assertNotRegex(body, r"(?m)^ {8}(?:if|continue-on-error):",
                                f"{name} must be a required release gate")
            return body

        for name in ordered_steps:
            step(name)
        self.assertIn("mvn -B -ntp test",
                      step("Run full JVM and real-database acceptance suite"))

        jvm_smoke = step("Smoke packaged JVM artifact on GraalVM 25")
        self.assertIn('./scripts/smoke-native.sh "$jvm_launcher"', jvm_smoke)
        for required in (
            "CLEVER_SMOKE_RUNTIME: jvm",
            "CLEVER_DB_DIALECT: mysql",
            "clever_release_jvm",
            "CLEVER_HTTP3_ENABLED: 'true'",
            "CLEVER_SMOKE_HTTP3_PORT: '18443'",
            "CLEVER_SMOKE_SESSION_LOGIN: 'true'",
            "CLEVER_SMOKE_LOCAL_TOOL: 'true'",
        ):
            self.assertIn(required, jvm_smoke)
        self.assertNotIn("python3 scripts/smoke_session_auth.py", jvm_smoke)
        self.assertNotIn("scripts/smoke_http3.py", jvm_smoke)

        build = step("Build exact Native Image")
        self.assertIn("run: ./scripts/build-native.sh", build)
        self.assertIn("CLEVER_REUSE_JVM_TEST_OUTPUT: '1'", build)

        native_smoke = step("Smoke Native Image against fresh PostgreSQL")
        self.assertIn('./scripts/smoke-native.sh "$launcher"', native_smoke)
        self.assertIn("CLEVER_SMOKE_DISTRIBUTION: 'true'", native_smoke)
        self.assertLess(release.index("Prepare verified JVM and AOT archives for Native smoke"),
                        release.index("Smoke Native Image against fresh PostgreSQL"))
        for required in (
            "CLEVER_DB_DIALECT: postgresql",
            "CLEVER_HTTP3_ENABLED: 'true'",
            "CLEVER_SMOKE_HTTP3_PORT: '8443'",
            "CLEVER_SMOKE_SESSION_LOGIN: 'true'",
            "CLEVER_SMOKE_LOCAL_TOOL: 'true'",
        ):
            self.assertIn(required, native_smoke)

        evidence = step("Verify exact RC artifacts and provenance")
        self.assertIn("scripts/verify_release_artifacts.py", evidence)
        upload = step("Upload verified JVM and AOT candidate artifact")
        self.assertIn(f"uses: actions/upload-artifact@{UPLOAD}", upload)
        self.assertIn("path: candidate-upload/", upload)
        self.assertIn("compression-level: 0", upload)
        downloaded = step("Verify downloaded six-file JVM and AOT candidate artifact")
        self.assertIn("scripts/verify_release_artifacts.py", downloaded)
        self.assertIn("distribution/package.py verify", downloaded)
        distro = step("Assemble and verify JVM and AOT deployment distributions")
        self.assertIn('for runtime in jvm aot', distro)
        self.assertIn("distribution/package.py verify", distro)

    def test_release_smoke_credentials_are_masked_and_unique_per_run(self):
        import base64
        import os
        import subprocess
        import tempfile
        import textwrap

        workflow = (WORKFLOWS / "release-candidate.yml").read_text()
        marker = "      - name: Prepare ephemeral release smoke credentials\n"
        self.assertEqual(1, workflow.count(marker))
        self.assertLess(workflow.index(marker), workflow.index("      - name: Smoke packaged JVM artifact"))
        self.assertNotRegex(workflow, r"(?m)^ {10}CLEVER_(?:MANAGEMENT_BOOTSTRAP_TOKEN|QUIC_TOKEN_SECRET):")
        section = workflow.split(marker, 1)[1].split("\n      - name:", 1)[0]
        shell = textwrap.dedent(section.split("        run: |\n", 1)[1])
        self.assertIn("openssl rand -base64 32", shell)
        self.assertIn("openssl rand -hex 32", shell)
        self.assertIn('echo "::add-mask::$value"', shell)
        self.assertIn(">> \"$GITHUB_ENV\"", shell)

        names = {"CLEVER_JWT_SECRET", "CLEVER_BOOTSTRAP_ADMIN_PASSWORD",
                 "CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN", "CLEVER_QUIC_TOKEN_SECRET"}
        runs = []
        with tempfile.TemporaryDirectory() as directory:
            for index in range(2):
                env_file = Path(directory) / f"run-{index}.env"
                env = os.environ.copy()
                env["GITHUB_ENV"] = str(env_file)
                completed = subprocess.run(
                    ["bash", "-c", shell], env=env, capture_output=True,
                    text=True, timeout=6, check=False,
                )
                self.assertEqual(0, completed.returncode, completed.stderr)
                entries = [line.split("=", 1) for line in env_file.read_text().splitlines()]
                values = dict(entries)
                self.assertEqual(len(names), len(entries))
                self.assertEqual(names, set(values))
                self.assertRegex(values["CLEVER_JWT_SECRET"], r"^[0-9a-f]{64}$")
                self.assertRegex(values["CLEVER_BOOTSTRAP_ADMIN_PASSWORD"], r"^[0-9a-f]{48}$")
                self.assertRegex(values["CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN"], r"^[0-9a-f]{64}$")
                self.assertEqual(32, len(base64.b64decode(
                    values["CLEVER_QUIC_TOKEN_SECRET"], validate=True)))
                for secret in values.values():
                    self.assertEqual(1, completed.stdout.splitlines().count("::add-mask::" + secret))
                self.assertEqual("", completed.stderr)
                runs.append(values)
        for name in names:
            self.assertNotEqual(runs[0][name], runs[1][name], name)

    def test_packaged_jvm_release_smoke_delegates_lifecycle_to_shared_gate(self):
        release = (WORKFLOWS / "release-candidate.yml").read_text()
        marker = "      - name: Smoke packaged JVM artifact on GraalVM 25\n"
        end_marker = "\n      - name: Build exact Native Image"
        self.assertEqual(1, release.count(marker))
        smoke = release.split(marker, 1)[1].split(end_marker, 1)[0]
        self.assertIn('./scripts/smoke-native.sh "$jvm_launcher"', smoke)
        self.assertIn("CLEVER_SMOKE_RUNTIME: jvm", smoke)
        self.assertIn("CLEVER_DB_DIALECT: mysql", smoke)
        self.assertIn("clever_release_jvm", smoke)
        self.assertNotIn("timeout --kill-after", smoke)
        self.assertNotIn("trap cleanup", smoke)
        self.assertNotIn("python3 scripts/smoke_session_auth.py", smoke)
        self.assertNotIn("scripts/smoke_http3.py", smoke)

        shared = (ROOT / "scripts/smoke-native.sh").read_text()
        self.assertIn('timeout --kill-after=10s "${SMOKE_DURATION}s" "$@"', shared)
        self.assertIn("trap cleanup EXIT", shared)
        self.assertIn("python3 scripts/smoke_session_auth.py", shared)
        self.assertIn("scripts/smoke_http3.py", shared)

    def test_exact_candidate_jvm_and_native_smoke_require_runtime_logback_evidence(self):
        release = (WORKFLOWS / "release-candidate.yml").read_text()
        native = (ROOT / "scripts/smoke-native.sh").read_text()
        shared = './scripts/smoke-native.sh "$jvm_launcher"'
        validator = "python3 scripts/verify_logback_startup.py"
        self.assertIn(shared, release)
        self.assertLess(release.index(shared), release.index("      - name: Build exact Native Image"))
        self.assertIn(validator, native)
        self.assertLess(native.index(validator), native.index("python3 scripts/smoke_session_auth.py"))
        self.assertIn('LOG_CHECK=$LOG', native)
        self.assertIn('LOG_CHECK="$SMOKE_LOG_DIRECTORY/clever.log"', native)
        self.assertIn('--log "$LOG_CHECK" --tcp-port "$PORT"', native)
        self.assertNotIn(validator + " || true", native)

    def test_manual_native_smoke_credentials_are_ephemeral_and_masked(self):
        import base64
        import os
        import subprocess
        import tempfile
        import textwrap

        manual = (WORKFLOWS / "native-image.yml").read_text()
        marker = "      - name: Prepare ephemeral Native smoke credentials\n"
        self.assertEqual(1, manual.count(marker))
        section = manual.split(marker, 1)[1].split("\n      - name:", 1)[0]
        names = {
            "CLEVER_JWT_SECRET",
            "CLEVER_BOOTSTRAP_ADMIN_PASSWORD",
            "CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN",
            "CLEVER_QUIC_TOKEN_SECRET",
        }
        for name in names:
            self.assertIn(name, section)
        self.assertIn('echo "::add-mask::$value"', section)
        self.assertIn("openssl rand -base64 32", section)
        self.assertIn("openssl rand -hex 32", section)
        self.assertNotIn("native-smoke-bootstrap", manual)
        self.assertNotIn("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", manual)
        self.assertNotRegex(
            manual,
            r"(?m)^ {10}CLEVER_(?:MANAGEMENT_BOOTSTRAP_TOKEN|QUIC_TOKEN_SECRET):",
        )
        shell = textwrap.dedent(section.split("        run: |\n", 1)[1])
        runs = []
        with tempfile.TemporaryDirectory() as directory:
            for index in range(2):
                env_file = Path(directory) / f"manual-run-{index}.env"
                env = os.environ.copy()
                env["GITHUB_ENV"] = str(env_file)
                completed = subprocess.run(
                    ["bash", "-c", shell], env=env,
                    capture_output=True, text=True, timeout=6, check=False,
                )
                self.assertEqual(0, completed.returncode, completed.stderr)
                entries = [line.split("=", 1) for line in env_file.read_text().splitlines()]
                values = dict(entries)
                self.assertEqual(len(names), len(entries))
                self.assertEqual(names, set(values))
                self.assertRegex(values["CLEVER_JWT_SECRET"], r"^[0-9a-f]{64}$")
                self.assertRegex(values["CLEVER_BOOTSTRAP_ADMIN_PASSWORD"], r"^[0-9a-f]{48}$")
                self.assertRegex(values["CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN"], r"^[0-9a-f]{64}$")
                self.assertEqual(
                    32, len(base64.b64decode(values["CLEVER_QUIC_TOKEN_SECRET"], validate=True)),
                )
                for secret in values.values():
                    self.assertEqual(
                        1, completed.stdout.splitlines().count("::add-mask::" + secret),
                    )
                self.assertEqual("", completed.stderr)
                runs.append(values)
        for name in names:
            self.assertNotEqual(runs[0][name], runs[1][name], name)

    def test_manual_diagnostic_binary_is_not_named_like_ga_candidate(self):
        manual = (WORKFLOWS / "native-image.yml").read_text()
        self.assertIn("name: diagnostic-only-clever-linux-amd64-native-", manual)
        self.assertNotIn("name: clever-linux-amd64-native", manual)


if __name__ == "__main__":
    unittest.main()
