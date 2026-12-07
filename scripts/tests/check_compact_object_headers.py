"""Real Java 25 launcher acceptance; invoked explicitly by JVM CI."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]


def main():
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        for name in ("bin", "meta", "conf", "lib"):
            (root / name).mkdir()
        launcher = root / "bin/clever"
        shutil.copy2(ROOT / "distribution/bin/clever", launcher)
        (root / "meta/runtime").write_text("jvm\n")
        source = root / "Probe.java"
        source.write_text("""
import java.lang.management.ManagementFactory;
import com.sun.management.HotSpotDiagnosticMXBean;
public class Probe {
    public static void main(String[] args) throws Exception {
        var bean = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        System.out.println("compact=" + bean.getVMOption("UseCompactObjectHeaders").getValue());
    }
}
""")
        subprocess.run(["javac", str(source)], check=True)
        subprocess.run(["jar", "--create", "--file", str(root / "lib/clever-core.jar"),
                        "--main-class", "Probe", "-C", str(root), "Probe.class"], check=True)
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
                print(gc, value, expected)
        result = subprocess.run([str(launcher), "run"],
                                env=dict(env, CLEVER_JVM_COMPACT_OBJECT_HEADERS="invalid"),
                                capture_output=True, text=True, timeout=30)
        assert result.returncode == 2 and "must be true or false" in result.stderr, result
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
