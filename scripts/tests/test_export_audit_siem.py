"""Drive the standalone exporter against two distinct HTTPS loopback origins."""

from collections import deque
import hashlib
import http.server
import json
import os
from pathlib import Path
import signal
import socket
import ssl
import subprocess
import sys
import threading
from types import SimpleNamespace
import unittest
from unittest import mock
from urllib.parse import parse_qs, urlsplit

from scripts import export_audit_siem as exporter

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts/export_audit_siem.py"
TLS = ROOT / "core/src/test/resources/icu/funkye/clever/localcatalog/tls"
AUDIT = "synthetic-source-credential"
RECEIVER = "synthetic-receiver-credential"


def security(key, reason="credential_rejected"):
    auth = reason in ("credential_rejected", "login_succeeded")
    return dict(id=key, timestamp=10, action="access", resource_type="security_event",
                resource_name="llm" if reason != "login_succeeded" else "local_login",
                user_id="private-actor", user_email="private-email", team_id="private-team",
                correlation_id="private-id", request_path="/private-path", content_sha256="private-hash",
                error_message="private-error", client_ip="private-address", requires_review=False,
                success=reason == "login_succeeded",
                context=dict(category="authentication" if auth else "authorization", reason=reason,
                             authorization=AUDIT, nested=[{"secret": "private-body"}]))


def page(*rows, more=False):
    cursor = dict(to=20, after_timestamp=rows[-1]["timestamp"], after_id=rows[-1]["id"]) if more else None
    return dict(schema="clever.audit.export.v1", order="timestamp_asc_id_asc", snapshot_to=20,
                items=rows, count=len(rows), limit=2, has_more=more, next_cursor=cursor)


class Receiver(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def handle_request(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        self.server.calls.append((self.command, self.path, self.headers, body))
        self.server.received.set()
        status, data = self.server.replies.popleft() if self.server.replies else (400, "unexpected")
        if isinstance(data, threading.Event):
            data.wait(10)
            data = {}
        if not isinstance(data, bytes):
            data = json.dumps(data).encode()
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            if status == 307:
                self.send_header("Location", self.server.redirect)
            self.end_headers()
            self.wfile.write(data)
        except OSError:
            pass  # Expected when the client times out, stops, or discards an oversized page.

    do_GET = do_POST = handle_request


class SiemTransportTest(unittest.TestCase):
    def test_ipv6_target_preserves_last_segment_and_uses_https_default_port(self):
        for suffix, port in (("", 443), (":8443", 8443)):
            with self.subTest(port=port), mock.patch("socket.getaddrinfo", side_effect=socket.gaierror) as resolve:
                url = exporter.endpoint("https://[2001:db8::1:443]" + suffix)
                with self.assertRaises(socket.gaierror):
                    exporter.exchange(url, "/", AUDIT, ssl.create_default_context(), 10, None)
                self.assertEqual(("2001:db8::1:443", port), resolve.call_args.args[:2])

    def test_equivalent_ipv6_origins_are_rejected_before_connecting(self):
        args = SimpleNamespace(from_ms=5, to_ms=20, page_size=2, max_pages=1, retries=0, timeout=10,
                               include_audit=False)
        with mock.patch.dict(os.environ, CLEVER_SIEM_GATEWAY="https://[::1]",
                             CLEVER_SIEM_WEBHOOK="https://[0:0:0:0:0:0:0:1]:443/ingest",
                             CLEVER_SIEM_AUDIT_TOKEN=AUDIT, CLEVER_SIEM_WEBHOOK_TOKEN=RECEIVER), \
                mock.patch("socket.getaddrinfo", side_effect=AssertionError("unexpected connection")):
            with self.assertRaises(ValueError):
                exporter.forward(args, {})

    def test_attempt_deadline_prevents_fallthrough_to_another_address(self):
        addresses = [(socket.AF_INET, socket.SOCK_STREAM, 0, "", (ip, 443)) for ip in ("192.0.2.1", "192.0.2.2")]
        args = SimpleNamespace(retries=1, timeout=10)
        report = {"retries": 0}
        url = exporter.endpoint("https://gateway.invalid")
        with mock.patch("socket.getaddrinfo", return_value=addresses), mock.patch("socket.socket") as sock, \
                mock.patch("time.sleep") as backoff:
            sock.return_value.connect.side_effect = lambda address: exporter.deadline(signal.SIGALRM, None)
            with self.assertRaisesRegex(exporter.ExportError, "retry_exhausted"):
                exporter.request(args, report, url, "/", AUDIT, ssl.create_default_context())
            self.assertEqual([mock.call(("192.0.2.1", 443))] * 2, sock.return_value.connect.call_args_list)
            backoff.assert_called_once_with(1)
            self.assertEqual(1, report["retries"])


class SiemExportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(TLS / "loopback-cert.pem", TLS / "loopback-key.pem")

        def listen():
            server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Receiver)
            cls.addClassCleanup(server.server_close)
            server.socket = tls.wrap_socket(server.socket, server_side=True)
            server.url = f"https://127.0.0.1:{server.server_port}"
            worker = threading.Thread(target=server.serve_forever, args=(0.02,))
            worker.start()
            cls.addClassCleanup(worker.join)
            cls.addClassCleanup(server.shutdown)
            return server

        cls.gateway, cls.sink = listen(), listen()
        cls.gateway.redirect, cls.sink.redirect = cls.sink.url, cls.gateway.url

    def setUp(self):
        for server in (self.gateway, self.sink):
            server.received = threading.Event()
            server.calls, server.replies = [], deque()
        self.env = dict(os.environ, SSL_CERT_FILE=str(TLS / "loopback-cert.pem"),
                        CLEVER_SIEM_GATEWAY=self.gateway.url, CLEVER_SIEM_WEBHOOK=self.sink.url + "/ingest",
                        CLEVER_SIEM_AUDIT_TOKEN=AUDIT, CLEVER_SIEM_WEBHOOK_TOKEN=RECEIVER)

    def start(self, *args):
        proc = subprocess.Popen([sys.executable, str(SCRIPT), "--from-ms", "5", "--to-ms", "20",
                                 "--page-size", "2", *args], env=self.env, stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, text=True)

        def cleanup():
            if proc.poll() is None:
                proc.kill()
                proc.communicate()

        self.addCleanup(cleanup)
        return proc

    def result(self, proc, expected):
        stdout, stderr = proc.communicate(timeout=12)
        self.assertEqual("", stderr)
        self.assertEqual(0 if expected == "success" else 1, proc.returncode)
        for secret in (AUDIT, RECEIVER, "private-", self.gateway.url, self.sink.url):
            self.assertNotIn(secret, stdout)
        report = json.loads(stdout)
        self.assertEqual(expected, report["outcome"])
        return report

    def test_retries_same_projection_before_advancing_and_keeps_credentials_separate(self):
        self.gateway.replies.extend([(200, page(security("a"), security("b", "access_denied"), more=True)),
                                     (200, page(security("c", "login_succeeded")))])
        self.sink.replies.extend([(503, "private-error"), (204, b""), (200, {}), (202, {})])
        report = self.result(self.start("--retries", "1"), "success")
        self.assertEqual((2, 3, 1, 0), tuple(report[k] for k in ("pages", "delivered", "retries", "unconfirmed")))
        self.assertEqual(2, len(self.gateway.calls))
        for i, (method, path, headers, body) in enumerate(self.gateway.calls):
            self.assertEqual(("GET", "/audit/export", b""), (method, urlsplit(path).path, body))
            self.assertEqual(["Bearer " + AUDIT], headers.get_all("Authorization"))
            self.assertNotIn(RECEIVER, str(headers))
            params = {"from": ["5"], "to": ["20"], "limit": ["2"], "resource_type": ["security_event"]}
            if i:
                params.update(after_timestamp=["10"], after_id=["b"])
            self.assertEqual(params, parse_qs(urlsplit(path).query))
        self.assertEqual(4, len(self.sink.calls))
        self.assertEqual(self.sink.calls[0][3], self.sink.calls[1][3])
        for (method, path, headers, raw), key, source in zip(self.sink.calls, "aabc", ["auth", "auth", "security", "auth"]):
            self.assertEqual(("POST", "/ingest"), (method, path))
            self.assertEqual(["Bearer " + RECEIVER], headers.get_all("Authorization"))
            self.assertNotIn(AUDIT, str(headers))
            for secret in (b"private-", AUDIT.encode(), RECEIVER.encode()):
                self.assertNotIn(secret, raw)
            event = json.loads(raw)
            self.assertEqual({"schema", "source", "event_id", "timestamp_ms", "resource_type", "action",
                              "success", "requires_review", "category", "reason", "operation"}, set(event))
            self.assertEqual(hashlib.sha256(key.encode()).hexdigest(), headers["Idempotency-Key"])
            self.assertEqual(headers["Idempotency-Key"], event["event_id"])
            self.assertEqual(source, event["source"])

    def test_audit_is_opt_in_and_export_records_do_not_feed_back(self):
        row = dict(security("a"), resource_type="private-resource", action="update")
        own = dict(security("b"), resource_type="audit", action="export")
        self.gateway.replies.extend([(200, page(row)), (200, page(row, own))])
        self.result(self.start(), "invalid_page")
        self.assertFalse(self.sink.calls)
        self.sink.replies.append((204, b""))
        report = self.result(self.start("--include-audit"), "success")
        self.assertNotIn("resource_type", self.gateway.calls[-1][1])
        self.assertEqual((1, 1), (report["delivered"], report["excluded_exports"]))
        raw = self.sink.calls[0][3]
        self.assertNotIn(b"private-", raw)
        event = json.loads(raw)
        self.assertEqual(("audit", "update", "other"), (event["source"], event["action"], event["resource_type"]))
        self.assertNotIn("context", event)

    def test_source_denial_or_redirect_does_not_send_anything(self):
        for status in (401, 403, 307):
            self.gateway.replies.append((status, "private-body"))
            report = self.result(self.start(), "rejected")
            self.assertEqual(("source", status, 0), (report["stage"], report["http_status"], report["retries"]))
        self.assertFalse(self.sink.calls)

    def test_fail_closed_on_invalid_rows_order_boundaries_or_oversize(self):
        valid = security("a")
        for data in (dict(page(valid), snapshot_to=21), page(valid, security("a")),
                     dict(page(valid, more=True), next_cursor={"after_id": "fake"}),
                     page(valid, security("b", "private-reason")), page(dict(valid, timestamp=21)),
                     page(dict(valid, success="false")), b'{"items":[],"items":[]}',
                     b"\xff", b"x" * (4 * 1024 * 1024 + 1)):
            self.gateway.replies.append((200, data))
            self.result(self.start(), "oversized_page" if isinstance(data, bytes) and len(data) > 100 else "invalid_page")
        self.assertFalse(self.sink.calls)

    def test_receiver_exhaustion_never_overtakes_or_reads_the_next_page(self):
        self.gateway.replies.append((200, page(security("a"), security("b"), more=True)))
        self.sink.replies.extend([(429, "private-rate-limit"), (502, "private-error")])
        report = self.result(self.start("--retries", "1"), "retry_exhausted")
        self.assertEqual(("receiver", 502, 1, 2), tuple(report[k] for k in ("stage", "http_status", "retries", "unconfirmed")))
        self.assertEqual(1, len(self.gateway.calls))
        self.assertEqual(2, len(self.sink.calls))
        self.assertEqual(self.sink.calls[0][3], self.sink.calls[1][3])

    def test_source_retry_and_permission_loss_between_pages_stop_at_last_ack(self):
        quota = dict(security("a"), context={"reason": "quota_exceeded", "category": "rate_limit"})
        self.gateway.replies.extend([(503, "private-failure"), (200, page(quota, more=True)), (401, "private-revoked")])
        self.sink.replies.append((202, {}))
        report = self.result(self.start("--retries", "1"), "rejected")
        self.assertEqual(("source", 401, 1, 1), tuple(report[k] for k in ("stage", "http_status", "retries", "delivered")))
        self.assertEqual(self.gateway.calls[0][1], self.gateway.calls[1][1])
        self.assertIn("after_id=a", self.gateway.calls[2][1])
        self.assertEqual(1, len(self.sink.calls))
        event = json.loads(self.sink.calls[0][3])
        self.assertEqual(("security", "rate_limit", "quota_exceeded"),
                         (event["source"], event["category"], event["reason"]))

    def test_repeated_page_stops_without_resending_or_following_a_caller_cursor(self):
        first = page(security("a"), more=True)
        self.gateway.replies.extend([(200, first), (200, first)])
        self.sink.replies.append((200, {}))
        report = self.result(self.start(), "invalid_page")
        self.assertEqual((1, 1), (report["pages"], report["delivered"]))
        self.assertEqual(1, len(self.sink.calls))

    def test_receiver_redirect_does_not_forward_its_credential(self):
        self.gateway.replies.append((200, page(security("a"))))
        self.sink.replies.append((307, "private-body"))
        report = self.result(self.start(), "rejected")
        self.assertEqual(("receiver", 1), (report["stage"], report["unconfirmed"]))
        self.assertEqual(1, len(self.gateway.calls))
        self.assertEqual(1, len(self.sink.calls))

    def test_interruption_of_slow_receiver_stops_before_next_record(self):
        release = threading.Event()
        self.gateway.replies.append((200, page(security("a"), security("b"), more=True)))
        self.sink.replies.append((200, release))
        proc = self.start()
        try:
            self.assertTrue(self.sink.received.wait(5))
            self.assertEqual(1, len(self.gateway.calls))
            proc.send_signal(signal.SIGTERM)
            report = self.result(proc, "stopped")
            self.assertEqual((0, 2), (report["delivered"], report["unconfirmed"]))
            self.assertEqual(1, len(self.sink.calls))
        finally:
            release.set()

    def test_source_timeout_and_page_limit_are_visible(self):
        release = threading.Event()
        self.gateway.replies.append((200, release))
        try:
            report = self.result(self.start("--timeout", "1", "--retries", "0"), "retry_exhausted")
            self.assertEqual("source", report["stage"])
        finally:
            release.set()
        self.gateway.replies.append((200, page(security("a"), more=True)))
        self.sink.replies.append((200, {}))
        report = self.result(self.start("--max-pages", "1"), "page_limit")
        self.assertEqual((1, 1), (report["pages"], report["delivered"]))

    def test_invalid_settings_and_untrusted_certificates_make_no_http_requests(self):
        for key, value in (("WEBHOOK", "http://127.0.0.1/"), ("GATEWAY", "https://private-login@example.org"),
                           ("WEBHOOK", self.sink.url + "/?key=private-value"), ("WEBHOOK", self.gateway.url),
                           ("AUDIT_TOKEN", "bad\r\nprivate-header"), ("WEBHOOK_TOKEN", AUDIT)):
            with self.subTest(key=key):
                name = "CLEVER_SIEM_" + key
                old = self.env[name]
                self.env[name] = value
                self.result(self.start(), "invalid_configuration")
                self.env[name] = old
        self.env["SSL_CERT_FILE"] = str(TLS / "dns-cert.pem")
        self.result(self.start(), "tls_verification_failed")
        self.assertFalse(self.gateway.calls)
        self.assertFalse(self.sink.calls)
