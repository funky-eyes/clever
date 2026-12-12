#!/usr/bin/env python3
"""Fail-closed validation of exact-candidate Native MCP and management responses.

The runtime smoke must verify structured results, not grep fragments of JSON.
This verifier uses only the Python standard library and runs in normal JVM CI.
"""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path
import sys
from typing import Any

MAX_BYTES = 1024 * 1024
VERSION = "2026-07-28"
RPC_KINDS = {"mcp-discover", "mcp-list", "mcp-call"}
MANAGEMENT_KINDS = {"tool-create", "gateway-create", "openapi-import"}


class ResponseError(ValueError):
    """The response cannot be accepted as exact-candidate smoke evidence."""


class ToolListPending(ResponseError):
    """The bounded fixture probe needs a fresh tools/list attempt."""


def strict_object(body: bytes) -> dict[str, Any]:
    if len(body) > MAX_BYTES:
        raise ResponseError("response exceeds 1 MiB limit")

    def unique_pairs(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
        obj: dict[str, Any] = {}
        for name, value in pairs:
            if name in obj:
                raise ResponseError(f"duplicate JSON member: {name}")
            obj[name] = value
        return obj

    def invalid_constant(value: str) -> None:
        raise ResponseError(f"non-finite JSON number: {value}")

    def finite_float(value: str) -> float:
        parsed = float(value)
        if not math.isfinite(parsed):
            raise ResponseError(f"non-finite JSON number: {value}")
        return parsed

    try:
        result = json.loads(body.decode("utf-8"), object_pairs_hook=unique_pairs,
                            parse_constant=invalid_constant, parse_float=finite_float)
    except (UnicodeError, json.JSONDecodeError) as exc:
        raise ResponseError("response is not valid UTF-8 JSON") from exc
    if not isinstance(result, dict):
        raise ResponseError("response must be a JSON object")
    return result


def check_response(body: bytes, kind: str, http_status: int, *, request_id: int | None = None,
                   expected_name: str | None = None, expected_source: str | None = None,
                   require_output_schema: bool = False, wait_for_tool: bool = False) -> None:
    expected_status = 201 if kind in {"tool-create", "openapi-import"} else 200
    waiting = (wait_for_tool and kind == "mcp-list" and expected_name
               and type(request_id) is int and request_id >= 0)
    if http_status != expected_status:
        if waiting and http_status == 503 and strict_object(body) == {"detail": "Data-plane snapshot unavailable"}:
            raise ToolListPending("mcp-list: data-plane snapshot unavailable")
        raise ResponseError(f"{kind}: expected HTTP {expected_status}, received {http_status}")
    data = strict_object(body)
    if (waiting
            and data.get("jsonrpc") == "2.0" and type(data.get("id")) is int
            and data["id"] == request_id and "result" not in data):
        failure = data.get("error")
        if (isinstance(failure, dict) and type(failure.get("code")) is int
                and failure["code"] == -32003
                and failure.get("message") == "Caller snapshot changed during request"):
            raise ToolListPending("mcp-list: caller snapshot changed")
    if "error" in data:
        raise ResponseError(f"{kind}: response includes an error")

    if kind == "health":
        if data.get("status") != "UP" or data.get("protocol") != VERSION:
            raise ResponseError("health: expected UP with the exact MCP protocol version")
        return

    if kind in RPC_KINDS:
        if (request_id is None or type(request_id) is not int or request_id < 0
                or data.get("jsonrpc") != "2.0" or type(data.get("id")) is not int
                or data["id"] != request_id or "error" in data
                or not isinstance(data.get("result"), dict)):
            raise ResponseError(f"{kind}: missing or mismatched JSON-RPC result")
        result = data["result"]
        if result.get("resultType") != "complete":
            raise ResponseError(f"{kind}: expected complete result")
        if kind == "mcp-discover":
            versions = result.get("supportedVersions")
            if not isinstance(versions, list) or VERSION not in versions:
                raise ResponseError("mcp-discover: expected supported protocol version")
        elif kind == "mcp-list":
            tools = result.get("tools")
            if not isinstance(tools, list):
                raise ResponseError("mcp-list: tools must be an array")
            if expected_name is not None:
                if any(not isinstance(tool, dict) or not isinstance(tool.get("name"), str)
                       or not tool["name"] for tool in tools):
                    raise ResponseError("mcp-list: malformed Tool entry")
                count = sum(tool["name"] == expected_name for tool in tools)
                if count == 0:
                    error = ToolListPending if wait_for_tool else ResponseError
                    raise error("mcp-list: required Tool is missing")
                if count != 1:
                    raise ResponseError("mcp-list: required Tool is ambiguous")
        else:
            if (result.get("isError") is not False
                    or not isinstance(result.get("content"), list)):
                raise ResponseError("mcp-call: expected successful Tool result")
            structured = result.get("structuredContent")
            if (not isinstance(structured, dict)
                    or structured.get("source") != expected_source):
                raise ResponseError("mcp-call: wrong Tool fixture source")
            if require_output_schema:
                meta = result.get("_meta")
                if not isinstance(meta, dict) or meta.get("outputSchemaValid") is not True:
                    raise ResponseError("mcp-call: outputSchemaValid must be true")
    elif kind in {"tool-create", "gateway-create"}:
        if (not isinstance(expected_name, str) or not expected_name
                or data.get("name") != expected_name
                or not isinstance(data.get("id"), str) or not data["id"]):
            raise ResponseError(f"{kind}: missing or mismatched created resource")
        if kind == "gateway-create" and (type(data.get("tool_count")) is not int
                                         or data["tool_count"] != 1):
            raise ResponseError("gateway-create: expected one discovered Tool")
    elif kind == "openapi-import":
        tools = data.get("tools")
        if (data.get("dry_run") is not False or type(data.get("created")) is not int
                or data["created"] != 1 or type(data.get("updated")) is not int
                or data["updated"] != 0 or not isinstance(tools, list)
                or sum(isinstance(t, dict) and t.get("name") == expected_name
                       and t.get("action") == "created" for t in tools) != 1):
            raise ResponseError("openapi-import: expected one actually created fixture Tool")
    else:
        raise ResponseError(f"unsupported response kind: {kind}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify exact-candidate Native response")
    parser.add_argument("--file", type=Path, required=True)
    parser.add_argument("--kind", required=True, choices=sorted(RPC_KINDS | MANAGEMENT_KINDS | {"health"}))
    parser.add_argument("--http-status", type=int, required=True)
    parser.add_argument("--id", type=int)
    parser.add_argument("--expected-name")
    parser.add_argument("--expected-source")
    parser.add_argument("--require-output-schema", action="store_true")
    parser.add_argument("--wait-for-tool", action="store_true")
    args = parser.parse_args()
    if (args.kind in RPC_KINDS) != (args.id is not None):
        parser.error("--id must be supplied exactly for MCP responses")
    if args.kind in {"mcp-call"} and not args.expected_source:
        parser.error("mcp-call requires --expected-source")
    if args.kind != "mcp-call" and (args.expected_source or args.require_output_schema):
        parser.error("Tool result options only apply to mcp-call")
    if args.kind in MANAGEMENT_KINDS and not args.expected_name:
        parser.error("management responses require --expected-name")
    if args.kind not in {"mcp-list"} | MANAGEMENT_KINDS and args.expected_name:
        parser.error("--expected-name is not supported for this response")
    if args.wait_for_tool and (args.kind != "mcp-list" or not args.expected_name):
        parser.error("--wait-for-tool requires mcp-list and --expected-name")
    try:
        with args.file.open("rb") as stream:
            body = stream.read(MAX_BYTES + 1)
        check_response(body, args.kind, args.http_status, request_id=args.id,
                       expected_name=args.expected_name, expected_source=args.expected_source,
                       require_output_schema=args.require_output_schema, wait_for_tool=args.wait_for_tool)
    except ToolListPending as exc:
        print(f"Native response smoke: {exc}. Retrying.", file=sys.stderr)
        return 3
    except (OSError, ResponseError) as exc:
        print(f"Native response smoke FAILED: {exc}", file=sys.stderr)
        return 1
    print(f"Native response smoke: {args.kind} verified")
    return 0


if __name__ == "__main__":
    sys.exit(main())
