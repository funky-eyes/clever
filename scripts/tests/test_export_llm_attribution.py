"""The batch exporter may read one authorized team window and emit validated rows only."""

from collections import deque
import http.client
import http.server
import io
import json
import os
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch

from scripts import export_llm_attribution as export
from scripts.tests.test_export_llm_correlation import Gateway, ROOT, TEAM, TLS, TOKEN

USER, ISSUER, MAPPING = "a" * 64, "b" * 64, "c" * 64


def item(user=None, issuer=None, mapping=None, **changes):
    row = dict(user_key=user, issuer_key=issuer, mapping_key=mapping, requests=2, attempts=3,
               reported_attempts=1, estimated_attempts=1, input_tokens=2, output_tokens=3,
               total_tokens=7, estimated_total_tokens=11)
    return {**row, **changes}


def report(*rows, group="identity", start=0, end=86400000):
    return dict(team_id=TEAM, from_ms=start, to_ms=end, group_by=group, items=list(rows))


class AttributionResponseTest(unittest.TestCase):
    def read_http(self, headers, body):
        wire = b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nCache-Control: no-store\r\n"
        socket = Mock()
        socket.makefile.return_value = io.BytesIO(wire + headers + b"\r\n" + body)
        response = http.client.HTTPResponse(socket)
        response.begin()
        with patch.object(http.client, "HTTPSConnection") as connection:
            transport = connection.return_value
            transport.getresponse.return_value = response
            try:
                return export.read(("127.0.0.1", 443), TOKEN, "/")
            finally:
                transport.close.assert_called_once_with()
                self.assertTrue(response.closed)

    def test_chunked_body_is_bounded_even_without_length(self):
        for size in (export.MAX_BYTES, export.MAX_BYTES + 1):
            raw = b"{}" + b" " * (size - 2)
            chunk = f"{size:x}\r\n".encode() + raw + b"\r\n0\r\n\r\n"
            headers = b"Transfer-Encoding: chunked\r\n"
            if size == export.MAX_BYTES:
                self.assertEqual(self.read_http(headers, chunk), {})
            else:
                with self.assertRaisesRegex(export.common.Invalid, "overflow"):
                    self.read_http(headers, chunk)

    def test_conflicting_headers_and_short_bodies_close_the_connection(self):
        for header in (b"Content-Type: text/html", b"Cache-Control: public", b"Content-Encoding: gzip",
                       b"Content-Length: 3", b"Content-Length: -1", b"Content-Length: 2\r\nContent-Length: 2",
                       b"Transfer-Encoding: chunked\r\nContent-Length: 2"):
            with self.subTest(header=header), self.assertRaisesRegex(export.common.Invalid, "invalid_response"):
                self.read_http(header + b"\r\n", b"{}")

    def test_unreported_attempts_are_distinct_from_zero_reported_tokens(self):
        pending = item(requests=1, attempts=1, reported_attempts=0, estimated_attempts=0, input_tokens=0,
                       output_tokens=0, total_tokens=0, estimated_total_tokens=0)
        reported = dict(pending, reported_attempts=1, user_key=USER)
        events = export.rows(report(pending, reported), TEAM, 0, 86400000, "identity")
        self.assertEqual([row["reported_attempts"] for row in events], [0, 1])
        self.assertEqual([row["total_tokens"] for row in events], [0, 0])


class AttributionExportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(TLS / "loopback-cert.pem", TLS / "loopback-key.pem")
        server = cls.gateway = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Gateway)
        cls.addClassCleanup(server.server_close)
        server.socket = context.wrap_socket(server.socket, server_side=True)
        cls.origin = f"https://127.0.0.1:{server.server_port}"
        thread = threading.Thread(target=server.serve_forever, args=(0.02,))
        thread.start()
        cls.addClassCleanup(thread.join)
        cls.addClassCleanup(server.shutdown)

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.token = Path(temp.name) / "token"
        self.token.write_text(TOKEN + "\n")
        self.token.chmod(0o600)
        self.gateway.cache_control = "no-store"

    def run_cli(self, reply, *, status=200, group=None, start="0", end="86400000", enabled=True,
                gateway=None, team=TEAM, extra=(), trusted=True):
        self.gateway.reads = []
        self.gateway.replies = deque([(status, reply)])
        args = [sys.executable, "-B", str(ROOT / "scripts/export_llm_attribution.py"),
                "--gateway", gateway or self.origin, "--team", team, "--token-file", str(self.token),
                "--from-ms", start, "--to-ms", end, *extra]
        if group is not None:
            args.extend(["--group-by", group])
        if enabled:
            args.append("--enabled")
        env = dict(os.environ, SSL_CERT_FILE=str(TLS / "loopback-cert.pem") if trusted else os.devnull,
                   HTTPS_PROXY="http://127.0.0.1:1", https_proxy="http://127.0.0.1:1",
                   NO_PROXY="", no_proxy="")
        result = subprocess.run(args, env=env, capture_output=True, timeout=20, text=True)
        for secret in ("private-", TEAM, str(self.token), self.origin):
            self.assertNotIn(secret, result.stdout + result.stderr)
        for key in (USER, ISSUER, MAPPING):
            self.assertNotIn(key, result.stderr)
        stats = json.loads(result.stderr)
        self.assertEqual(set(stats), {"result", "exported", "overflow"})
        if result.returncode != 0:
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stdout, "")
            self.assertEqual(stats["exported"], 0)
            self.assertEqual(stats["overflow"], int(stats["result"] == "overflow"))
            return stats["result"], []
        rows = [json.loads(line) for line in result.stdout.splitlines()]
        self.assertEqual(stats, {"result": "ok", "exported": len(rows), "overflow": 0})
        return "ok", rows

    def test_one_authorized_get_preserves_only_opaque_dimensions_and_counts(self):
        rows = [item(), item(USER), item(USER, ISSUER), item(USER, ISSUER, MAPPING, total_tokens=10**38 - 1)]
        result, events = self.run_cli(report(*rows))
        self.assertEqual("ok", result)
        self.assertEqual([dict(schema="clever.llm.attribution.v1", from_ms=0, to_ms=86400000,
                               group_by="identity", **row) for row in rows], events)
        self.assertEqual(self.gateway.reads, [(f"/teams/{TEAM}/llm/usage/attribution?"
                                             "from_ms=0&to_ms=86400000&group_by=identity", ["Bearer " + TOKEN])])

    def test_rollups_and_empty_latest_window(self):
        for group, rows in (("user", [item(), item(USER)]), ("issuer", [item(), item(None, ISSUER)]),
                            ("mapping", [item(), item(None, ISSUER), item(None, ISSUER, MAPPING)])):
            with self.subTest(group=group):
                result, events = self.run_cli(report(*rows, group=group), group=group)
                self.assertEqual("ok", result)
                self.assertEqual([dict(schema="clever.llm.attribution.v1", from_ms=0, to_ms=86400000,
                                       group_by=group, **row) for row in rows], events)
                self.assertTrue(self.gateway.reads[0][0].endswith("&group_by=" + group))
        self.assertEqual(("ok", []), self.run_cli(report(start=253402300799998, end=253402300799999),
                                                  start="253402300799998", end="253402300799999"))

    def test_timeout_closes_transport_and_restores_the_alarm_handler(self):
        args = Mock(team=TEAM, from_ms="0", to_ms="1", group_by="issuer", gateway=self.origin,
                    token_file=self.token)
        handler = export.signal.getsignal(export.signal.SIGALRM)
        with (patch.object(http.client, "HTTPSConnection") as connection,
              patch.object(export.signal, "alarm") as alarm):
            transport = connection.return_value
            transport.getresponse.side_effect = lambda: export.common.deadline(None, None)
            with self.assertRaisesRegex(export.common.Invalid, "timeout"):
                export.export_window(args)
            transport.close.assert_called_once_with()
            self.assertEqual([entry.args[0] for entry in alarm.call_args_list], [15, 0])
            self.assertEqual(handler, export.signal.getsignal(export.signal.SIGALRM))

    def test_rejected_configuration_never_sends_credentials(self):
        for options in (dict(enabled=False), dict(team="@platform"), dict(team=TEAM + "/../"),
                        dict(gateway="http://127.0.0.1:1"), dict(gateway=self.origin + "?private-secret"),
                        dict(start="00"), dict(start="-1"), dict(start="0.0"), dict(end="+2"),
                        dict(end="86400001"), dict(end="0"), dict(start="2", end="1"),
                        dict(start="253402300799999", end="253402300800000"),
                        dict(group="subject"), dict(extra=("--request-id", TOKEN)),
                        dict(extra=("--token", TOKEN)), dict(extra=("--gateway", self.origin))):
            with self.subTest(options=options):
                reason = "disabled" if options.get("enabled") is False else "invalid_configuration"
                self.assertEqual((reason, []), self.run_cli(report(), **options))
                self.assertFalse(self.gateway.reads)
        self.token.chmod(0o644)
        self.assertEqual(("invalid_configuration", []), self.run_cli(report()))
        self.assertFalse(self.gateway.reads)
        original = self.token.rename(self.token.with_name("real"))
        original.chmod(0o600)
        self.token.symlink_to(original)
        self.assertEqual(("invalid_configuration", []), self.run_cli(report()))
        self.assertFalse(self.gateway.reads)

    def test_authorization_errors_redirects_and_untrusted_tls_are_not_retried(self):
        for status in (307, 400, 401, 403, 404, 429, 503):
            with self.subTest(status=status):
                self.assertEqual(("rejected", []), self.run_cli({"detail": TOKEN}, status=status))
                self.assertEqual(1, len(self.gateway.reads))
        self.assertEqual(("failed", []), self.run_cli(report(), trusted=False))
        self.assertFalse(self.gateway.reads)
        self.gateway.cache_control = "private"
        self.assertEqual(("invalid_response", []), self.run_cli(report()))

    def test_wrong_scope_truncation_and_malformed_envelopes_never_export_a_prefix(self):
        first = report(item(USER), item(USER, ISSUER))
        for reply in (dict(first, team_id="00000000-0000-0000-0000-000000000000"), dict(first, from_ms=False),
                      dict(first, to_ms=100), dict(first, group_by="user"), dict(first, items={}),
                      dict(first, next_cursor=TOKEN), dict(first, issuer="private-issuer"),
                      report(item(USER), item(USER)), report(item(USER), item(USER, ISSUER, email=TOKEN)),
                      b'{"items":"private-data","items":[]}', b'{"value":"\xff"}', b'{}{}'):
            self.assertEqual(("invalid_response", []), self.run_cli(reply))
            self.assertEqual(1, len(self.gateway.reads))

    def test_byte_and_row_limits_reject_the_whole_document(self):
        rows = [item(f"{i:064x}") for i in range(1001)]
        status, events = self.run_cli(report(*rows[:1000]))
        self.assertEqual(("ok", 1000), (status, len(events)))
        for reply in (report(*rows), b"x" * (export.MAX_BYTES + 1)):
            self.assertEqual(("overflow", []), self.run_cli(reply))

    def test_noncanonical_dimensions_are_not_released(self):
        for group, bad in (("identity", item(None, ISSUER)), ("identity", item(USER, None, MAPPING)),
                           ("identity", item(USER.upper())), ("user", item(USER, ISSUER)),
                           ("issuer", item(USER)), ("mapping", item(USER, ISSUER, MAPPING)),
                           ("mapping", item(None, None, MAPPING)), ("mapping", item(None, "private-issuer")),
                           ("mapping", item(None, ISSUER, True))):
            with self.subTest(group=group, bad=bad):
                self.assertEqual(("invalid_response", []), self.run_cli(report(item(), bad, group=group), group=group))

    def test_nonintegral_or_inconsistent_totals_discard_valid_preceding_rows(self):
        for changes in (dict(attempts=True), dict(requests=0), dict(requests=4), dict(reported_attempts=-1),
                        dict(estimated_attempts=3), dict(input_tokens=0.5), dict(total_tokens=10**38),
                        dict(output_tokens="private-output"), dict(reported_attempts=0),
                        dict(estimated_attempts=0), dict(estimated_total_tokens=None)):
            with self.subTest(changes=changes):
                self.assertEqual(("invalid_response", []), self.run_cli(report(item(), item(USER, **changes))))
