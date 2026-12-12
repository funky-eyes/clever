#!/usr/bin/env python3
"""Read one team's LLM request as a redacted JSON event. See docs/llm-correlation-export.md."""

import argparse
import http.client
import ipaddress
import json
import os
import re
import signal
import ssl
import stat
import sys
from urllib.parse import urlsplit

MAX_BYTES = 64 * 1024
UUID = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")


class Invalid(Exception):
    """Only locally assigned codes may appear in the report."""


class Options(argparse.ArgumentParser):
    def error(self, message):
        # argparse otherwise echoes unrecognized arguments, which may contain credentials.
        raise Invalid("invalid_configuration")


def endpoint(value):
    if not value.isascii() or re.search(r"[\x00-\x20\x7f\\?#@%]", value):
        raise ValueError
    url = urlsplit(value)
    if (url.scheme != "https" or not url.hostname or url.port == 0 or url.path not in ("", "/")
            or not re.fullmatch(r"(?:[A-Za-z0-9.-]+|\[[0-9a-fA-F:.]+\])(?::[0-9]+)?", url.netloc)):
        raise ValueError
    host = str(ipaddress.IPv6Address(url.hostname)) if ":" in url.hostname else url.hostname
    return host, url.port or 443


def credential(path):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as source:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o077:
            raise ValueError
        value = source.read(8197).decode("ascii").removesuffix("\n").removesuffix("\r")
        if not re.fullmatch(r"[A-Za-z0-9._~+/-]{1,8192}={0,2}", value):
            raise ValueError
        return value


def unique(pairs):
    data = dict(pairs)
    if len(data) != len(pairs):
        raise Invalid("invalid_response")
    return data


def read(origin, tls, token, path, team, request_id):
    # Direct requests only. No ambient proxies, redirects, cookie jar or forwarding destination.
    conn = http.client.HTTPSConnection(*origin, timeout=10, context=tls)
    try:
        conn.request("GET", path, headers={"Authorization": "Bearer " + token, "Accept": "application/json"})
        with conn.getresponse() as response:
            if response.status != 200:
                raise Invalid("rejected")
            if (response.headers.get_content_type() != "application/json"
                    or response.getheader("Cache-Control", "").lower() != "no-store"):
                raise Invalid("invalid_response")
            raw = response.read(MAX_BYTES + 1)
            if len(raw) > MAX_BYTES:
                raise Invalid("overflow")
            if response.length:
                raise Invalid("invalid_response")
    finally:
        conn.close()
    data = json.loads(raw.decode("utf-8"), object_pairs_hook=unique)
    if type(data) is not dict or data.get("request_id") != request_id or data.get("team_id", team) != team:
        raise Invalid("invalid_response")
    return data


OPERATIONS = {
    "chat", "messages", "count", "embeddings", "responses", "decisions", "rerank", "speech",
    "image_generation", "image_editing", "transcription", "translation", "completions", "video",
    "realtime", "fun_asr", "passthrough", None,
}
OUTCOMES = {"success", "upstream_error", "timeout", "client_closed", "shutdown", "pending"}


def timeline(rows, limit, team, request_id):
    if type(rows) is not list:
        raise Invalid("invalid_response")
    if len(rows) > limit:
        raise Invalid("overflow")
    for ordinal, row in enumerate(rows, 1):
        if (type(row) is not dict or row.get("team_id", team) != team
                or row.get("request_id", request_id) != request_id
                or type(row.get("attempt")) is not int or row["attempt"] != ordinal
                or type(row.get("streaming")) is not bool or "fallback" not in row
                or type(row["fallback"]) not in (bool, type(None))
                or "operation" not in row or row["operation"] not in OPERATIONS
                or row.get("outcome") not in OUTCOMES):
            raise Invalid("invalid_response")
    return rows


def comparable(rows):
    # Explanation adds a failure reason. All shared fields, including JSON types, must agree.
    return json.dumps([{k: v for k, v in row.items() if k != "reason"} for row in rows],
                      sort_keys=True, allow_nan=False)


def terminal(view, rows):
    reason, status = view.get("reason"), view.get("status")
    selected = view["selected_provider_id"]
    if reason == "historical_attempts_only":
        if status is not None or not rows or selected is not None or "attempt_outcome" in view:
            raise Invalid("inconsistent")
        return "unknown", "unknown"
    if type(status) is not int or not isinstance(reason, str) or not reason:
        raise Invalid("invalid_response")
    if reason in ("cache_hit", "semantic_cache_hit"):
        if (status != 200 or selected is not None or "attempt_outcome" in view
                or len(rows) != (0 if reason == "cache_hit" else 1)
                or any(row["operation"] != "embeddings" or row["outcome"] != "success" for row in rows)):
            raise Invalid("inconsistent")
        return "success", "exact" if reason == "cache_hit" else "semantic"

    # Match LlmManagementApi's treatment of a separate embedding lookup, which can succeed
    # without an inference ever being dispatched. Provider IDs are compared, never exported.
    inference = next((row for row in reversed(rows)
                      if row["operation"] != "embeddings" or row.get("alias") == view.get("alias")), None)
    if selected is not None and (inference is None or selected != inference.get("provider_id")):
        raise Invalid("inconsistent")
    if reason != "stream_opened" and "attempt_outcome" in view:
        raise Invalid("inconsistent")
    if 400 <= status <= 599 and reason not in ("completed", "stream_opened", "stream_guardrail_pending"):
        return "error", "none"
    if status != 200:
        raise Invalid("inconsistent")
    if reason == "stream_opened":
        if inference is None and "attempt_outcome" not in view:
            return "pending", "none"
        if not inference or not inference["streaming"] or view.get("attempt_outcome") != inference["outcome"]:
            raise Invalid("inconsistent")
        return inference["outcome"], "none"
    if reason == "stream_guardrail_pending":
        return "pending", "none"
    if reason in ("guardrail_blocked", "guardrail_unavailable"):
        return "error", "none"
    if reason == "completed" and inference and inference["outcome"] == "success":
        return "success", "none"
    raise Invalid("inconsistent")


def project(team, request_id, diagnostics, explanation):
    view = explanation.get("explanation")
    # A caller summary can be returned after a permission change. Only the operator view
    # has both fields, even for an exact cache hit with no recorded attempts.
    if (type(view) is not dict or "attempts" not in view or "selected_provider_id" not in view
            or view.get("team_id", team) != team or view.get("request_id", request_id) != request_id):
        raise Invalid("unavailable")
    rows = timeline(view["attempts"], 10, team, request_id)
    if len(rows) == 10 and rows[0]["operation"] != "embeddings":
        raise Invalid("inconsistent")
    if comparable(diagnostics) != comparable(rows[:9]):
        raise Invalid("inconsistent")
    outcome, cache = terminal(view, rows)
    return dict(schema="clever.llm.correlation.v1", request_id=request_id, status=view["status"],
                outcome=outcome, cache=cache,
                attempts=[{key: row[key] for key in ("attempt", "operation", "streaming", "fallback", "outcome")}
                          for row in rows])


def deadline(signum, frame):
    raise Invalid("timeout")


def main():
    parser = Options(description=__doc__, allow_abbrev=False)
    parser.add_argument("--enabled", action="store_true")
    parser.add_argument("--gateway", required=True)
    parser.add_argument("--team", required=True)
    parser.add_argument("--request-id", required=True)
    parser.add_argument("--token-file", required=True)
    result = "invalid_configuration"
    try:
        args = parser.parse_args()
        if not args.enabled:
            raise Invalid("disabled")
        if not UUID.fullmatch(args.team) or not UUID.fullmatch(args.request_id):
            raise Invalid("invalid_configuration")
        origin = endpoint(args.gateway)
        token = credential(args.token_file)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        tls.load_default_certs()
        signal.signal(signal.SIGALRM, deadline)
        signal.alarm(15)
        try:
            result = "failed"
            base = f"/teams/{args.team}/llm/usage/"
            query = "?request_id=" + args.request_id
            diagnostics = read(origin, tls, token, base + "attempts" + query, args.team, args.request_id)
            diagnostics = timeline(diagnostics.get("attempts"), 9, args.team, args.request_id)
            explanation = read(origin, tls, token, base + "explain" + query, args.team, args.request_id)
            event = project(args.team, args.request_id, diagnostics, explanation)
        finally:
            signal.alarm(0)
        print(json.dumps(event, separators=(",", ":"), allow_nan=False), flush=True)
        result = "ok"
    except Invalid as error:
        result = str(error)
    except Exception:
        # Socket, TLS, JSON and file errors can contain details from the source.
        pass
    print(json.dumps(dict(result=result, exported=int(result == "ok"), overflow=int(result == "overflow"))),
          file=sys.stderr)
    return 0 if result == "ok" else 1


if __name__ == "__main__":
    sys.exit(main())
