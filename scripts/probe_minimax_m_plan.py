#!/usr/bin/env python3
"""Collect a sanitized qualification sample from MiniMax's read-only M Plan endpoint."""

import argparse
from datetime import datetime, timezone
import json
import os
import re
import subprocess
import sys

URL = "https://www.minimax.io/v1/token_plan/remains"
KEY_ENV = "CLEVER_MINIMAX_M_PLAN_TEST_KEY"
MAX_BODY_BYTES = 128 * 1024
JSON_MEDIA_TYPE = re.compile(rb'application/json(?:[ \t]*;[ \t]*charset[ \t]*=[ \t]*(?:utf-8|"utf-8"))?', re.I)
BUCKETS = {"general", "video", "image", "audio", "speech"}
QUOTA_AMOUNT_FIELDS = (
    "current_interval_total_count", "current_interval_usage_count", "current_interval_remaining_percent",
    "current_weekly_total_count", "current_weekly_usage_count", "current_weekly_remaining_percent",
)
QUOTA_FIELDS = QUOTA_AMOUNT_FIELDS + (
    "start_time", "end_time", "remains_time", "current_interval_status",
    "weekly_start_time", "weekly_end_time", "weekly_remains_time", "current_weekly_status", "weekly_boost_permille",
)
BALANCE_FIELDS = ("credits", "credit_balance", "credit_remains", "available_amount")


class ProbeError(Exception):
    """A fixed diagnostic code safe for recording."""


def fetch(key):
    headers = b"Accept: application/json\nContent-Type: application/json\n"
    if key is not None:
        headers += b"Authorization: Bearer " + key.encode("ascii") + b"\n"
    # Disable curlrc, keep the key out of argv, and do not follow redirects.
    command = [
        "curl", "--disable", "--silent", "--proto", "=https", "--no-location",
        "--request", "GET",
        "--connect-timeout", "4", "--max-time", "10", "--max-filesize", str(MAX_BODY_BYTES),
        "--header", "@-", "--write-out", "\n%{http_code}\n%{content_type}", URL,
    ]
    environment = os.environ.copy()
    environment.pop(KEY_ENV, None)
    environment.pop("SSLKEYLOGFILE", None)
    try:
        with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, env=environment) as process:
            with process.stdin:
                process.stdin.write(headers)
            read_limit = MAX_BODY_BYTES + 512
            output = process.stdout.read(read_limit)
            if len(output) == read_limit:
                process.kill()
                raise ProbeError("response_too_large")
            result = process.wait()
            if result == 63:
                raise ProbeError("response_too_large")
            if result != 0:
                raise ProbeError("request_failed")
        body, status, content_type = output.rsplit(b"\n", 2)
        if len(body) > MAX_BODY_BYTES:
            raise ProbeError("response_too_large")
        return int(status), content_type.strip(b" \t"), body
    except (OSError, ValueError):
        raise ProbeError("request_failed") from None


def unique_members(pairs):
    result = {}
    for name, value in pairs:
        if name in result:
            raise ValueError("Duplicate JSON member")
        result[name] = value
    return result


def reject_constant(_):
    raise ValueError("Invalid JSON number")


def summarize(status, media_type, body):
    report = {"http_status": status, "outcome": "http_error"}
    if status != 200:
        return report

    report["outcome"] = "invalid_response"
    if not JSON_MEDIA_TYPE.fullmatch(media_type):
        return report
    try:
        payload = json.loads(body.decode("utf-8"), object_pairs_hook=unique_members,
                             parse_constant=reject_constant)
    except (ValueError, RecursionError):
        return report
    envelope = payload.get("base_resp") if isinstance(payload, dict) else None
    code = envelope.get("status_code") if isinstance(envelope, dict) else None
    if type(code) is not int or not 0 <= code <= 99_999:
        return report
    report["provider_status"] = code
    if code:
        report["outcome"] = "provider_error"
        return report

    rows = payload.get("model_remains")
    if not isinstance(rows, list) or not rows:
        return report

    observations = []
    for row in rows:
        bucket = row.get("model_name") if isinstance(row, dict) else None
        if not isinstance(bucket, str) or not bucket:
            return report
        # Keep the provider names and values of numeric fields; their units are under qualification.
        values = {name: row[name] for name in QUOTA_FIELDS if name in row
                  and type(row[name]) in (int, float) and abs(row[name]) <= 10**16}
        if not values:
            return report
        observations.append({"bucket": bucket if bucket in BUCKETS else "other", "fields": values})
    if not any(name in row["fields"] for row in observations for name in QUOTA_AMOUNT_FIELDS):
        return report
    report["outcome"] = "observed"
    report["balance_fields_present"] = [name for name in BALANCE_FIELDS if name in payload]
    report["quota_rows"] = observations
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--anonymous", action="store_true", help="check the unauthenticated response")
    args = parser.parse_args(argv)
    key = None if args.anonymous else os.environ.get(KEY_ENV)
    if not args.anonymous and not key:
        parser.error(f"{KEY_ENV} is required for an authenticated sample")
    if key is not None and (len(key) > 4096 or any(not 33 <= ord(char) <= 126 for char in key)):
        parser.error(f"{KEY_ENV} contains an invalid header value")

    try:
        report = summarize(*fetch(key))
    except ProbeError as error:
        report = {"outcome": str(error)}
    report["observed_at_utc"] = datetime.now(timezone.utc).isoformat(timespec="seconds")
    report["authenticated_request"] = key is not None
    print(json.dumps(report, indent=2, allow_nan=False))
    return 0 if report["outcome"] == "observed" else 1


if __name__ == "__main__":
    sys.exit(main())
