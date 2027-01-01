"""Real Java 25 launcher acceptance; invoked explicitly by JVM CI."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[2]


def main():
    with tempfile.TemporaryDirectory(prefix="Clever probe ") as tmp:
        root = Path(tmp)
        for name in ("bin", "meta", "conf", "lib", "libs"):
            (root / name).mkdir()
        windows = os.name == "nt"
        launcher = root / "bin" / ("clever.cmd" if windows else "clever")
        for script in (("clever.cmd", "clever.ps1") if windows else ("clever",)):
            shutil.copy2(ROOT / "distribution/bin" / script, root / "bin" / script)
        (root / "meta/runtime").write_text("jvm\n")
        source = root / "CleverApplication.java"
        source.write_text("""
package icu.funkye.clever;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import com.sun.management.HotSpotDiagnosticMXBean;
public class CleverApplication {
    public static void main(String[] args) throws Exception {
        var bean = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        String value = bean.getVMOption("UseCompactObjectHeaders").getValue();
        String output = System.getenv("CLEVER_TEST_PROBE_OUTPUT");
        if (output != null) {
            Files.writeString(Path.of(output), ProcessHandle.current().pid() + " " + value);
            Thread.sleep(Long.MAX_VALUE);
        }
        System.out.println("compact=" + value);
    }
}
""")
        subprocess.run(["javac", "-d", str(root), str(source)], check=True)
        subprocess.run(["jar", "--create", "--file", str(root / "lib/clever-core.jar"),
                        "--main-class", "icu.funkye.clever.CleverApplication",
                        "-C", str(root), "icu/funkye/clever/CleverApplication.class"], check=True)
        env = dict(os.environ)
        for key in list(env):
            if key.startswith("CLEVER_") or key in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
                env.pop(key)
        env.update(CLEVER_LOG_HOME=str(root / "app-logs"), CLEVER_JVM_XMS="128m",
                   CLEVER_JVM_XMX="256m", CLEVER_JAVA=shutil.which("java"))
        for gc in ("G1", "Parallel", "Serial", "ZGC"):
            for value in (None, "true", "false"):
                settings = dict(env, CLEVER_JVM_GC=gc)
                if value is not None:
                    settings["CLEVER_JVM_COMPACT_OBJECT_HEADERS"] = value
                result = subprocess.run([str(launcher), "run"], env=settings,
                                        capture_output=True, text=True, timeout=30, check=True)
                expected = "compact=" + (value or "true")
                assert expected in result.stdout.splitlines(), (gc, value, result.stdout, result.stderr)
                print(gc, value, expected, flush=True)
        result = subprocess.run([str(launcher), "run"],
                                env=dict(env, CLEVER_JVM_COMPACT_OBJECT_HEADERS="invalid"),
                                capture_output=True, text=True, timeout=30)
        assert result.returncode == 2 and "must be true or false" in result.stderr, result
        if windows or sys.platform.startswith("linux"):
            probe_output = root / "background-probe"
            background_env = dict(env, CLEVER_TEST_PROBE_OUTPUT=str(probe_output))

            def lifecycle(command, settings):
                # A background JVM must release the caller's pipes. On Windows,
                # run() can wait indefinitely while draining them after a timeout.
                print(f"Checking {command} with captured output", flush=True)
                proc = subprocess.Popen([str(launcher), command], env=settings,
                                        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
                try:
                    out, err = proc.communicate(timeout=40)
                except subprocess.TimeoutExpired:
                    if proc.poll() is None:
                        proc.kill()
                        proc.wait(timeout=10)
                    else:
                        raise AssertionError(f"{command} exited but the JVM retained the output pipes")
                    raise
                assert proc.returncode == 0, (command, out, err)

            def assert_probe(expected):
                pid = (root / "run/clever.pid").read_text().split()[0]
                deadline = time.monotonic() + 10
                while time.monotonic() < deadline:
                    if probe_output.exists() and probe_output.read_text() == f"{pid} {expected}":
                        break
                    time.sleep(0.05)
                else:
                    raise AssertionError(f"background JVM did not report {pid} {expected}")
                lifecycle("status", background_env)
                return pid

            try:
                lifecycle("start", background_env)
                first_pid = assert_probe("true")
                if windows:
                    # Keep the PID live while testing both other identity fields independently.
                    state = root / "run/clever.pid"
                    original = state.read_bytes()
                    pid, stamp, marker = original.decode().split()
                    changed = ("0" if marker[0] != "0" else "1") + marker[1:]
                    for invalid in (f"{pid} 0 {marker}", f"{pid} {stamp} {changed}"):
                        try:
                            state.write_text(invalid)
                            rejected = subprocess.run([str(launcher), "stop"], env=background_env,
                                                      capture_output=True, text=True, timeout=15)
                            assert rejected.returncode == 3, rejected
                        finally:
                            state.write_bytes(original)
                        lifecycle("status", background_env)
                    # Exercise the external driver classpath with spaces on restart.
                    subprocess.run(["jar", "--create", "--file", str(root / "libs/extra driver.jar"),
                                    "-C", str(root), "meta/runtime"], check=True)
                disabled_env = dict(background_env, CLEVER_JVM_COMPACT_OBJECT_HEADERS="false")
                lifecycle("restart", disabled_env)
                assert assert_probe("false") != first_pid
                lifecycle("stop", disabled_env)
                stopped = subprocess.run([str(launcher), "status"], env=disabled_env,
                                         capture_output=True, text=True, timeout=10)
                assert stopped.returncode == 3, stopped
                print(f"{sys.platform} background start, restart, status and stop passed")
            finally:
                subprocess.run([str(launcher), "stop"], env=background_env,
                               capture_output=True, text=True, timeout=40)
        if windows:
            return  # The POSIX AOT launcher is checked on Linux.
        (root / "meta/runtime").write_text("aot\n")
        native = root / "bin/clever-server"
        native.write_text('#!/bin/sh\nprintf "%s\\n" "$@"\n')
        native.chmod(0o700)
        result = subprocess.run([str(launcher), "run"],
                                env=dict(env, CLEVER_JVM_COMPACT_OBJECT_HEADERS="invalid"),
                                capture_output=True, text=True, timeout=30, check=True)
        assert "UseCompactObjectHeaders" not in result.stdout, result


if __name__ == "__main__":
    main()
