#!/usr/bin/env python3
"""Compare synthetic tool-output bytes through real CLIs and loopback providers."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import subprocess
import sys

from llm_tool_output_fixture import TASKS, task_label


def measure(client, executable, command, pair_count, task="build-log"):
    version = subprocess.check_output([executable, "--version"], text=True, timeout=10).strip()
    request_ids = set()

    def sample(variant):
        result = subprocess.run(
            [*command, "--task", task, "--tool-output-variant", variant],
            check=True,
            capture_output=True,
            text=True,
            timeout=120,
        )
        observations = [json.loads(line) for line in result.stdout.splitlines() if line.startswith("{")]
        if len(observations) != 1:
            raise RuntimeError(f"{client} {variant} returned {len(observations)} observations")
        observation = observations[0]
        if (observation["client"] != client or observation["variant"] != variant
                or observation.get("task") != task):
            raise RuntimeError(f"{client} {variant} returned mismatched observation")
        expected_success = variant != "missing-fact"
        if observation["evidence_preserved"] is not expected_success:
            raise RuntimeError(f"{client} {variant} returned an unexpected evidence result")
        if observation["task_success"] is not expected_success:
            raise RuntimeError(f"{client} {variant} returned an unexpected CLI result")
        if type(observation["tool_output_bytes"]) is not int or observation["tool_output_bytes"] <= 0:
            raise RuntimeError(f"{client} {variant} returned an invalid byte count")
        if (type(observation["wall_ms"]) is not int or observation["wall_ms"] < 0
                or type(observation["tool_calls"]) is not int or observation["tool_calls"] != 1):
            raise RuntimeError(f"{client} {variant} returned invalid execution metrics")
        usage = observation["usage"]
        if usage["source"] != "loopback_mock" or usage["provider_reported_attempts"] != 2:
            raise RuntimeError(f"{client} {variant} did not record both mock inference attempts")
        for attempt in usage["attempts"]:
            if attempt["request_id"] in request_ids:
                raise RuntimeError(f"{client} {variant} repeated a request ID")
            request_ids.add(attempt["request_id"])
        return observation

    pair_results = []
    for index in range(pair_count):
        order = ("baseline", "collapsed") if index % 2 == 0 else ("collapsed", "baseline")
        samples = {variant: sample(variant) for variant in order}
        baseline = samples["baseline"]
        collapsed = samples["collapsed"]
        if collapsed["tool_output_bytes"] >= baseline["tool_output_bytes"]:
            raise RuntimeError(f"{client} collapsed output was not smaller in pair {index + 1}")
        baseline_route = [(attempt["alias"], attempt["provider_model"], attempt["operation"])
                          for attempt in baseline["usage"]["attempts"]]
        collapsed_route = [(attempt["alias"], attempt["provider_model"], attempt["operation"])
                           for attempt in collapsed["usage"]["attempts"]]
        if baseline_route != collapsed_route:
            raise RuntimeError(f"{client} inference route changed in pair {index + 1}")
        pair_results.append({"pair": index + 1, "order": order, **samples})

    missing = sample("missing-fact")
    baseline_bytes = sum(pair["baseline"]["tool_output_bytes"] for pair in pair_results)
    collapsed_bytes = sum(pair["collapsed"]["tool_output_bytes"] for pair in pair_results)
    return {
        "client": client,
        "task": task,
        "cli_version": version,
        "baseline_bytes": baseline_bytes,
        "collapsed_bytes": collapsed_bytes,
        "bytes_saved": baseline_bytes - collapsed_bytes,
        "missing_fact_rejected": not missing["evidence_preserved"],
        "pairs": pair_results,
        "missing_fact": missing,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("--claude", default="claude")
    parser.add_argument("--codex", default="codex")
    parser.add_argument("--task", choices=TASKS, default="build-log")
    parser.add_argument("--pairs", type=int, choices=range(1, 11), default=1,
                        help="matched pairs per CLI, alternating the order of the arms")
    args = parser.parse_args()

    scripts = Path(__file__).resolve().parent
    jar = str(args.jar.resolve())
    with ThreadPoolExecutor(max_workers=2) as workers:
        claude = workers.submit(measure, "claude-code", args.claude, [
            sys.executable, str(scripts / "smoke_llm_claude_code.py"), jar, "--claude", args.claude,
        ], args.pairs, args.task)
        codex = workers.submit(measure, "codex", args.codex, [
            sys.executable, str(scripts / "smoke_llm_codex_cli.py"), "--jar", jar, "--codex", args.codex,
        ], args.pairs, args.task)
        print(json.dumps({
            "scope": "loopback protocol fixture",
            "task": args.task,
            "fixture": task_label(args.task),
            "token_source": "synthetic provider usage recorded by Clever",
            "results": [claude.result(), codex.result()],
        }, indent=2))


if __name__ == "__main__":
    main()
