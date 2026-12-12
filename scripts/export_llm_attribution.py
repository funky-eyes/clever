#!/usr/bin/env python3
"""Export one team's attributed LLM usage as NDJSON. See docs/llm-attribution-export.md."""

import argparse
import http.client
import json
import re
import signal
import ssl
import sys

if __package__:
    from . import export_llm_correlation as common
else:
    import export_llm_correlation as common

MAX_BYTES = 1024 * 1024
MAX_ROWS = 1000
DIGEST = re.compile(r"[0-9a-f]{64}")
DIMENSIONS = ("user_key", "issuer_key", "mapping_key")
COUNTS = ("requests", "attempts", "reported_attempts", "estimated_attempts")
TOKENS = ("input_tokens", "output_tokens", "total_tokens", "estimated_total_tokens")
FIELDS = DIMENSIONS + COUNTS + TOKENS
# Each nonempty tuple lists the keys present after grouping. All groups can also be unattributed.
GROUPS = {
    "identity": (("user_key",), ("user_key", "issuer_key"), DIMENSIONS),
    "user": (("user_key",),),
    "issuer": (("issuer_key",),),
    "mapping": (("issuer_key",), ("issuer_key", "mapping_key")),
}


class Once(argparse.Action):
    def __call__(self, parser, namespace, values, option_string=None):
        if getattr(namespace, self.dest) is not None:
            raise common.Invalid("invalid_configuration")
        setattr(namespace, self.dest, values)


def read(origin, token, path):
    # Direct, authenticated HTTPS only. Do not follow redirects or consult proxy settings.
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    tls.load_default_certs()
    conn = http.client.HTTPSConnection(*origin, timeout=10, context=tls)
    try:
        conn.request("GET", path, headers={"Authorization": "Bearer " + token, "Accept": "application/json"})
        with conn.getresponse() as response:
            if response.status != 200:
                raise common.Invalid("rejected")
            length = response.getheader("Content-Length")
            transfer = response.getheader("Transfer-Encoding")
            if (not re.fullmatch(r'application/json(?:[ \t]*;[ \t]*charset=(?:utf-8|"utf-8"))?',
                                 response.getheader("Content-Type", "").lower())
                    or response.getheader("Cache-Control", "").lower() != "no-store"
                    or response.getheader("Content-Encoding", "identity").lower() != "identity"
                    or transfer is not None and (transfer.lower() != "chunked" or length is not None)
                    or length is not None and not re.fullmatch(r"[0-9]+", length)):
                raise common.Invalid("invalid_response")
            if response.length is not None and response.length > MAX_BYTES:
                raise common.Invalid("overflow")
            raw = response.read(MAX_BYTES + 1)
            if len(raw) > MAX_BYTES:
                raise common.Invalid("overflow")
            if response.length:
                raise common.Invalid("invalid_response")
    finally:
        conn.close()
    try:
        return json.loads(raw.decode("utf-8"), object_pairs_hook=common.unique)
    except (ValueError, RecursionError):
        raise common.Invalid("invalid_response") from None


def rows(data, team, start, end, group):
    if (type(data) is not dict or set(data) != {"team_id", "from_ms", "to_ms", "group_by", "items"}
            or data["team_id"] != team or data["group_by"] != group
            or type(data["from_ms"]) is not int or data["from_ms"] != start
            or type(data["to_ms"]) is not int or data["to_ms"] != end
            or type(data["items"]) is not list):
        raise common.Invalid("invalid_response")
    if len(data["items"]) > MAX_ROWS:
        raise common.Invalid("overflow")

    seen = set()
    events = []
    for row in data["items"]:
        if type(row) is not dict or row.keys() != set(FIELDS):
            raise common.Invalid("invalid_response")
        present = tuple(key for key in DIMENSIONS if row[key] is not None)
        if ((present and present not in GROUPS[group])
                or any(type(row[key]) is not str or not DIGEST.fullmatch(row[key]) for key in present)):
            raise common.Invalid("invalid_response")
        identity = tuple(row[key] for key in DIMENSIONS)
        if identity in seen:
            raise common.Invalid("invalid_response")
        seen.add(identity)
        if (any(type(row[key]) is not int or not 0 <= row[key] < 2**63 for key in COUNTS)
                or any(type(row[key]) is not int or not 0 <= row[key] < 10**38 for key in TOKENS)
                or not 1 <= row["requests"] <= row["attempts"]
                or row["reported_attempts"] + row["estimated_attempts"] > row["attempts"]
                or not row["reported_attempts"] and (row["input_tokens"] or row["output_tokens"] or row["total_tokens"])
                or not row["estimated_attempts"] and row["estimated_total_tokens"]):
            raise common.Invalid("invalid_response")
        events.append(dict(schema="clever.llm.attribution.v1", from_ms=start, to_ms=end, group_by=group,
                           **{key: row[key] for key in FIELDS}))
    return events


def export_window(args):
    if not common.UUID.fullmatch(args.team) or not all(
            re.fullmatch(r"0|[1-9][0-9]{0,14}", value) for value in (args.from_ms, args.to_ms)):
        raise common.Invalid("invalid_configuration")
    start, end = int(args.from_ms), int(args.to_ms)
    if not 0 < end - start <= 86400000 or end > 253402300799999:
        raise common.Invalid("invalid_configuration")
    try:
        origin = common.endpoint(args.gateway)
        token = common.credential(args.token_file)
    except (OSError, ValueError):
        raise common.Invalid("invalid_configuration") from None
    group = args.group_by or "identity"
    path = f"/teams/{args.team}/llm/usage/attribution?from_ms={start}&to_ms={end}&group_by={group}"
    previous = signal.signal(signal.SIGALRM, common.deadline)
    signal.alarm(15)
    try:
        return rows(read(origin, token, path), args.team, start, end, group)
    finally:
        signal.alarm(0)
        signal.signal(signal.SIGALRM, previous)


def main():
    parser = common.Options(description=__doc__, allow_abbrev=False)
    parser.add_argument("--enabled", action="store_true")
    for name in ("gateway", "token-file", "team", "from-ms", "to-ms"):
        parser.add_argument("--" + name, action=Once, required=True)
    parser.add_argument("--group-by", action=Once, choices=GROUPS, help="default: identity")
    result, count = "failed", 0
    try:
        args = parser.parse_args()
        if not args.enabled:
            raise common.Invalid("disabled")
        events = export_window(args)
        # Verify the complete batch before releasing even the first row.
        sys.stdout.write("".join(json.dumps(row, separators=(",", ":")) + "\n" for row in events))
        sys.stdout.flush()
        result, count = "ok", len(events)
    except common.Invalid as error:
        result = str(error)
    except Exception:
        # File, parser, TLS and transport errors can include sensitive inputs.
        pass
    print(json.dumps(dict(result=result, exported=count, overflow=int(result == "overflow"))), file=sys.stderr)
    return 0 if result == "ok" else 1


if __name__ == "__main__":
    sys.exit(main())
