"""Build JVM smoke command with a user-provided, independently licensed MySQL driver.

No driver is fetched or copied into Clever release artifacts.
"""
from __future__ import annotations

import os
from pathlib import Path


def jvm_command(jar: Path) -> list[str]:
    executable = str(jar.resolve())
    driver = os.environ.get("CLEVER_MYSQL_DRIVER_JAR", "")
    if not driver:
        return ["java", "-jar", executable]
    path = Path(driver)
    if (not path.is_absolute() or ":" in driver or "\n" in driver or "\r" in driver
            or path.is_symlink() or not path.is_file() or not path.stat().st_size
            or not os.access(path, os.R_OK) or path.suffix != ".jar"):
        raise ValueError("CLEVER_MYSQL_DRIVER_JAR must be an existing non-symlink absolute readable .jar file")
    return ["java", "-cp", executable + ":" + driver,
            "icu.funkye.clever.CleverApplication"]
