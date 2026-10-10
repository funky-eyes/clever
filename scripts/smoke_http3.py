#!/usr/bin/env python3
"""Strict GA-only QUIC/TLS + HTTP/3 health and MCP discovery/tool-list smoke.

The aioquic dependency is installed in an isolated release-workflow venv;
ordinary GraalVM 25 JVM CI only tests the stdlib validation functions here.
"""

from __future__ import annotations

import argparse
import asyncio
from dataclasses import dataclass, field
import json
import os
from pathlib import Path
import ssl
import sys
from typing import Any

MCP_VERSION = "2026-07-28"
MAX_RESPONSE_BYTES = 1024 * 1024


class SmokeFailure(RuntimeError):
    """An actual HTTP/3 protocol or application-contract failure."""


def _json_response(status: int, body: bytes, label: str) -> dict[str, Any]:
    if status != 200:
        raise SmokeFailure(f"{label}: HTTP/3 status {status}, expected 200")
    if len(body) > MAX_RESPONSE_BYTES:
        raise SmokeFailure(f"{label}: HTTP/3 response exceeded 1 MiB")
    def unique_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
        parsed: dict[str, Any] = {}
        for name, value in pairs:
            if name in parsed:
                raise SmokeFailure(f"{label}: duplicate JSON member {name!r}")
            parsed[name] = value
        return parsed

    def reject_non_finite(value: str) -> None:
        raise SmokeFailure(f"{label}: invalid non-finite JSON number {value}")

    try:
        payload = json.loads(body, object_pairs_hook=unique_object,
                             parse_constant=reject_non_finite)
    except (UnicodeDecodeError, ValueError) as exc:
        raise SmokeFailure(f"{label}: non-JSON HTTP/3 response") from exc
    if not isinstance(payload, dict):
        raise SmokeFailure(f"{label}: expected a JSON object")
    return payload


def validate_health(status: int, body: bytes) -> None:
    payload = _json_response(status, body, "/health")
    if payload.get("status") != "UP" or payload.get("protocol") != MCP_VERSION:
        raise SmokeFailure("/health: unexpected health status or protocol version")


def validate_unauthorized(status: int, *, label: str) -> None:
    """Release smoke must prove that missing/invalid Bearer tokens are denied."""
    if status != 401:
        raise SmokeFailure(f"{label}: expected HTTP/3 401, received {status}")


def validate_discovery(status: int, body: bytes) -> None:
    payload = _json_response(status, body, "server/discover")
    result = payload.get("result")
    if (payload.get("jsonrpc") != "2.0" or type(payload.get("id")) is not int
            or payload["id"] != 1 or "error" in payload or not isinstance(result, dict)):
        raise SmokeFailure("server/discover: expected an unambiguous matching JSON-RPC result")
    versions = result.get("supportedVersions")
    if result.get("resultType") != "complete" or not isinstance(versions, list) or MCP_VERSION not in versions:
        raise SmokeFailure("server/discover: missing complete result or supported version")


def validate_tools_list(status: int, body: bytes, *, required_name: str | None = None) -> None:
    payload = _json_response(status, body, "tools/list")
    result = payload.get("result")
    if (payload.get("jsonrpc") != "2.0" or type(payload.get("id")) is not int
            or payload["id"] != 2 or "error" in payload or not isinstance(result, dict)):
        raise SmokeFailure("tools/list: expected an unambiguous matching JSON-RPC result")
    if result.get("resultType") != "complete" or not isinstance(result.get("tools"), list):
        raise SmokeFailure("tools/list: expected a complete tools array")
    if required_name is not None and not any(
        isinstance(tool, dict) and tool.get("name") == required_name
        for tool in result["tools"]
    ):
        raise SmokeFailure(f"tools/list: required registered tool {required_name!r} is missing")


def validate_tool_call(status: int, body: bytes, *, expected_source: str) -> None:
    payload = _json_response(status, body, "tools/call")
    result = payload.get("result")
    if (payload.get("jsonrpc") != "2.0" or type(payload.get("id")) is not int
            or payload["id"] != 3 or "error" in payload or not isinstance(result, dict)):
        raise SmokeFailure("tools/call: expected an unambiguous matching JSON-RPC result")
    if (result.get("resultType") != "complete" or result.get("isError") is not False
            or not isinstance(result.get("content"), list)):
        raise SmokeFailure("tools/call: expected a successful completed Tool result")
    structured = result.get("structuredContent")
    if not isinstance(structured, dict) or structured.get("source") != expected_source:
        raise SmokeFailure("tools/call: the Tool result did not originate from the fixture")


def mcp_request(method: str, request_id: int, *, tool_name: str | None = None) -> bytes:
    params: dict[str, Any] = {"_meta": {
        "io.modelcontextprotocol/protocolVersion": MCP_VERSION,
        "io.modelcontextprotocol/clientCapabilities": {},
    }}
    if tool_name is not None:
        params.update({"name": tool_name, "arguments": {}})
    return json.dumps({
        "jsonrpc": "2.0",
        "id": request_id,
        "method": method,
        "params": params,
    }, separators=(",", ":")).encode("utf-8")


def parse_http3_status(raw: bytes) -> int:
    """HTTP/3 :status is exactly three ASCII decimal digits (RFC 9114)."""
    if not isinstance(raw, bytes) or len(raw) != 3 or any(c < 48 or c > 57 for c in raw):
        raise SmokeFailure("invalid HTTP/3 :status encoding")
    status = int(raw)
    if status < 100 or status > 599:
        raise SmokeFailure("HTTP/3 :status is outside HTTP status range")
    return status


@dataclass
class PendingResponse:
    future: asyncio.Future[tuple[int, bytes]]
    status: int | None = None
    body: bytearray = field(default_factory=bytearray)
    headers_seen: bool = False
    trailers_seen: bool = False

    def on_headers(self, headers: list[tuple[bytes, bytes]], ended: bool) -> None:
        if self.trailers_seen:
            raise SmokeFailure("HTTP/3 response has repeated trailing HEADERS")
        if not self.headers_seen:
            values = [value for name, value in headers if name == b":status"]
            other_pseudo = [name for name, _ in headers
                            if name.startswith(b":") and name != b":status"]
            if len(values) != 1 or other_pseudo:
                raise SmokeFailure("initial HTTP/3 headers require only one :status")
            self.status = parse_http3_status(values[0])
            self.headers_seen = True
        else:
            if any(name.startswith(b":") for name, _ in headers):
                raise SmokeFailure("HTTP/3 trailers must not contain pseudo-headers")
            self.trailers_seen = True
        if ended:
            self.finish()

    def on_data(self, data: bytes, ended: bool) -> None:
        if not self.headers_seen:
            raise SmokeFailure("HTTP/3 DATA before response HEADERS")
        if self.trailers_seen:
            raise SmokeFailure("HTTP/3 DATA after trailing HEADERS")
        if len(data) > MAX_RESPONSE_BYTES - len(self.body):
            raise SmokeFailure("HTTP/3 response exceeded 1 MiB")
        self.body.extend(data)
        if ended:
            self.finish()

    def finish(self) -> None:
        if self.status is None:
            raise SmokeFailure("HTTP/3 response missing :status")
        if not self.future.done():
            self.future.set_result((self.status, bytes(self.body)))

    def fail(self, reason: str) -> None:
        if not self.future.done():
            self.future.set_exception(SmokeFailure(reason))


async def probe(
    host: str, port: int, token: str, timeout: float, ca_cert: str,
    expected_tool: str | None = None, expected_source: str | None = None,
) -> None:
    # Optional dependency deliberately stays outside the stdlib-only validation tests.
    from aioquic.asyncio.client import connect
    from aioquic.asyncio.protocol import QuicConnectionProtocol
    from aioquic.h3.connection import H3Connection
    from aioquic.h3.events import DataReceived, HeadersReceived
    from aioquic.quic.configuration import QuicConfiguration
    from aioquic.quic.events import ConnectionTerminated, ProtocolNegotiated

    class Http3Probe(QuicConnectionProtocol):
        def __init__(self, *args: Any, **kwargs: Any) -> None:
            super().__init__(*args, **kwargs)
            self._http = H3Connection(self._quic)
            self._pending: dict[int, PendingResponse] = {}
            self.negotiated_h3 = False

        def quic_event_received(self, event: Any) -> None:
            if isinstance(event, ProtocolNegotiated):
                self.negotiated_h3 = event.alpn_protocol == "h3"
            if isinstance(event, ConnectionTerminated):
                for pending in self._pending.values():
                    pending.fail("QUIC connection terminated before HTTP/3 response")
                self._pending.clear()
                return
            for frame in self._http.handle_event(event):
                if not isinstance(frame, (HeadersReceived, DataReceived)):
                    continue
                pending = self._pending.get(frame.stream_id)
                if pending is None:
                    continue
                try:
                    if isinstance(frame, HeadersReceived):
                        pending.on_headers(frame.headers, frame.stream_ended)
                    else:
                        pending.on_data(frame.data, frame.stream_ended)
                except SmokeFailure as exc:
                    pending.fail(str(exc))
                if pending.future.done():
                    self._pending.pop(frame.stream_id, None)

        async def request(
            self, method: str, path: str, body: bytes = b"",
            headers: tuple[tuple[bytes, bytes], ...] = (),
        ) -> tuple[int, bytes]:
            stream = self._quic.get_next_available_stream_id()
            pending = PendingResponse(self._loop.create_future())
            self._pending[stream] = pending
            self._http.send_headers(
                stream_id=stream,
                headers=[
                    (b":method", method.encode("ascii")),
                    (b":scheme", b"https"),
                    (b":authority", f"localhost:{port}".encode("ascii")),
                    (b":path", path.encode("ascii")),
                ] + list(headers),
                end_stream=not body,
            )
            if body:
                self._http.send_data(stream_id=stream, data=body, end_stream=True)
            self.transmit()
            return await asyncio.wait_for(pending.future, timeout=timeout)

    configuration = QuicConfiguration(alpn_protocols=["h3"], is_client=True, server_name="localhost")
    # Keep certificate and hostname verification enabled for the self-signed
    # localhost smoke certificate by trusting the exact generated certificate.
    configuration.verify_mode = ssl.CERT_REQUIRED
    if not ca_cert:
        raise SmokeFailure("HTTP/3 probe requires an explicit CA certificate")
    configuration.load_verify_locations(cafile=ca_cert)
    async with asyncio.timeout(timeout):
        async with connect(host, port, configuration=configuration, create_protocol=Http3Probe) as client:
            if not client.negotiated_h3:
                raise SmokeFailure("QUIC handshake did not negotiate HTTP/3 ALPN h3")
            status, body = await client.request("GET", "/health")
            validate_health(status, body)

            base_mcp_headers = (
                (b"content-type", b"application/json; charset=utf-8"),
                (b"accept", b"application/json, text/event-stream"),
                (b"mcp-protocol-version", MCP_VERSION.encode("ascii")),
                (b"mcp-method", b"server/discover"),
            )
            # A valid-token success alone would conceal an authentication bypass.
            for label, credential in (
                ("missing Bearer token", ()),
                ("invalid Bearer token", ((b"authorization", b"Bearer clever-smoke-invalid-token"),)),
            ):
                denied, _ = await client.request(
                    "POST", "/mcp", mcp_request("server/discover", 9),
                    headers=base_mcp_headers + credential,
                )
                validate_unauthorized(denied, label=label)

            mcp_headers = (
                (b"authorization", b"Bearer " + token.encode("utf-8")),
                (b"content-type", b"application/json; charset=utf-8"),
                (b"accept", b"application/json, text/event-stream"),
                (b"mcp-protocol-version", MCP_VERSION.encode("ascii")),
            )
            status, body = await client.request(
                "POST", "/mcp", mcp_request("server/discover", 1),
                headers=mcp_headers + ((b"mcp-method", b"server/discover"),),
            )
            validate_discovery(status, body)
            status, body = await client.request(
                "POST", "/mcp", mcp_request("tools/list", 2),
                headers=mcp_headers + ((b"mcp-method", b"tools/list"),),
            )
            validate_tools_list(status, body, required_name=expected_tool)
            if expected_tool is not None:
                status, body = await client.request(
                    "POST", "/mcp", mcp_request("tools/call", 3, tool_name=expected_tool),
                    headers=mcp_headers + (
                        (b"mcp-method", b"tools/call"),
                        (b"mcp-name", expected_tool.encode("utf-8")),
                    ),
                )
                validate_tool_call(status, body, expected_source=expected_source or "")


def main() -> int:
    parser = argparse.ArgumentParser(description="Fail-closed QUIC + HTTP/3 Native Image smoke")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--timeout", type=float, default=12.0)
    parser.add_argument("--ca-cert", required=True,
                        help="Required trust anchor for the exact test-server certificate")
    parser.add_argument("--expect-tool", help="Invoke this already-registered fixture Tool")
    parser.add_argument("--expect-source", help="Require the fixture's structuredContent.source")
    args = parser.parse_args()
    if not (1 <= args.port <= 65535) or not (0 < args.timeout <= 20):
        parser.error("port must be 1..65535 and timeout must be 0..20 seconds")
    if bool(args.expect_tool) != bool(args.expect_source):
        parser.error("--expect-tool and --expect-source must be supplied together")
    if not Path(args.ca_cert).is_file() or not os.access(args.ca_cert, os.R_OK):
        parser.error("--ca-cert must be an existing readable certificate file")
    token = os.environ.get("CLEVER_SMOKE_AUTH_TOKEN") or os.environ.get("CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN")
    if not token:
        parser.error("CLEVER_SMOKE_AUTH_TOKEN or CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN is required")
    try:
        asyncio.run(probe(
            args.host, args.port, token, args.timeout, args.ca_cert,
            args.expect_tool, args.expect_source,
        ))
    except Exception as exc:
        print(f"HTTP/3 strict smoke failed: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 1
    print("HTTP/3 strict smoke: verified TLS/ALPN h3, /health, denied anonymous/invalid Bearer, authenticated MCP discovery, tools/list" + (", and tools/call" if args.expect_tool else "") + " passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
