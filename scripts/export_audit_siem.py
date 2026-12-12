#!/usr/bin/env python3
"""Forward one closed Clever audit window to an HTTPS SIEM receiver. See docs/audit-siem.md."""

import argparse
import hashlib
import http.client
import ipaddress
import json
import os
import re
import signal
import ssl
import sys
import time
from urllib.parse import urlencode, urlsplit

MAX_PAGE_BYTES = 4 * 1024 * 1024
ACTIONS = {"create", "read", "update", "delete", "execute", "access", "export", "import"}
RESOURCES = {
    "gateway", "server", "tool", "resource", "prompt", "task", "tool_catalog",
    "resource_catalog", "prompt_catalog", "user", "team", "a2a_agent", "audit", "security_event",
}
OPERATIONS = {"local_login", "local_session", "password_reset", "mcp", "appbridge", "a2a", "llm"}
CATEGORIES = {
    "login_succeeded": "authentication", "credential_rejected": "authentication",
    "access_denied": "authorization", "login_locked": "rate_limit",
    "quota_exceeded": "rate_limit", "budget_exceeded": "rate_limit",
}


class ExportError(Exception):
    """Only fixed local codes may cross the reporting boundary."""


class Stopped(BaseException):
    pass


class AttemptTimeout(Exception):
    """A whole-attempt deadline must escape socket.create_connection's per-address OSError handler."""


def endpoint(value, *, gateway=False):
    if not value.isascii() or re.search(r"[\x00-\x20\x7f\\?#@]", value):
        raise ValueError
    url = urlsplit(value)
    if url.scheme != "https" or not url.hostname or url.port == 0 or "%" in url.netloc:
        raise ValueError
    if gateway and url.path not in ("", "/"):
        raise ValueError
    return url


def origin(url):
    host = url.hostname
    if ":" in host:
        host = str(ipaddress.IPv6Address(host))
    # An explicit port keeps http.client from interpreting the final IPv6 segment as a port.
    return host, url.port or 443


def token(name):
    value = os.environ.get(name, "")
    if not re.fullmatch(r"[A-Za-z0-9._~+/-]{1,8192}={0,2}", value):
        raise ValueError
    return value


def project(row, include_audit):
    """Construct a fresh event. Never forward a row, its context or a user-supplied string."""
    action, resource = row["action"], row["resource_type"]
    if action not in ACTIONS or type(row["success"]) is not bool or type(row["requires_review"]) is not bool:
        raise ValueError
    if resource != "security_event" and not include_audit:
        raise ValueError
    if action == "export" and resource == "audit":
        return None  # Earlier export runs create audit entries of their own.
    event = {
        "schema": "clever.siem.v1",
        "event_id": hashlib.sha256(row["id"].encode("ascii")).hexdigest(),
        "timestamp_ms": row["timestamp"],
        "source": "audit",
        "action": action,
        "resource_type": resource if resource in RESOURCES else "other",
        "success": row["success"],
        "requires_review": row["requires_review"],
    }
    if resource == "security_event":
        context = row["context"]
        reason, operation = context["reason"], row["resource_name"]
        if (action != "access" or operation not in OPERATIONS or CATEGORIES[reason] != context["category"]
                or row["success"] != (reason == "login_succeeded")):
            raise ValueError
        event.update(source="auth" if CATEGORIES[reason] == "authentication" else "security",
                     category=CATEGORIES[reason], reason=reason, operation=operation)
    return event


def unique_object(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError
    return obj


def validate_page(raw, args, previous):
    # Check the entire page before posting any event from it.
    try:
        page = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
        rows = page["items"]
        if (page["schema"] != "clever.audit.export.v1" or page["order"] != "timestamp_asc_id_asc"
                or type(page["snapshot_to"]) is not int or page["snapshot_to"] != args.to_ms
                or type(page["limit"]) is not int or page["limit"] != args.page_size
                or not isinstance(rows, list) or len(rows) > args.page_size
                or type(page["count"]) is not int or page["count"] != len(rows)
                or type(page["has_more"]) is not bool):
            raise ValueError
        events = []
        for row in rows:
            ts, key = row["timestamp"], row["id"]
            if (type(ts) is not int or not args.from_ms <= ts <= args.to_ms
                    or not re.fullmatch(r"[A-Za-z0-9_.:-]{1,64}", key)
                    or (previous is not None and (ts, key) <= previous)):
                raise ValueError
            previous = ts, key
            event = project(row, args.include_audit)
            if event is not None:
                events.append(event)

        cursor = page["next_cursor"]
        if page["has_more"]:
            if (not rows or type(cursor["to"]) is not int or type(cursor["after_timestamp"]) is not int
                    or cursor != {"to": args.to_ms, "after_timestamp": previous[0], "after_id": previous[1]}):
                raise ValueError
        elif cursor is not None:
            raise ValueError
        return events, len(rows) - len(events), previous if page["has_more"] else None
    except (ValueError, KeyError, TypeError, RecursionError):
        raise ExportError("invalid_page") from None


def exchange(url, path, credential, tls, timeout, event):
    # No redirect following, environment proxy discovery, cookies or shared authorization state.
    headers = {"Authorization": "Bearer " + credential, "Accept": "application/json"}
    body = None
    if event is not None:
        body = json.dumps(event, separators=(",", ":")).encode("ascii")
        headers.update({"Content-Type": "application/json", "Idempotency-Key": event["event_id"]})
    conn = http.client.HTTPSConnection(*origin(url), timeout=timeout, context=tls)
    signal.alarm(timeout)
    try:
        conn.request("GET" if event is None else "POST", path, body, headers)
        with conn.getresponse() as response:
            if event is not None or response.status != 200:
                return response.status, None
            if response.headers.get_content_type() != "application/json":
                raise ExportError("invalid_page")
            data = response.read(MAX_PAGE_BYTES + 1)
            if len(data) > MAX_PAGE_BYTES:
                raise ExportError("oversized_page")
            if response.length:
                raise http.client.IncompleteRead(b"")
            return response.status, data
    finally:
        signal.alarm(0)
        conn.close()


def request(args, report, url, path, credential, tls, event=None):
    report["stage"] = "source" if event is None else "receiver"
    for attempt in range(args.retries + 1):
        report.pop("http_status", None)
        try:
            status, raw = exchange(url, path, credential, tls, args.timeout, event)
            if (event is None and status == 200) or (event is not None and 200 <= status < 300):
                return raw
            report["http_status"] = status
            if status not in (408, 429) and not 500 <= status < 600:
                raise ExportError("rejected")
        except ssl.SSLCertVerificationError:
            raise ExportError("tls_verification_failed") from None
        except (AttemptTimeout, OSError, http.client.HTTPException):
            pass
        if attempt == args.retries:
            raise ExportError("retry_exhausted")
        time.sleep(2 ** attempt)
        report["retries"] += 1


def forward(args, report):
    if not (0 <= args.from_ms <= args.to_ms < 2**63 and 1 <= args.page_size <= 100
            and 1 <= args.max_pages <= 100000 and 0 <= args.retries <= 5 and 1 <= args.timeout <= 60):
        raise ValueError
    source = endpoint(os.environ["CLEVER_SIEM_GATEWAY"], gateway=True)
    receiver = endpoint(os.environ["CLEVER_SIEM_WEBHOOK"])
    source_token = token("CLEVER_SIEM_AUDIT_TOKEN")
    receiver_token = token("CLEVER_SIEM_WEBHOOK_TOKEN")
    if source_token == receiver_token or origin(source) == origin(receiver):
        raise ValueError
    tls = ssl.create_default_context()
    query = {"from": args.from_ms, "to": args.to_ms, "limit": args.page_size}
    if not args.include_audit:
        query["resource_type"] = "security_event"
    cursor = None
    for _ in range(args.max_pages):
        path = "/audit/export?" + urlencode(query)
        raw = request(args, report, source, path, source_token, tls)
        events, excluded, cursor = validate_page(raw, args, cursor)
        del raw
        report["pages"] += 1
        report["excluded_exports"] += excluded
        report["unconfirmed"] = len(events)
        for event in events:
            request(args, report, receiver, receiver.path or "/", receiver_token, tls, event)
            report["delivered"] += 1
            report["unconfirmed"] -= 1
        if cursor is None:
            return
        query.update(after_timestamp=cursor[0], after_id=cursor[1])
    report["stage"] = "source"
    raise ExportError("page_limit")


def stop(signum, frame):
    raise Stopped


def deadline(signum, frame):
    raise AttemptTimeout


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--from-ms", type=int, required=True)
    parser.add_argument("--to-ms", type=int, required=True)
    parser.add_argument("--include-audit", action="store_true", help="also send non-security audit events")
    parser.add_argument("--page-size", type=int, default=50)
    parser.add_argument("--max-pages", type=int, default=100)
    parser.add_argument("--timeout", type=int, default=10, help="seconds per HTTPS attempt")
    parser.add_argument("--retries", type=int, default=2, help="additional attempts per operation")
    args = parser.parse_args()
    report = dict(stage="configuration", pages=0, delivered=0, unconfirmed=0, excluded_exports=0, retries=0)
    try:
        signal.signal(signal.SIGTERM, stop)
        signal.signal(signal.SIGINT, stop)
        signal.signal(signal.SIGALRM, deadline)
        forward(args, report)
        report.update(stage="complete", outcome="success")
    except Stopped:
        report["outcome"] = "stopped"
    except ExportError as exc:
        report["outcome"] = str(exc)
    except Exception:
        # Transport exceptions, malformed source data and invalid settings may contain secrets.
        report["outcome"] = "invalid_configuration" if report["stage"] == "configuration" else "failed"
    print(json.dumps(report, sort_keys=True))
    return 0 if report["outcome"] == "success" else 1


if __name__ == "__main__":
    sys.exit(main())
