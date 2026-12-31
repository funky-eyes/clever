"""Exercise the smoke client's wire behavior with a real loopback HTTP server."""

from contextlib import redirect_stdout
import http.server
import io
import json
import os
import threading
import unittest
from unittest import mock

import smoke


LISTING = (200, {"jsonrpc": "2.0", "id": 2, "result": {"tools": [{"name": "hello_clever"}]}})


class SmokeHttpTest(unittest.TestCase):
    def setUp(self):
        self.calls = []
        self.login_status = 200
        self.mcp_results = []
        state = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def reply(self, status, payload, **headers):
                body = json.dumps(payload).encode()
                self.send_response(status)
                for header, value in headers.items():
                    self.send_header(header, value)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                state.calls.append((self.path, self.headers, {}))
                if self.path == "/health":
                    self.reply(200, {"status": "UP"})
                elif self.path == "/console/":
                    self.reply(200, "console")
                else:
                    self.reply(404, {})

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                state.calls.append((self.path, self.headers, body))
                if self.path == "/auth/login":
                    self.reply(state.login_status, {"access_token": "abc.def.ghi"}, Location="/elsewhere")
                elif not self.headers.get("Authorization"):
                    self.reply(401, {"detail": "Authentication required"})
                else:
                    self.reply(*state.mcp_results.pop(0))

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(thread.join)
        self.addCleanup(server.shutdown)
        self.enterContext(mock.patch.multiple(
            smoke, PORT=server.server_port, ORIGIN=f"http://127.0.0.1:{server.server_port}",
            password=lambda: "fake-password",
        ))

    def test_success_retries_only_pre_dispatch_snapshot_rejection(self):
        self.mcp_results.extend([
            (401, {"detail": "Invalid session"}),
            (401, {"detail": "Unauthorized"}),
            LISTING,
            (200, {"jsonrpc": "2.0", "id": 1, "result": {
                "isError": False, "structuredContent": {"message": "Hello from Clever!"},
            }}),
        ])
        output = io.StringIO()
        with redirect_stdout(output):
            smoke.run()
        self.assertEqual(
            [path for path, _, _ in self.calls],
            ["/health", "/console/", "/mcp", "/auth/login", "/mcp", "/mcp", "/mcp", "/mcp"],
        )
        for _, headers, body in self.calls[4:-1]:
            self.assertEqual("tools/list", body["method"])
            self.assertEqual("tools/list", headers["Mcp-Method"])
            self.assertNotIn("Mcp-Name", headers)
            self.assertNotIn("arguments", body["params"])
        self.assertEqual("tools/call", self.calls[-1][2]["method"])
        self.assertNotIn("Authorization", self.calls[2][1])
        self.assertEqual(self.calls[3][1]["Origin"], smoke.ORIGIN)
        self.assertEqual(self.calls[3][2], {"username": "admin", "password": "fake-password"})
        self.assertEqual(self.calls[-1][1]["Authorization"], "Bearer abc.def.ghi")
        self.assertEqual(self.calls[-1][1]["Mcp-Protocol-Version"], "2026-07-28")
        self.assertEqual(self.calls[-1][1]["Mcp-Name"], "hello_clever")
        self.assertIn("Hello from Clever!", output.getvalue())
        self.assertNotIn("abc.def.ghi", output.getvalue())
        self.assertNotIn("fake-password", output.getvalue())

    def test_login_does_not_follow_redirect_or_disclose_response_body(self):
        self.login_status = 307
        with self.assertRaisesRegex(smoke.SmokeError, r"Login: expected HTTP 200, got 307"):
            smoke.run()
        self.assertEqual([path for path, _, _ in self.calls], ["/health", "/console/", "/mcp", "/auth/login"])

    def test_unexpected_rpc_result_is_not_retried(self):
        self.mcp_results.append(LISTING)
        self.mcp_results.append((200, {"jsonrpc": "2.0", "id": 1, "error": {"code": -32603}}))
        with self.assertRaisesRegex(smoke.SmokeError, "unexpected result"):
            smoke.run()
        self.assertEqual(sum(headers.get("Authorization") is not None and body["method"] == "tools/call"
                             for _, headers, body in self.calls), 1)

    def test_failed_discovery_stops_before_authenticated_call(self):
        for reply in [(401, {"detail": "Bad credentials"}), (403, {}), (503, {}),
                      (200, {"jsonrpc": "2.0", "id": 2, "result": {"tools": []}})]:
            with self.subTest(reply=reply), self.assertRaises(smoke.SmokeError):
                self.mcp_results.append(reply)
                smoke.run()
            self.assertEqual("tools/list", self.calls[-1][2]["method"])

    def test_call_401_is_terminal_even_after_successful_discovery(self):
        self.mcp_results.extend([LISTING, (401, {"detail": "Invalid session"})])
        with self.assertRaisesRegex(smoke.SmokeError, "got 401"):
            smoke.run()
        self.assertEqual(["tools/list", "tools/call"], [entry[2]["method"] for entry in self.calls[4:]])


class SmokeDockerTest(unittest.TestCase):
    def test_context_is_resolved_to_one_local_endpoint_before_reading_password(self):
        with mock.patch.dict(os.environ, {"DOCKER_CONTEXT": "desktop-linux"}, clear=True), mock.patch.object(
            smoke, "docker_stdout", side_effect=["desktop-linux", "unix:///example with space/docker.sock", "c" * 32],
        ) as docker:
            self.assertEqual(smoke.password(), "c" * 32)
        self.assertEqual(docker.call_args_list, [
            mock.call(["context", "show"]),
            mock.call(["context", "inspect", "--format", "{{.Endpoints.docker.Host}}", "desktop-linux"]),
            mock.call([
                "--host", "unix:///example with space/docker.sock", "exec", "clever-local-demo",
                "cat", "/tmp/clever-local-demo/admin-password",
            ], {}),
        ])

    def test_remote_context_is_rejected_without_reading_password(self):
        with mock.patch.dict(os.environ, {}, clear=True), mock.patch.object(
            smoke, "docker_stdout", side_effect=["remote", "ssh://remote"],
        ) as docker:
            with self.assertRaisesRegex(smoke.SmokeError, "local Unix-socket"):
                smoke.password()
        self.assertEqual(docker.call_count, 2)
