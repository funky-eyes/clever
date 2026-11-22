#!/usr/bin/env python3
"""Require the real Logback ConsoleAppender startup record in release smoke.

A healthy HTTP listener by itself cannot prove that GraalVM successfully
configured Logback. This stdlib-only gate checks the exact configured logging
layout rather than accepting an unformatted stdout diagnostic or NOP logger.
"""

import argparse
from pathlib import Path
import re
import sys
import time


STARTUP = re.compile(
    r"(?m)^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2},\d{3} "
    r"INFO\s+\[[^\]\r\n]+\] "
    r"(?:[A-Za-z_$][A-Za-z0-9_$]*\.)*CleverApplication - "
    r"Clever started: tcpPort=(\d+), http3Port=(disabled|\d+), "
    r"workerThreads=(\d+), protocol=2026-07-28, "
    r"storage=[^,/\r\n]+/[^,\r\n]+, management=bootstrap-token\r?$"
)


def has_logback_startup(content: str, tcp_port: int) -> bool:
    for match in STARTUP.finditer(content):
        if (int(match.group(1)) == tcp_port
                and (match.group(2) == "disabled" or 1 <= int(match.group(2)) <= 65535)
                and int(match.group(3)) > 0):
            return True
    return False


def verify_logback_startup(log: Path, tcp_port: int, wait_seconds: float) -> bool:
    deadline = time.monotonic() + wait_seconds
    while True:
        try:
            if has_logback_startup(log.read_text(encoding="utf-8", errors="replace"), tcp_port):
                return True
        except FileNotFoundError:
            pass
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False
        time.sleep(min(0.1, remaining))


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify Logback startup on exact release binary")
    parser.add_argument("--log", type=Path, required=True)
    parser.add_argument("--tcp-port", type=int, required=True)
    parser.add_argument("--wait-seconds", type=float, default=5.0)
    args = parser.parse_args()
    if not (1 <= args.tcp_port <= 65535 and 0 <= args.wait_seconds <= 10):
        parser.error("tcp-port must be 1..65535 and wait-seconds must be 0..10")
    if not verify_logback_startup(args.log, args.tcp_port, args.wait_seconds):
        print("Logback release smoke FAILED: missing configured INFO startup record "
              "for expected TCP port", file=sys.stderr)
        return 1
    print("Logback release smoke: configured ConsoleAppender startup record verified")
    return 0


if __name__ == "__main__":
    sys.exit(main())
