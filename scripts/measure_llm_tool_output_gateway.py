#!/usr/bin/env python3
"""Run paired CLI build-log tasks on a preconfigured Clever test gateway."""

import argparse
import base64
from dataclasses import dataclass
import hashlib
from http.client import HTTPException
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile
import threading
import time
from uuid import uuid4

from llm_tool_output_fixture import (
    REQUIRED_FACTS, REPEATED_LINE, fixture_text, gateway_connection, gateway_origin, observe_inference,
)
from smoke_llm_claude_code import run_claude
from smoke_llm_codex_cli import run_codex


ARMS = ("baseline", "collapsed")
ROUTES = {"claude": "/v1/messages", "codex": "/v1/responses"}
FIELDS = ("input", "output", "total")
STATES = {"provider_reported", "estimated", "unavailable", "incomplete", "pending"}
LIMIT = 1024 * 1024
MAX_REQUESTS = 8
MAX_INFERENCE = 4
MANAGER = "CLEVER_EXPERIMENT_MANAGER_TOKEN"
CHILD_ENV = ("PATH", "LANG", "LC_ALL", "TERM", "SHELL", "USER", "LOGNAME")


class ExperimentError(Exception):
    pass


@dataclass(frozen=True)
class Arm:
    client: str
    name: str
    alias: str
    token: str
    caller: str


def is_id(value):
    return isinstance(value, str) and re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", value) is not None


def secret(name):
    token = os.environ.get(name, "")
    if re.fullmatch(r"[A-Za-z0-9._~-]{1,8192}", token) is None:
        raise ExperimentError(f"Missing or invalid {name}")
    return token


def caller_id(token, team):
    try:
        header, payload, signature = token.split(".")
        if not header or not signature:
            raise ValueError()
        claims = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
        if (claims["iss"] == "clever" and claims["token_use"] == "api" and claims["is_admin"] is False
                and claims["teams"] == [team] and claims["permissions"] == ["llm.invoke"]
                and is_id(claims["jti"])):
            return claims["jti"]
    except (AttributeError, KeyError, TypeError, ValueError):
        pass
    raise ExperimentError("Expected a local caller token scoped to this team and only llm.invoke")


def gateway_json(origin, path, token):
    connection = gateway_connection(origin)
    try:
        connection.request("GET", path, headers={"Authorization": "Bearer " + token})
        with connection.getresponse() as response:
            if response.status != 200:
                raise ExperimentError(f"Gateway read failed with HTTP {response.status}")
            raw = response.read(LIMIT + 1)
            if len(raw) <= LIMIT:
                value = json.loads(raw)
                if isinstance(value, dict):
                    return value
            raise ExperimentError("Gateway returned an invalid JSON report")
    except (OSError, HTTPException, UnicodeError, ValueError):
        raise ExperimentError("Gateway read failed") from None
    finally:
        connection.close()


def preflight(origin, team, aliases):
    manager = secret(MANAGER)
    arms = {}
    for client, alias in aliases.items():
        for name in ARMS:
            token = secret(f"CLEVER_EXPERIMENT_{client.upper()}_{name.upper()}_TOKEN")
            arms[(client, name)] = Arm(client, name, alias, token, caller_id(token, team))
    if len({arm.caller for arm in arms.values()}) != len(arms) or manager in {arm.token for arm in arms.values()}:
        raise ExperimentError("Use four distinct dedicated caller tokens and a separate management credential")
    usage_path = f"/teams/{team}/llm/usage"
    lookup_attempts(origin, usage_path, manager, str(uuid4()))
    for arm in arms.values():
        models = gateway_json(origin, "/v1/models", arm.token)["data"]
        if [row["id"] for row in models] != [arm.alias]:
            raise ExperimentError(f"{arm.client} {arm.name} token must expose only its configured alias")
        state = aggregate(origin, usage_path, manager, arm)
        if state["attempts"] or state["requests"] or state["usage_states"]["pending"]:
            raise ExperimentError("Each experiment caller token must start with zero usage")
    return manager, arms


def tool_result(client, body, fixture):
    """Count exact fixture reads seen in replay, then verify the returned text."""
    if client == "claude":
        previous = {}
        results = []
        tool_ids = set()
        for message in body.get("messages", []):
            content = message.get("content")
            if not isinstance(content, list):
                continue
            for item in content:
                if message.get("role") == "assistant" and item.get("type") == "tool_use":
                    previous[item.get("id")] = item
                if message.get("role") == "user" and item.get("type") == "tool_result":
                    event = previous.get(item.get("tool_use_id"), {})
                    if event:
                        tool_ids.add(item["tool_use_id"])
                    if event.get("name") == "Read" and event.get("input", {}).get("file_path") in (
                        "fixture.log", str(fixture), str(fixture.resolve()),
                    ):
                        trace = item.get("content")
                        if isinstance(trace, list):
                            trace = "\n".join(part.get("text", "") for part in trace if part.get("type") == "text")
                        results.append((item.get("tool_use_id"), "" if item.get("is_error") else trace))
        for _, trace in results:
            if isinstance(trace, str):
                lines = [re.sub(r"^\s*\d+[→\t]", "", line) for line in trace.splitlines()]
                if all(fact in lines for fact in REQUIRED_FACTS) and lines.count(REPEATED_LINE) == (
                    fixture.read_text(encoding="utf-8").splitlines().count(REPEATED_LINE)
                ):
                    return tool_ids, True
        return tool_ids, False

    previous = {}
    tool_ids = set()
    exact = False
    for item in body.get("input", []):
        if item.get("type") == "function_call":
            arguments = json.loads(item["arguments"])
            previous[item["call_id"]] = (item.get("name") == "exec_command"
                                         and arguments.get("cmd") == "/bin/cat fixture.log")
        if item.get("type") == "function_call_output" and item.get("call_id") in previous:
            tool_ids.add(item["call_id"])
            header, separator, output = item["output"].partition("\nOutput:\n")
            exact = exact or bool(previous[item["call_id"]] and separator and "\nProcess exited with code 0\n" in header
                                  and output == fixture.read_text(encoding="utf-8"))
    return tool_ids, exact


class Capture:
    def __init__(self, arm, fixture):
        self.arm = arm
        self.fixture = fixture
        self.requests = []
        self.problems = set()
        self.tool_ids = set()
        self.tool_output_verified = False
        self.admitted = 0
        self.inference = 0
        self.billable = 0
        self.sealed = False
        self.lock = threading.Lock()

    def failed(self, reason):
        with self.lock:
            self.problems.add(reason)

    def transport_failed(self):
        with self.lock:
            if not self.sealed:
                self.problems.add("gateway_transport")

    def seal(self):
        with self.lock:
            self.sealed = True

    def accept(self, path, raw):
        with self.lock:
            if self.sealed:
                return False
            generation = path.path == ROUTES[self.arm.client]
            count = self.arm.client == "claude" and path.path == "/v1/messages/count_tokens"
            if not (generation or count or path.path == "/v1/models") or (
                path.query and not ((generation or count) and self.arm.client == "claude" and path.query == "beta=true")
            ):
                self.problems.add("unexpected_route")
                return False
            if self.admitted >= MAX_REQUESTS or (generation and self.inference >= MAX_INFERENCE):
                self.problems.add("request_limit")
                return False
            if generation or count:
                try:
                    body = json.loads(raw)
                    if body["model"] != self.arm.alias or (self.arm.client == "codex" and (
                        body.get("store", False) is not False or body.get("previous_response_id") is not None
                    )):
                        raise ValueError()
                    if generation:
                        ids, verified = tool_result(self.arm.client, body, self.fixture)
                        self.tool_ids.update(ids)
                        self.tool_output_verified |= verified
                except (AttributeError, KeyError, TypeError, ValueError):
                    self.problems.add("unexpected_model_or_payload")
                    return False
            self.admitted += 1
            self.inference += int(generation)
            self.billable += int(generation or count)
            return True

    def response(self, path, request_id, status):
        with self.lock:
            if self.sealed:
                return
            if path != "/v1/models":
                self.requests.append((path, request_id, status))
            if 300 <= status < 400:
                self.problems.add("redirect")


def aggregate(origin, base, manager, arm):
    return gateway_json(origin, f"{base}?caller_id={arm.caller}", manager)


def lookup_attempts(origin, base, manager, request_id):
    data = gateway_json(origin, f"{base}/attempts?request_id={request_id}", manager)
    if data["request_id"] != request_id or not isinstance(data["attempts"], list):
        raise ExperimentError("Invalid request-scoped attempt report")
    return data["attempts"]


def delta(before, after):
    if after is None:
        if before is not None:
            raise ExperimentError("Clever usage counters lost a recorded value")
        return None
    if type(after) is not int or after < (before or 0):
        raise ExperimentError("Clever usage counters moved backwards")
    return after - (before or 0)


def provider_measurement(arms, before, after):
    # Only an explicitly provider-reported attempt can prove provider totals.
    observed = [row for request in arms if request["path"] != "/v1/messages/count_tokens" for row in request["attempts"]]
    counts = {key: [row["tokens"][key] for row in observed
                    if row["usage_state"] == "provider_reported" and row["tokens"][key] is not None]
              for key in FIELDS}
    state = ("provider_reported" if observed and all(len(items) == len(observed) for items in counts.values())
             else "partial" if any(counts.values()) else "unavailable")
    tokens = {key: sum(items) if items else None for key, items in counts.items()}
    cache_before, cache_after = before["tokens"]["cached"], after["tokens"]["cached"]
    # A carried cache sum cannot distinguish an unreported new cache count from explicit zero.
    cache = delta(cache_before, cache_after) if state == "provider_reported" else None
    # Cache is a dedicated-caller aggregate delta. Individual attempt rows omit it.
    cache = None if cache_before is not None and cache == 0 else cache
    return {"state": state, "tokens": tokens, "cached_input_delta": cache, "inference_attempts": len(observed)}


def read_attempt(row, arm, manager):
    state = row["usage_state"]
    if row["alias"] != arm.alias or state not in STATES or not is_id(row["provider_id"]):
        raise ExperimentError("Unexpected attempt route or state")
    model = row["provider_model"]
    if (not isinstance(model, str) or re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,127}", model) is None
            or model.startswith(("sk-", "eyJ")) or arm.token in model or manager in model):
        raise ExperimentError("Unexpected attempt model")
    route = hashlib.sha256((row["provider_id"] + "\0" + model).encode()).hexdigest()[:16]
    values = {key: row["tokens"][key] for key in FIELDS}
    if any(value is not None and (type(value) is not int or value < 0) for value in values.values()):
        raise ExperimentError("Invalid attempt token counts")
    outcome = row["outcome"]
    if outcome not in {"success", "client_closed", "upstream_error", "timeout", "shutdown", "pending"}:
        raise ExperimentError("Invalid attempt outcome")
    if type(row["attempt"]) is not int or row["attempt"] < 1:
        raise ExperimentError("Invalid attempt ordinal")
    return {"attempt": row["attempt"], "route": route, "provider_model": model,
            "outcome": outcome, "usage_state": state, "tokens": values}


def collect(origin, base, manager, arm, capture, before):
    if capture.billable != len(capture.requests):
        raise ExperimentError("A forwarded request has no observed response")
    requests = []
    ids = set()
    for path, request_id, status in capture.requests:
        if not is_id(request_id) or request_id in ids:
            raise ExperimentError("Missing, repeated or invalid request ID")
        ids.add(request_id)
        # Clever verifies the same caller that reached the inference endpoint.
        own = gateway_json(origin, f"/v1/request-explanations?request_id={request_id}", arm.token)
        if own["request_id"] != request_id or (own.get("explanation") or {}).get("alias") != arm.alias:
            raise ExperimentError("The caller could not verify its request ownership and alias")
        requests.append({"path": path, "request_id": request_id, "status": status})
    deadline = time.monotonic() + 5
    while True:
        all_rows = []
        for request in requests:
            rows = lookup_attempts(origin, base, manager, request["request_id"])
            request["attempts"] = [read_attempt(row, arm, manager) for row in rows]
            ordinals = [row["attempt"] for row in request["attempts"]]
            if sorted(set(ordinals)) != list(range(1, len(ordinals) + 1)):
                raise ExperimentError("Attempt ordinals are incomplete or repeated")
            all_rows.extend(request["attempts"])
        after = aggregate(origin, base, manager, arm)
        if (not after["usage_states"]["pending"] and not any(row["usage_state"] == "pending" for row in all_rows)
                and all(request["attempts"] or request["status"] >= 300 for request in requests)):
            break
        if time.monotonic() >= deadline:
            raise ExperimentError("Clever request usage did not settle")
        time.sleep(0.05)
    if (delta(before["attempts"], after["attempts"]) != len(all_rows)
            or delta(before["requests"], after["requests"]) != sum(bool(row["attempts"]) for row in requests)):
        raise ExperimentError("Caller usage does not match the captured requests")
    for key in FIELDS:
        counts = [row["tokens"][key] for row in all_rows if row["tokens"][key] is not None]
        expected = delta(before["tokens"][key], after["tokens"][key])
        if expected != (sum(counts) if counts or before["tokens"][key] is not None else None):
            raise ExperimentError("Caller token totals do not match the captured attempts")
    return requests, provider_measurement(requests, before, after)


def run_arm(url, origin, base, manager, arm, executable, root):
    before = aggregate(origin, base, manager, arm)
    if before["usage_states"]["pending"]:
        raise ExperimentError("Experiment caller has pending usage from another run")
    fixture = root / "fixture.log"
    fixture.write_text(fixture_text(arm.name), encoding="utf-8")
    capture = Capture(arm, fixture)
    file = str(fixture) if arm.client == "claude" else "fixture.log"
    action = f"Use only the Read tool on {file}" if arm.client == "claude" else "Use only /bin/cat fixture.log once"
    prompt = (action + ". Return exactly three lines copied verbatim, with no Markdown: the ERROR line, "
              "the DETAIL line and the line giving the build exit status, in that order.")
    result = None
    relay_token = secrets.token_urlsafe(32)
    with observe_inference(url, arm.token, inspection=capture, local_token=relay_token) as (relay, _):
        started = time.monotonic()
        try:
            if arm.client == "claude":
                result = run_claude(executable, root, relay, arm.alias, relay_token, prompt, isolated=True)
            else:
                result = run_codex(executable, root, relay, arm.alias, relay_token, prompt=prompt, expected_output=None)
        except subprocess.TimeoutExpired:
            capture.failed("client_timeout")
        except OSError:
            capture.failed("client_launch")
        wall_ms = round((time.monotonic() - started) * 1000)
    if result and result.returncode:
        capture.failed("client_exit")
    try:
        if result is not None and arm.client == "claude":
            events = [json.loads(line) for line in result.stdout.splitlines() if line.startswith("{")]
            answer = next((item.get("result") for item in reversed(events) if item.get("type") == "result"), "")
        else:
            answer = "" if result is None else result.stdout
        facts = isinstance(answer, str) and tuple(answer.strip().splitlines()) == REQUIRED_FACTS
    except (AttributeError, TypeError, ValueError):
        facts = False
        capture.failed("client_output")

    if (not capture.tool_output_verified or len(capture.tool_ids) != 1):
        capture.failed("tool_evidence")
    if sum(path == ROUTES[arm.client] and 200 <= status < 300 for path, _, status in capture.requests) < 2:
        capture.failed("inference_turns")
    if not facts:
        capture.failed("result_facts")
    if any(not 200 <= row[2] < 300 for row in capture.requests):
        capture.failed("gateway_http")
    report = {"arm": arm.name, "wall_ms": wall_ms, "fixture_bytes": fixture.stat().st_size,
              "verified_tool_calls": len(capture.tool_ids)}
    try:
        if "gateway_transport" in capture.problems or "redirect" in capture.problems:
            raise ExperimentError("Gateway transport evidence is incomplete")
        requests, usage = collect(origin, base, manager, arm, capture, before)
        report.update(requests=requests, usage=usage, attributed=True)
    except (ExperimentError, AttributeError, KeyError, TypeError, ValueError):
        capture.failed("attribution_failed")
        report.update(requests=[{"path": path, "request_id": request_id if is_id(request_id) else None, "status": status}
                                for path, request_id, status in capture.requests],
                      usage={"state": "unavailable", "tokens": None}, attributed=False)
    report.update(task_success=not capture.problems, failures=sorted(capture.problems))
    return report


def route_signature(report):
    return [(request["path"], [row["route"] for row in request["attempts"]]) for request in report["requests"]]


def cli_version(binary):
    env = {key: os.environ[key] for key in CHILD_ENV if key in os.environ}
    try:
        result = subprocess.run([binary, "--version"], env=env, stdin=subprocess.DEVNULL,
                                capture_output=True, text=True, check=True, timeout=10)
    except (OSError, subprocess.SubprocessError):
        raise ExperimentError("Could not verify a CLI version") from None
    version = re.search(r"\b[0-9]+\.[0-9]+\.[0-9]+(?:[-+.a-zA-Z0-9]*)(?![A-Za-z0-9])", result.stdout[:256])
    if version is None:
        raise ExperimentError("Could not identify a CLI version")
    return version.group()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gateway", required=True)
    parser.add_argument("--team", required=True)
    parser.add_argument("--claude-alias", required=True)
    parser.add_argument("--codex-alias", required=True)
    parser.add_argument("--claude", default="claude")
    parser.add_argument("--codex", default="codex")
    parser.add_argument("--pairs", type=int, choices=range(1, 6), default=1)
    args = parser.parse_args()

    aliases = {"claude": args.claude_alias, "codex": args.codex_alias}
    binaries = {"claude": args.claude, "codex": args.codex}
    if not is_id(args.team) or any(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,95}", value) is None for value in aliases.values()):
        parser.error("Expected a team UUID and simple model aliases")
    try:
        origin = gateway_origin(args.gateway)
    except ValueError:
        parser.error("Expected an HTTPS or IPv4 loopback gateway origin")
    try:
        manager, arms = preflight(origin, args.team, aliases)
        versions = {client: cli_version(binary) for client, binary in binaries.items()}
    except ExperimentError as error:
        parser.error(str(error))
    except (AttributeError, KeyError, TypeError, ValueError):
        parser.error("Invalid gateway preflight report")

    base = f"/teams/{args.team}/llm/usage"
    report = {"scope": "configured gateway", "fixture": "repeated build log", "results": []}
    for client, binary in binaries.items():
        lane = {"client": client, "version": versions[client], "alias": aliases[client], "pairs": []}
        report["results"].append(lane)
        with tempfile.TemporaryDirectory(prefix="clever-llm-experiment-") as tmp:
            root = Path(tmp) / "workspace"
            for index in range(args.pairs):
                order = ARMS if index % 2 == 0 else tuple(reversed(ARMS))
                pair = {"pair": index + 1, "order": order, "arms": []}
                lane["pairs"].append(pair)
                for name in order:
                    root.mkdir()
                    try:
                        sample = run_arm(args.gateway, origin, base, manager, arms[(client, name)], binary, root)
                    except (ExperimentError, AttributeError, KeyError, TypeError, ValueError):
                        sample = {"arm": name, "task_success": False, "attributed": False,
                                  "failures": ["attribution_failed"]}
                    finally:
                        shutil.rmtree(root)
                    pair["arms"].append(sample)
                    if not sample["attributed"]:
                        pair["comparable"] = False
                        report["stopped"] = "incomplete_attribution"
                        print(json.dumps(report, indent=2))
                        return 1
                first, second = pair["arms"]
                pair["comparable"] = (first["task_success"] and second["task_success"]
                                      and route_signature(first) == route_signature(second))
                pair["provider_token_comparable"] = pair["comparable"] and all(
                    sample["usage"]["state"] == "provider_reported" for sample in pair["arms"]
                )
                if pair["provider_token_comparable"]:
                    usage = {sample["arm"]: sample["usage"]["tokens"] for sample in pair["arms"]}
                    pair["collapsed_minus_baseline_tokens"] = {
                        key: usage["collapsed"][key] - usage["baseline"][key] for key in FIELDS
                    }
    print(json.dumps(report, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
