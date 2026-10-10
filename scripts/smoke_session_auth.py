#!/usr/bin/env python3
"""Release-only JWT session lifecycle smoke against the actual JVM/Native server.

Uses Python stdlib HTTPS with certificate and hostname validation. Credentials
come from ephemeral workflow environment variables, never command arguments.
"""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
import ssl
import sys
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import (HTTPRedirectHandler, HTTPSHandler, ProxyHandler,
                            Request, build_opener)

MAX_RESPONSE_BYTES = 64 * 1024
SESSION_TOKEN = re.compile(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+")


class SessionSmokeFailure(RuntimeError):
    """A real authentication, persistence, or session-revocation failure."""


def expect_status(status: int, expected: int, label: str) -> None:
    if status != expected:
        raise SessionSmokeFailure(f"{label}: expected HTTP {expected}, got {status}")


def json_object(body: bytes, label: str) -> dict:
    if len(body) > MAX_RESPONSE_BYTES:
        raise SessionSmokeFailure(f"{label}: oversized response")
    try:
        payload = json.loads(body)
    except (ValueError, UnicodeDecodeError) as exc:
        raise SessionSmokeFailure(f"{label}: invalid JSON response") from exc
    if not isinstance(payload, dict):
        raise SessionSmokeFailure(f"{label}: JSON object required")
    return payload


def exercise_session(client, username: str, password: str) -> None:
    """Validate signing, catalog lookup, authorization, logout, and revocation."""
    status, body = client.request(
        "POST", "/auth/login", payload={"username": username, "password": password})
    expect_status(status, 200, "session login")
    login = json_object(body, "session login")
    token = login.get("access_token")
    if (not isinstance(token, str) or SESSION_TOKEN.fullmatch(token) is None
            or login.get("token_type", "").lower() != "bearer"
            or login.get("token_use") != "session"
            or type(login.get("expires_in")) is not int or login["expires_in"] <= 0):
        raise SessionSmokeFailure("session login: invalid signed session token response")

    status, body = client.request("GET", "/auth/sessions", token=token)
    expect_status(status, 200, "active session catalog")
    sessions = json_object(body, "active session catalog")
    records = sessions.get("sessions")
    if (not isinstance(records, list) or not records
            or not any(isinstance(item, dict) and item.get("current") is True
                       and isinstance(item.get("session_id"), str) and item["session_id"]
                       for item in records)):
        raise SessionSmokeFailure("active session catalog: current session is missing")

    status, _ = client.request("GET", "/tools", token=token)
    expect_status(status, 200, "JWT-authorized management")

    status, _ = client.request("POST", "/auth/logout", token=token)
    expect_status(status, 204, "session logout")

    status, _ = client.request("GET", "/auth/sessions", token=token)
    expect_status(status, 401, "revoked session catalog")
    status, _ = client.request("GET", "/tools", token=token)
    expect_status(status, 401, "revoked management access")


class NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        # A redirect to a different endpoint must never count as login success.
        return None


class SessionHttpsClient:
    def __init__(self, base_url: str, ca_cert: str):
        parsed = urlsplit(base_url)
        if (parsed.scheme != "https" or parsed.hostname not in ("127.0.0.1", "localhost")
                or parsed.path not in ("", "/") or parsed.query or parsed.fragment
                or parsed.username is not None or parsed.password is not None
                or parsed.port is None or parsed.port < 1):
            raise SessionSmokeFailure("session smoke requires a loopback HTTPS base URL with a port")
        if not ca_cert or not Path(ca_cert).is_file():
            raise SessionSmokeFailure("session smoke requires the generated CLEVER_TLS_CERT")
        context = ssl.create_default_context(cafile=ca_cert)
        self.base_url = base_url.rstrip("/")
        self.opener = build_opener(ProxyHandler({}), NoRedirects(),
                                   HTTPSHandler(context=context))

    def request(self, method: str, path: str, *, payload=None, token: str | None = None):
        if not path.startswith("/") or path.startswith("//"):
            raise SessionSmokeFailure("invalid smoke request path")
        headers = {"accept": "application/json"}
        if token is not None:
            headers["authorization"] = "Bearer " + token
        data = None if payload is None else json.dumps(payload).encode("utf-8")
        if payload is not None:
            headers["content-type"] = "application/json"
        elif method == "POST":
            data = b""
        request = Request(self.base_url + path, data=data, headers=headers, method=method)
        try:
            response = self.opener.open(request, timeout=8)
        except HTTPError as exc:
            response = exc
        with response:
            body = response.read(MAX_RESPONSE_BYTES + 1)
            return response.status, body


def main() -> int:
    keys = ("CLEVER_SMOKE_BASE_URL", "CLEVER_TLS_CERT", "CLEVER_JWT_SECRET",
            "CLEVER_BOOTSTRAP_ADMIN_USERNAME", "CLEVER_BOOTSTRAP_ADMIN_PASSWORD")
    missing = [key for key in keys if not os.environ.get(key)]
    if missing:
        print("Release JWT session smoke: missing environment " + ", ".join(missing),
              file=sys.stderr)
        return 2
    try:
        client = SessionHttpsClient(os.environ["CLEVER_SMOKE_BASE_URL"],
                                    os.environ["CLEVER_TLS_CERT"])
        exercise_session(client, os.environ["CLEVER_BOOTSTRAP_ADMIN_USERNAME"],
                         os.environ["CLEVER_BOOTSTRAP_ADMIN_PASSWORD"])
    except Exception as exc:
        print(f"Release JWT session smoke failed: {type(exc).__name__}: {exc}",
              file=sys.stderr)
        return 1
    print("Release JWT session smoke: login, persisted session, management RBAC, "
          "logout, and revocation passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
