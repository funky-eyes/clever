"""Black-box tests for the one-request, operator-only correlation profile."""

from collections import deque
from copy import deepcopy
import http.server
import json
import os
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile
import threading
import unittest

from scripts import export_llm_correlation as export

ROOT = Path(__file__).resolve().parents[2]
TLS = ROOT / "core/src/test/resources/icu/funkye/clever/localcatalog/tls"
TEAM = "bd87e96a-c61b-44ce-8b99-14d33283fca4"
REQUEST = "b01d85b7-1c84-4a2d-a383-a9686ca4cc01"
TOKEN = "private-session-credential"


def attempt(n, outcome="success", *, fallback=False, operation="chat", streaming=False):
    return dict(attempt=n, operation=operation, fallback=fallback, streaming=streaming,
                outcome=outcome, provider_id=f"private-target-{fallback}", provider_model="private-model",
                alias="private-alias", started_ms=1234, duration_ns=5678, tokens={"input": 123},
                account_id="private-account", metadata={"prompt": "private-prompt", "bearer": TOKEN})


def reports(rows, reason="completed", status=200, **extra):
    diagnostic = dict(request_id=REQUEST, attempts=deepcopy(rows[:9]))
    view = dict(alias="private-alias", status=status, reason=reason, strategy="failover",
                selected_provider_id=rows[-1]["provider_id"] if rows else None,
                attempts=deepcopy(rows), skips=[{"reason": "private-message"}])
    view.update(extra)
    return diagnostic, dict(request_id=REQUEST, explanation=view, subject="private-caller")


class Gateway(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        self.server.reads.append((self.path, self.headers.get_all("Authorization")))
        status, document = self.server.replies.popleft() if self.server.replies else (500, {})
        body = document if isinstance(document, bytes) else json.dumps(document).encode()
        try:
            self.send_response(status)
            if status == 307:
                self.send_header("Location", "/private-redirection")
            self.send_header("Cache-Control", self.server.cache_control)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except OSError:
            pass  # Peer has rejected the status or response size.


class LlmCorrelationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(TLS / "loopback-cert.pem", TLS / "loopback-key.pem")
        server = cls.gateway = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Gateway)
        cls.addClassCleanup(server.server_close)
        server.socket = tls.wrap_socket(server.socket, server_side=True)
        cls.origin = f"https://127.0.0.1:{server.server_port}"
        worker = threading.Thread(target=server.serve_forever, args=(0.02,))
        worker.start()
        cls.addClassCleanup(worker.join)
        cls.addClassCleanup(server.shutdown)

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.credential = Path(temp.name) / "token"
        self.credential.write_text(TOKEN + "\n")
        self.credential.chmod(0o600)
        self.gateway.reads, self.gateway.replies = [], deque()
        self.gateway.cache_control = "no-store"

    def run_cli(self, *replies, enabled=True, team=TEAM, origin=None, token=None, extra=()):
        self.gateway.reads.clear()
        self.gateway.replies = deque(replies)
        args = [sys.executable, "-B", str(ROOT / "scripts/export_llm_correlation.py"),
                "--gateway", origin or self.origin, "--token-file", str(token or self.credential),
                "--team", team, "--request-id", REQUEST, *extra]
        if enabled:
            args.append("--enabled")
        result = subprocess.run(args, capture_output=True, timeout=15, text=True,
                                env=dict(os.environ, SSL_CERT_FILE=str(TLS / "loopback-cert.pem"),
                                         HTTPS_PROXY="http://127.0.0.1:1"))
        for secret in ("private-", TEAM, str(self.credential)):
            self.assertNotIn(secret, result.stdout + result.stderr)
        self.assertNotIn(REQUEST, result.stderr)
        report = json.loads(result.stderr)
        self.assertEqual({"result", "exported", "overflow"}, set(report))
        if result.returncode:
            self.assertEqual("", result.stdout)
            self.assertEqual(0, report["exported"])
            return report, None
        self.assertEqual({"result": "ok", "exported": 1, "overflow": 0}, report)
        self.assertEqual(1, len(result.stdout.splitlines()))
        return report, json.loads(result.stdout)

    def test_same_target_retry_then_fallback_has_one_verified_request_outcome(self):
        rows = [attempt(1, "timeout"), attempt(2, "upstream_error"), attempt(3, fallback=True)]
        first, second = reports(rows)
        second["explanation"]["attempts"][0]["reason"] = "upstream_timeout"
        second["explanation"]["attempts"][1]["reason"] = "private-provider-error"
        report, event = self.run_cli((200, first), (200, second))
        self.assertEqual("ok", report["result"])
        self.assertEqual({"schema": "clever.llm.correlation.v1", "request_id": REQUEST,
                          "status": 200, "outcome": "success", "cache": "none",
                          "attempts": [dict(attempt=i, operation="chat", streaming=False,
                                            fallback=i == 3, outcome=o)
                                       for i, o in enumerate(("timeout", "upstream_error", "success"), 1)]},
                         event)
        self.assertEqual([(f"/teams/{TEAM}/llm/usage/{kind}?request_id={REQUEST}", ["Bearer " + TOKEN])
                          for kind in ("attempts", "explain")], self.gateway.reads)

    def test_cache_error_and_guarded_stream_keep_request_and_attempt_outcomes_separate(self):
        for rows, reason, status, outcome, cache in (
                ([], "cache_hit", 200, "success", "exact"),
                ([attempt(1, operation="embeddings")], "semantic_cache_hit", 200, "success", "semantic"),
                ([], "model_access_denied", 403, "error", "none"),
                ([attempt(1, "upstream_error")], "private-upstream-error", 502, "error", "none"),
                ([attempt(1, streaming=True)], "guardrail_blocked", 200, "error", "none"),
                ([attempt(1, streaming=True)], "stream_guardrail_pending", 200, "pending", "none"),
                ([attempt(1)], "historical_attempts_only", None, "unknown", "unknown")):
            with self.subTest(reason=reason):
                first, second = reports(rows, reason, status, selected_provider_id=None)
                _, event = self.run_cli((200, first), (200, second))
                self.assertEqual((status, outcome, cache, len(rows)),
                                 (event["status"], event["outcome"], event["cache"], len(event["attempts"])))

    def test_different_authorization_scope_no_data_or_lost_operator_access_is_not_exported(self):
        first, second = reports([attempt(1)])
        for code in (401, 403, 307, 503):
            report, _ = self.run_cli((code, {"reason": "private-rejection"}))
            self.assertEqual("rejected", report["result"])
            self.assertEqual(1, len(self.gateway.reads))
        for code, reply in ((403, {}), (200, dict(request_id=REQUEST, explanation=None)),
                            (200, dict(request_id=REQUEST, explanation={"reason": "cache_hit", "status": 200}))):
            _, event = self.run_cli((200, first), (code, reply))
            self.assertIsNone(event)
        for bad_first in (dict(first, request_id=TEAM), dict(first, team_id=REQUEST)):
            _, event = self.run_cli((200, bad_first), (200, second))
            self.assertIsNone(event)
            self.assertEqual(1, len(self.gateway.reads))

    def test_disabled_untrusted_origin_bad_team_and_unsafe_token_are_rejected_before_io(self):
        for options in (dict(enabled=False), dict(origin=self.origin.replace("https:", "http:")),
                        dict(origin=self.origin + "?private-secret"), dict(team="@platform"),
                        dict(team=TEAM + "/../"), dict(extra=("--token", TOKEN))):
            report, _ = self.run_cli(**options)
            self.assertEqual("disabled" if options.get("enabled") is False else "invalid_configuration",
                             report["result"])
            self.assertEqual([], self.gateway.reads)
        link = self.credential.with_name("link")
        link.symlink_to(self.credential)
        self.assertEqual("invalid_configuration", self.run_cli(token=link)[0]["result"])
        self.credential.chmod(0o644)
        self.assertEqual("invalid_configuration", self.run_cli()[0]["result"])
        self.assertEqual([], self.gateway.reads)

    def test_overflow_drops_whole_event_and_counts_once(self):
        first, second = reports([attempt(n) for n in range(1, 12)])
        for replies in (((200, b"x" * (export.MAX_BYTES + 1)),),
                        ((200, first), (200, second)),
                        ((200, first), (200, b"x" * (export.MAX_BYTES + 1)))):
            report, event = self.run_cli(*replies)
            self.assertIsNone(event)
            self.assertEqual({"result": "overflow", "overflow": 1, "exported": 0}, report)

    def test_invalid_duplicate_or_disagreeing_snapshots_never_write_partial_output(self):
        first, second = reports([attempt(1)])
        for bad in (dict(second, request_id=TEAM), dict(second, team_id=REQUEST),
                    b'{"request_id":"private","request_id":"' + REQUEST.encode() + b'"}',
                    b'{"value":"\xff"}', b'{}{}'):
            self.assertIsNone(self.run_cli((200, first), (200, bad))[1])
        for mutation in (dict(attempt=True), dict(attempt=2), dict(outcome="timeout"), dict(fallback=0),
                         dict(provider_id="private-different"), dict(alias="private-other"), dict(streaming=True)):
            altered = deepcopy(second)
            altered["explanation"]["attempts"][0].update(mutation)
            self.assertIsNone(self.run_cli((200, first), (200, altered))[1])

    def test_only_matching_terminal_stream_state_and_complete_ordered_rows_are_exported(self):
        rows = [attempt(1, operation="embeddings")]
        rows.extend(attempt(n, "upstream_error", streaming=True) for n in range(2, 10))
        rows.append(attempt(10, "client_closed", streaming=True, fallback=True))
        first, second = reports(rows, "stream_opened", attempt_outcome="client_closed")
        _, event = self.run_cli((200, first), (200, second))
        self.assertEqual("client_closed", event["outcome"])
        self.assertEqual(10, len(event["attempts"]))
        self.assertEqual(10, event["attempts"][-1]["attempt"])
        for changes in (dict(attempt_outcome="success"), dict(selected_provider_id="private-other"),
                        dict(status=503), dict(reason="completed")):
            altered = deepcopy(second)
            altered["explanation"].update(changes)
            self.assertEqual("inconsistent", self.run_cli((200, first), (200, altered))[0]["result"])
        _, pending = self.run_cli(*[(200, d) for d in reports(
            [attempt(1, "pending", streaming=True)], "stream_opened", attempt_outcome="pending")])
        self.assertEqual("pending", pending["outcome"])

    def test_untrusted_fields_never_become_labels_or_fake_terminal_success(self):
        for rows, reason, status in (([attempt(1, operation="private-model")], "completed", 200),
                                     ([attempt(1, "private-reason")], "completed", 200),
                                     ([attempt(1, "timeout")], "completed", 200),
                                     ([attempt(1)], "cache_hit", 200), ([], "cache_hit", 503),
                                     ([attempt(2)], "completed", 200), ([], "completed", True),
                                     ([attempt(1)], "private-success", 200)):
            first, second = reports(rows, reason, status)
            self.assertIsNone(self.run_cli((200, first), (200, second))[1])

    def test_broken_permissions_and_ambiguous_documents_do_not_release_data(self):
        first, second = reports([attempt(1)])
        valid = json.dumps(second).encode()
        duplicate = b'{"request_id":"private-wrong-id",' + valid[1:]
        self.assertIsNone(self.run_cli((200, first), (200, duplicate))[1])
        self.assertIsNone(self.run_cli((200, first), (200, valid + b" {}"))[1])
        self.credential.write_text(TOKEN + "\r\nAuthorization: private-token")
        self.assertEqual("invalid_configuration", self.run_cli()[0]["result"])
        self.assertEqual([], self.gateway.reads)

    def test_terminal_state_requires_matching_attempts_even_when_both_views_agree(self):
        for rows, extra in (([attempt(1)], dict(reason="stream_opened", attempt_outcome="success")),
                            ([attempt(1, "pending", streaming=True)], dict(reason="completed")),
                            ([attempt(1, operation="embeddings")], dict(reason="cache_hit")),
                            ([attempt(1)], dict(reason="completed", attempt_outcome="success"))):
            first, second = reports(rows, selected_provider_id=None, **extra)
            self.assertEqual("inconsistent", self.run_cli((200, first), (200, second))[0]["result"])

    def test_origin_cannot_use_ambiguous_ipv6_authority(self):
        self.assertEqual(("::1", 443), export.endpoint("https://[::1]"))
        self.assertEqual(("::1", 8443), export.endpoint("https://[::1]:8443"))
        for origin in ("https://[::1]ignored", "https://private@localhost", "https://[::1]:"):
            with self.assertRaises(ValueError):
                export.endpoint(origin)

    def test_tenth_attempt_only_extends_a_semantic_probe_and_a_cacheable_response_is_rejected(self):
        first, second = reports([attempt(n, "upstream_error") for n in range(1, 10)] + [attempt(10)])
        self.assertEqual("inconsistent", self.run_cli((200, first), (200, second))[0]["result"])
        first, second = reports([], "stream_opened")
        _, event = self.run_cli((200, first), (200, second))
        self.assertEqual("pending", event["outcome"])
        self.gateway.cache_control = "public"
        self.assertEqual("invalid_response", self.run_cli((200, first), (200, second))[0]["result"])
        self.assertEqual(1, len(self.gateway.reads))
