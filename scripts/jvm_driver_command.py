"""Build JVM smoke command with operator-provided JDBC drivers.

Extracted distributions auto-load libs/*.jar; a CI-only explicit driver
path remains supported. No driver is fetched or bundled in release artifacts.
"""
from __future__ import annotations

import os
from pathlib import Path


def jvm_command(jar: Path) -> list[str]:
    executable = str(jar.resolve())
    driver = os.environ.get("CLEVER_MYSQL_DRIVER_JAR", "")
    if not driver:
        # When running an extracted distribution, the adjacent operator-only
        # libs directory is auto-loaded just like the packaged POSIX launcher.
        # A Maven target/*.jar used by CI has no implicit external folder.
        extras = jar.resolve().parent.parent / "libs" if (
            jar.name == "clever-core.jar" and jar.resolve().parent.name == "lib") else None
        if extras is not None and (extras.exists() or extras.is_symlink()):
            if extras.is_symlink() or not extras.is_dir() or extras.stat().st_mode & 0o022:
                raise ValueError("libs must be a real non-writable directory")
            jars = sorted(extras.glob("*.jar"))
            if any(p.is_symlink() or not p.is_file() or not p.stat().st_size
                   or not os.access(p, os.R_OK) or p.stat().st_mode & 0o022
                   or ":" in str(p) for p in jars):
                raise ValueError("libs must contain only safe readable nonempty regular .jar files")
            if jars:
                return ["java", "-cp", executable + ":" + ":".join(str(p) for p in jars),
                        "icu.funkye.clever.CleverApplication"]
        return ["java", "-jar", executable]
    path = Path(driver)
    if (not path.is_absolute() or ":" in driver or "\n" in driver or "\r" in driver
            or path.is_symlink() or not path.is_file() or not path.stat().st_size
            or not os.access(path, os.R_OK) or path.suffix != ".jar"):
        raise ValueError("CLEVER_MYSQL_DRIVER_JAR must be an existing non-symlink absolute readable .jar file")
    return ["java", "-cp", executable + ":" + driver,
            "icu.funkye.clever.CleverApplication"]
