#!/usr/bin/env python3
"""Compare synthetic tool-output bytes through real CLIs and loopback providers."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import subprocess
import sys

from llm_tool_output_fixture import VARIANTS


def measure(client, command):
    samples = {}
    for variant in VARIANTS:
        result = subprocess.run(
            [*command, "--tool-output-variant", variant],
            check=True,
            capture_output=True,
            text=True,
            timeout=120,
        )
        observations = [json.loads(line) for line in result.stdout.splitlines() if line.startswith("{")]
        if len(observations) != 1:
            raise RuntimeError(f"{client} {variant} returned {len(observations)} observations")
        observation = observations[0]
        if observation["client"] != client or observation["variant"] != variant:
            raise RuntimeError(f"{client} {variant} returned mismatched observation")
        expected_success = variant != "missing-fact"
        if observation["evidence_preserved"] is not expected_success:
            raise RuntimeError(f"{client} {variant} returned an unexpected evidence result")
        if observation["task_success"] is not expected_success:
            raise RuntimeError(f"{client} {variant} returned an unexpected CLI result")
        if type(observation["tool_output_bytes"]) is not int or observation["tool_output_bytes"] <= 0:
            raise RuntimeError(f"{client} {variant} returned an invalid byte count")
        samples[variant] = observation

    baseline = samples["baseline"]["tool_output_bytes"]
    collapsed = samples["collapsed"]["tool_output_bytes"]
    if collapsed >= baseline:
        raise RuntimeError(f"{client} collapsed output was not smaller")
    return {
        "client": client,
        "baseline_bytes": baseline,
        "collapsed_bytes": collapsed,
        "bytes_saved": baseline - collapsed,
        "missing_fact_rejected": not samples["missing-fact"]["evidence_preserved"],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("--claude", default="claude")
    parser.add_argument("--codex", default="codex")
    args = parser.parse_args()

    scripts = Path(__file__).resolve().parent
    jar = str(args.jar.resolve())
    with ThreadPoolExecutor(max_workers=2) as workers:
        claude = workers.submit(measure, "claude-code", [
            sys.executable, str(scripts / "smoke_llm_claude_code.py"), jar, "--claude", args.claude,
        ])
        codex = workers.submit(measure, "codex", [
            sys.executable, str(scripts / "smoke_llm_codex_cli.py"), "--jar", jar, "--codex", args.codex,
        ])
        print(json.dumps({
            "scope": "loopback protocol fixture",
            "results": [claude.result(), codex.result()],
        }, indent=2))


if __name__ == "__main__":
    main()
