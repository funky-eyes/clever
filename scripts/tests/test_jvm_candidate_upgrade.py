"""Release-only previously sealed candidate -> new JVM same-version upgrade contracts."""
from io import BytesIO
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch, call
from http.server import ThreadingHTTPServer
from threading import Thread
from urllib import request

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
import smoke_jvm_candidate_upgrade as gate


class UpgradeGateTest(unittest.TestCase):
    def release(self):
        return {
            "id": gate.PREVIOUS_RELEASE_ID,
            "tag_name": gate.PREVIOUS_TAG,
            "draft": True,
            "prerelease": True,
            "assets": [{"id": gate.PREVIOUS_ASSET_ID,
                        "name": "clever-core-0.3.41.jar",
                        "size": gate.PREVIOUS_JAR_SIZE,
                        "digest": "sha256:" + gate.PREVIOUS_JAR_SHA256,
                        "state": "uploaded"}],
        }

    def test_prior_draft_release_has_sha_pinned_identity(self):
        gate.verify_previous_release(self.release())
        for path, bad in (("id", 999), ("tag_name", "not-the-pinned-commit"),
                          ("draft", False), ("prerelease", False)):
            data = self.release()
            data[path] = bad
            with self.subTest(path=path), self.assertRaises(gate.UpgradeEvidenceError):
                gate.verify_previous_release(data)
        for field, bad in (("digest", "sha256:" + "f" * 64),
                           ("size", 2), ("state", "deleted"), ("id", 3)):
            data = self.release()
            data["assets"][0][field] = bad
            with self.subTest(asset=field), self.assertRaises(gate.UpgradeEvidenceError):
                gate.verify_previous_release(data)

    def test_download_checks_exact_archive_bytes_not_just_metadata(self):
        b = b"stand-in sealed artifact" * 100
        data = json.dumps(self.release()).encode()
        def api(path, token, *, accept):
            if "assets/" in path:
                return BytesIO(b)
            return BytesIO(data)
        with (tempfile.TemporaryDirectory() as td,
              patch.object(gate, "PREVIOUS_JAR_SIZE", len(b)),
              patch.object(gate, "PREVIOUS_JAR_SHA256", hashlib.sha256(b).hexdigest()),
              patch.object(gate, "github_api", side_effect=api)):
            meta = self.release()
            meta["assets"][0]["size"] = len(b)
            meta["assets"][0]["digest"] = "sha256:" + hashlib.sha256(b).hexdigest()
            data = json.dumps(meta).encode()
            out = Path(td) / "old.jar"
            gate.fetch_previous_jar(out, "fake-secret")
            self.assertEqual(out.read_bytes(), b)
            with patch.object(gate, "github_api", side_effect=lambda path, token, accept:
                              BytesIO(b"wrong bytes") if "assets/" in path else BytesIO(data)):
                with self.assertRaisesRegex(gate.UpgradeEvidenceError, "bytes differ|pinned size"):
                    gate.fetch_previous_jar(Path(td) / "wrong.jar", "fake-secret")
        with self.assertRaisesRegex(gate.UpgradeEvidenceError, "GitHub token"):
            gate.fetch_previous_jar(Path("unused"), "")

    def test_docker_queries_do_not_expose_password_as_argv(self):
        def fake_run(args, **kwargs):
            self.assertEqual(args[:5], ["docker", "exec", "-e", "MYSQL_PWD", "a" * 64])
            self.assertNotIn("fake-secret", " ".join(args))
            self.assertEqual(kwargs["env"]["MYSQL_PWD"], "fake-secret")
            return subprocess.CompletedProcess(args, 0, b"core:1\n", b"")
        with patch.object(gate.subprocess, "run", side_effect=fake_run):
            self.assertEqual(gate.mysql_query("a" * 64, "SELECT 1", "fake-secret"), ["core:1"])

    def test_history_snapshot_fingerprints_description_time_and_legacy_core(self):
        module = ["migration:core:1:" + "a" * 64 + ":1700000000000",
                  "migration:auth:2:" + "b" * 64 + ":1700000000001"]
        legacy = ["legacy-core:1:" + "c" * 64 + ":1700000000002"]
        with patch.object(gate, "mysql_query", side_effect=[module, legacy]) as sql:
            captured = gate.migration_history("a" * 64, "secret")
        self.assertEqual(captured, sorted(module + legacy))
        self.assertEqual(sql.call_count, 2)
        first, second = [call.args[1] for call in sql.call_args_list]
        self.assertIn("clever_release_upgrade.clever_schema_migration", first)
        self.assertIn("clever_release_upgrade.clever_schema_version", second)
        self.assertIn("SHA2(description,256)", first)
        self.assertIn("SHA2(description,256)", second)
        self.assertIn("applied_at", first)
        self.assertIn("applied_at", second)
        self.assertNotIn("MYSQL_PWD", first)

    def test_history_snapshot_rejects_incomplete_or_malformed_witness(self):
        valid = "migration:core:1:" + "a" * 64 + ":1700000000000"
        legacy = "legacy-core:1:" + "b" * 64 + ":1700000000001"
        for reason, module_rows, legacy_rows in (
            ("no module history", [], [legacy]),
            ("no legacy core", [valid], []),
            ("only unrelated modules", ["migration:auth:1:" + "a" * 64 + ":1"], [legacy]),
            ("duplicate history", [valid, valid], [legacy]),
            ("malformed digest", ["migration:core:1:abc:1"], [legacy]),
            ("missing applied_at", ["migration:core:1:" + "a" * 64], [legacy]),
            ("negative version", ["migration:core:-1:" + "a" * 64 + ":1"], [legacy]),
            ("malformed legacy", [valid], ["legacy-core:1:bad:1"]),
        ):
            with self.subTest(reason=reason):
                with patch.object(gate, "mysql_query",
                                  side_effect=[module_rows, legacy_rows]):
                    with self.assertRaisesRegex(gate.UpgradeEvidenceError,
                                                "inconsistent migration history"):
                        gate.migration_history("a" * 64, "secret")

    def test_existing_history_cannot_be_rewritten_or_dropped_during_upgrade(self):
        core = "migration:core:1:" + "a" * 64 + ":1700000000000"
        legacy = "legacy-core:1:" + "b" * 64 + ":1700000000001"
        new_module = "migration:auth:2:" + "c" * 64 + ":1700000000002"
        gate.require_migration_history_upgrade([core, legacy], [core, legacy, new_module])
        for reason, after in (
            ("changed description digest",
             ["migration:core:1:" + "d" * 64 + ":1700000000000", legacy, new_module]),
            ("changed applied timestamp",
             ["migration:core:1:" + "a" * 64 + ":1700000000010", legacy, new_module]),
            ("removed legacy core", [core, new_module]),
            ("removed core migration", [legacy, new_module]),
            ("missing previous evidence", [core, legacy, new_module]),
        ):
            with self.subTest(reason=reason):
                original = None if reason == "missing previous evidence" else [core, legacy]
                with self.assertRaisesRegex(gate.UpgradeEvidenceError,
                                            "lost or mutated"):
                    gate.require_migration_history_upgrade(original, after)

    def test_real_v23_schema_gate_checks_migration_and_mysql_structure(self):
        digest = lambda s: hashlib.sha256(s.encode("utf-8")).hexdigest()
        old = ["migration:core:21:" + "a" * 64 + ":1",
               "legacy-core:21:" + "b" * 64 + ":1"]
        added = [f"{stem}{version}:{digest(description)}:2"
                 for stem in ("migration:core:", "legacy-core:")
                 for version, description in gate.REQUIRED_UPGRADE_CORE.items()]
        cols = sorted(gate.EXPECTED_MRTR_COLUMNS)
        good = (cols, ["gateway_mode"], ["1:expires_at", "2:id"], ["0"])
        with patch.object(gate, "mysql_query", side_effect=good) as sql:
            gate.require_v23_mrtr_upgrade(old, old + added, "a" * 64, "secret")
        self.assertEqual(sql.call_count, 4)
        queries = [record.args[1] for record in sql.call_args_list]
        self.assertIn("information_schema", queries[0])
        self.assertIn("idx_clever_direct_mrtr_expiry", queries[2])
        self.assertIn("COUNT(*)", queries[3])
        for name, before, after in (
            ("missing history", [], old + added),
            ("old binary already v23", old + added, old + added),
            ("lost v23 entry", old, old + added[:-1]),
            ("bad description digest", old, old + added[:-1] +
             ["legacy-core:23:" + "f" * 64 + ":2"]),
        ):
            with self.subTest(name=name), patch.object(gate, "mysql_query") as sql:
                with self.assertRaises(gate.UpgradeEvidenceError):
                    gate.require_v23_mrtr_upgrade(before, after, "a" * 64, "secret")
                sql.assert_not_called()
        for name, evidence in (
            ("missing column", (cols[:-1], *good[1:])),
            ("extra column", (cols + ["invalid"], *good[1:])),
            ("gateway mode absent", (good[0], [], good[2], good[3])),
            ("bad expiry index", (good[0], good[1], ["1:id", "2:expires_at"], good[3])),
            ("nonempty new table", (good[0], good[1], good[2], ["1"])),
        ):
            with self.subTest(name=name), patch.object(gate, "mysql_query", side_effect=evidence):
                with self.assertRaises(gate.UpgradeEvidenceError):
                    gate.require_v23_mrtr_upgrade(old, old + added, "a" * 64, "secret")

    def test_snapshot_requires_distinct_gateway_local_and_federated_tool_rows(self):
        identities = ["federated-tool:id-3:remote_upgrade_probe",
                      "gateway:id-1:upgrade_candidate_gateway",
                      "local-tool:id-2:upgrade_candidate_tool"]
        module = ["migration:core:1:" + "a" * 64 + ":1"]
        legacy = ["legacy-core:1:" + "b" * 64 + ":2"]
        with patch.object(gate, "mysql_query",
                          side_effect=[identities, module, legacy]) as sql:
            rows, history = gate.snapshot("a" * 64, "secret")
        self.assertEqual(rows, identities)
        self.assertEqual(history, sorted(module + legacy))
        self.assertEqual(sql.call_count, 3)
        query = sql.call_args_list[0].args[1]
        self.assertIn(".clever_local_tool", query)
        self.assertIn(".clever_tool t JOIN ", query)
        self.assertIn(".clever_gateway g ON g.id=t.gateway_id", query)
        self.assertIn("remote_upgrade_probe", query)
        self.assertIn("upgrade_candidate_tool", query)
        self.assertIn("ORDER BY 1", query)
        with patch.object(gate, "mysql_query", return_value=[]):
            with self.assertRaisesRegex(gate.UpgradeEvidenceError,
                                        "Gateway/Local/Federated Tool identities missing"):
                gate.snapshot("a" * 64, "secret")

    def test_snapshot_rejects_registry_tool_substituted_for_local_tool(self):
        base = ["federated-tool:remote-1:remote_upgrade_probe",
                "gateway:gateway-1:upgrade_candidate_gateway",
                "local-tool:local-1:upgrade_candidate_tool"]
        cases = (
            ("missing local", base[:-1]),
            ("local stored under registry identity", base[:2] + [
                "federated-tool:local-1:upgrade_candidate_tool"]),
            ("missing federated", base[1:]),
            ("duplicated local", base + [base[-1]]),
            ("missing local id", base[:2] + ["local-tool::upgrade_candidate_tool"]),
            ("wrong local name", base[:2] + ["local-tool:local-1:remote_upgrade_probe"]),
            ("missing gateway", [base[0], base[2]]),
        )
        for reason, rows in cases:
            with self.subTest(reason=reason), patch.object(
                    gate, "mysql_query", return_value=rows):
                with self.assertRaisesRegex(gate.UpgradeEvidenceError,
                                            "Gateway/Local/Federated Tool identities"):
                    gate.snapshot("a" * 64, "secret")

    def test_mock_mcp_fixture_discovers_one_tool(self):
        with ThreadingHTTPServer(("127.0.0.1", 0), gate.UpgradeUpstreamHandler) as server:
            worker = Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                base = f"http://127.0.0.1:{server.server_port}"
                payload = json.dumps({"jsonrpc": "2.0", "id": 3,
                                      "method": "tools/list", "params": {}}).encode()
                response = request.urlopen(request.Request(base + "/mcp", data=payload,
                    headers={"content-type": "application/json"}), timeout=3)
                with response:
                    result = json.load(response)
                self.assertEqual(result["result"]["tools"][0]["name"], "remote_upgrade_probe")
                self.assertEqual(result["id"], 3)
                with request.urlopen(base + "/payload.json", timeout=3) as response:
                    self.assertEqual(json.load(response)["source"], "upgrade-candidate")
            finally:
                server.shutdown()
                worker.join(timeout=3)

    def test_management_post_requires_created_id_and_name(self):
        class Response(BytesIO):
            status = 201
            def geturl(self): return "https://127.0.0.1:18080/tools"
        opener = Mock()
        opener.open.return_value = Response(b'{"name":"upgrade_candidate_tool","id":"abc"}')
        gate.post_json(opener, "https://127.0.0.1:18080", "/tools", "token",
                       {"name": gate.TOOL_NAME}, 201)
        opener.open.return_value = Response(b'{"name":"wrong","id":"abc"}')
        with self.assertRaises(gate.UpgradeEvidenceError):
            gate.post_json(opener, "https://127.0.0.1:18080", "/tools", "token",
                           {"name": gate.TOOL_NAME}, 201)

    def test_upstream_fixture_executes_remote_tool_and_rejects_unknown_name(self):
        with ThreadingHTTPServer(("127.0.0.1", 0), gate.UpgradeUpstreamHandler) as server:
            worker = Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                url = f"http://127.0.0.1:{server.server_port}/mcp"
                for name, expected in (("remote_upgrade_probe", "result"),
                                       ("not-registered", "error")):
                    payload = json.dumps({"jsonrpc": "2.0", "id": 9,
                                          "method": "tools/call",
                                          "params": {"name": name, "arguments": {}}}).encode()
                    with self.subTest(name=name):
                        with request.urlopen(request.Request(url, data=payload,
                                headers={"content-type": "application/json"}), timeout=3) as r:
                            obj = json.load(r)
                        self.assertEqual(obj["id"], 9)
                        self.assertIn(expected, obj)
                        if expected == "result":
                            self.assertEqual(obj["result"]["structuredContent"]["source"],
                                             "upgrade-candidate-remote-call")
                        else:
                            self.assertEqual(obj["error"]["code"], -32601)
            finally:
                server.shutdown()
                worker.join(timeout=3)

    def test_mcp_continuity_checks_headers_identity_and_tool_results(self):
        base = "https://127.0.0.1:18080"

        class Response(BytesIO):
            status = 200
            headers = {"content-type": "application/json; charset=utf-8"}
            def geturl(self): return base + "/mcp"

        good = {
            "jsonrpc": "2.0", "id": 7,
            "result": {"resultType": "complete", "isError": False,
                       "content": [{"type": "text", "text": "ok"}],
                       "structuredContent": {"source": "upgrade-candidate"}},
        }
        opener = Mock()
        opener.open.return_value = Response(json.dumps(good).encode())
        gate.probe_mcp_call(opener, base, "token", gate.TOOL_NAME, "upgrade-candidate", 7)
        sent = opener.open.call_args.args[0]
        self.assertEqual(sent.full_url, base + "/mcp")
        self.assertEqual(sent.get_method(), "POST")
        headers = {key.lower(): value for key, value in sent.header_items()}
        self.assertEqual(headers["authorization"], "Bearer token")
        self.assertEqual(headers["mcp-protocol-version"], gate.EXPECTED_PROTOCOL)
        self.assertEqual(headers["mcp-method"], "tools/call")
        self.assertEqual(headers["mcp-name"], gate.TOOL_NAME)
        payload = json.loads(sent.data)
        self.assertEqual(payload["params"]["_meta"], gate.MCP_META)
        self.assertEqual(payload["params"]["name"], gate.TOOL_NAME)

        for label, change in (
            ("wrong RPC id", lambda d: d.update(id=8)),
            ("response isError", lambda d: d["result"].update(isError=True)),
            ("wrong upstream", lambda d: d["result"]["structuredContent"].update(source="wrong")),
            ("missing resultType", lambda d: d["result"].pop("resultType")),
            ("empty content", lambda d: d["result"].update(content=[])),
            ("JSON-RPC error", lambda d: d.update(error={"code": -32603})),
        ):
            with self.subTest(label=label):
                invalid = json.loads(json.dumps(good))
                change(invalid)
                opener.open.return_value = Response(json.dumps(invalid).encode())
                with self.assertRaises(gate.UpgradeEvidenceError):
                    gate.probe_mcp_call(opener, base, "token", gate.TOOL_NAME,
                                        "upgrade-candidate", 7)

    def test_mcp_continuity_rejects_wrong_http_status_content_type_and_redirect(self):
        base = "https://127.0.0.1:18080"

        class Response(BytesIO):
            def __init__(self, *, status=200, content_type="application/json", url=None):
                super().__init__(b'{"jsonrpc":"2.0","id":7,"result":{}}')
                self.status = status
                self.headers = {"content-type": content_type}
                self.url = url or base + "/mcp"
            def geturl(self): return self.url

        opener = Mock()
        for label, kwargs in (
            ("unauthorized", {"status": 401}),
            ("bad content type", {"content_type": "text/html"}),
            ("redirect", {"url": "https://elsewhere.test/mcp"}),
        ):
            with self.subTest(label=label):
                opener.open.return_value = Response(**kwargs)
                with self.assertRaises(gate.UpgradeEvidenceError):
                    gate.probe_mcp_call(opener, base, "token", gate.TOOL_NAME,
                                        "upgrade-candidate", 7)

    def test_post_upgrade_checks_both_persisted_mcp_execution_paths(self):
        base = "https://127.0.0.1:18080"
        client = object()
        gateway = json.dumps([{"name": gate.GATEWAY_NAME}]).encode()
        local = json.dumps([{"name": gate.TOOL_NAME}]).encode()
        with (patch.object(gate, "http_response",
                           side_effect=[(401, b""), (200, gateway), (200, local)]),
              patch.object(gate, "probe_mcp_call") as probes):
            gate.verify_authorization_and_fixtures(client, base, "token")
        self.assertEqual(probes.call_args_list, [
            call(client, base, "token", gate.TOOL_NAME, "upgrade-candidate", 21),
            call(client, base, "token", "remote_upgrade_probe",
                 "upgrade-candidate-remote-call", 22),
        ])

    def test_historical_session_is_seeded_and_validated(self):
        base = "https://127.0.0.1:18080"
        valid = json.dumps({
            "access_token": "header.payload.signature", "token_type": "bearer",
            "token_use": "session", "expires_in": 3600,
        }).encode()
        listing = json.dumps({"sessions": [{"session_id": "historic", "current": True}]}).encode()
        with (patch.object(gate, "session_post", return_value=(200, valid)) as post,
              patch.object(gate, "http_response",
                           side_effect=[(200, listing), (200, b"[]")]) as get):
            token = gate.seed_old_session(object(), base, "release_admin", "test-secret")
        self.assertEqual(token, ("header.payload.signature", "historic"))
        self.assertEqual(post.call_args.kwargs["payload"],
                         {"username": "release_admin", "password": "test-secret"})
        self.assertEqual(get.call_args_list[0].args[1], base + "/auth/sessions")
        for bad in ({"access_token": "opaque"}, {"token_use": "api"},
                    {"token_type": "basic"}, {"token_type": None},
                    {"expires_in": True}, {"expires_in": 1}):
            malformed = json.loads(valid)
            malformed.update(bad)
            with patch.object(gate, "session_post",
                              return_value=(200, json.dumps(malformed).encode())):
                with self.assertRaises(gate.UpgradeEvidenceError):
                    gate.seed_old_session(object(), base, "release_admin", "test-secret")

    def test_historical_jti_requires_one_active_session_and_rejects_revoked(self):
        base = "https://127.0.0.1:18080"
        for listing in ({"sessions": []},
                        {"sessions": [{"current": True}]},
                        {"sessions": [{"session_id": "one", "current": True},
                                      {"session_id": "two", "current": True}]}):
            with patch.object(gate, "http_response",
                              return_value=(200, json.dumps(listing).encode())):
                with self.assertRaises(gate.UpgradeEvidenceError):
                    gate.check_session_active(object(), base, "header.payload.signature")
        good = json.dumps({"sessions": [{"session_id": "one", "current": True}]}).encode()
        with patch.object(gate, "http_response",
                          side_effect=[(200, good), (200, b"[]")]) as get:
            self.assertEqual(
                gate.check_session_active(object(), base, "header.payload.signature", "one"),
                "one")
        self.assertEqual(get.call_count, 2)
        with patch.object(gate, "http_response",
                          side_effect=[(200, good), (200, b"[]")]):
            with self.assertRaisesRegex(gate.UpgradeEvidenceError, "JTI changed"):
                gate.check_session_active(object(), base, "header.payload.signature", "different")
        with (patch.object(gate, "session_post", return_value=(204, b"")) as logout,
              patch.object(gate, "http_response",
                           side_effect=[(401, b""), (401, b"")]) as get):
            gate.revoke_upgraded_session(object(), base, "header.payload.signature")
        self.assertEqual(logout.call_args.args[2], "/auth/logout")
        self.assertEqual(get.call_count, 2)
        with (patch.object(gate, "session_post", return_value=(204, b"")),
              patch.object(gate, "http_response",
                           side_effect=[(401, b""), (200, b"[]")])):
            with self.assertRaisesRegex(gate.UpgradeEvidenceError, "still authorized"):
                gate.revoke_upgraded_session(object(), base, "header.payload.signature")

    def test_session_transport_rejects_redirect_mime_and_oversized_response(self):
        base = "https://127.0.0.1:18080"
        self.assertIsNone(gate.NoRedirects().redirect_request(
            object(), None, 302, "found", {}, "https://untrusted.example/"))
        class Response(BytesIO):
            def __init__(self, *, status=200, mime="application/json",
                         target=None, body=b'{"ok":true}'):
                super().__init__(body)
                self.status = status
                self.headers = {"content-type": mime}
                self.target = target or base + "/auth/login"
            def geturl(self): return self.target
        opener = Mock()
        opener.open.return_value = Response()
        status, _ = gate.session_post(opener, base, "/auth/login",
                                     payload={"username": "admin", "password": "secret"})
        self.assertEqual(status, 200)
        sent = opener.open.call_args.args[0]
        self.assertEqual(sent.get_method(), "POST")
        self.assertEqual(sent.full_url, base + "/auth/login")
        for kwargs in ({"target": "https://untrusted.example/login"},
                       {"mime": "text/html"},
                       {"body": b"x" * (gate.MAX_JSON_BYTES + 1)}):
            with self.subTest(kwargs=list(kwargs)):
                opener.open.return_value = Response(**kwargs)
                with self.assertRaises(gate.UpgradeEvidenceError):
                    gate.session_post(opener, base, "/auth/login", payload={})

    def env(self, root):
        cert = root / "cert.pem"
        key = root / "key.pem"
        cert.write_text("dummy")
        key.write_text("dummy")
        return {
            "CLEVER_DB_DIALECT": "mysql", "CLEVER_DB_USER": "root",
            "CLEVER_DB_PASSWORD": "secret", "CLEVER_DB_URL": gate.UPGRADE_DB_URL,
            "CLEVER_AUTH_REQUIRED": "true", "CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN": "token",
            "CLEVER_JWT_SECRET": "test-reproduction-jwt-secret",
            "CLEVER_BOOTSTRAP_ADMIN_USERNAME": "release_smoke_admin",
            "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": "dummy-test-password",
            "CLEVER_PORT": "18080", "CLEVER_SMOKE_BASE_URL": "https://127.0.0.1:18080",
            "CLEVER_TLS_CERT": str(cert), "CLEVER_TLS_KEY": str(key),
            "GH_TOKEN": "fake-secret", "RUNNER_TEMP": str(root),
        }

    def exercise_two_builds(self, *, altered_rows=False, lost_history=False,
                            restart_history_drift=False, restart_rows_drift=False):
        class FakeProcess:
            def __init__(self): self.exit_code = None; self.terminated = False
            def poll(self): return self.exit_code
            def terminate(self): self.terminated = True; self.exit_code = -15
            def wait(self, timeout=None): return self.exit_code
            def kill(self): self.exit_code = -9

        class FakeServer:
            def __enter__(self): return self
            def __exit__(self, *unused): pass
            def serve_forever(self): pass
            def shutdown(self): pass

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            jar = root / "candidate.jar"
            jar.write_bytes(b"exact current jar")
            identities = ["federated-tool:id-3:remote_upgrade_probe",
                          "gateway:id-1:upgrade_candidate_gateway",
                          "local-tool:id-2:upgrade_candidate_tool"]
            entries = [identities, ["core:1", "core:2", "oauth:1"]]
            altered = [[identities[0], "gateway:id-4:upgrade_candidate_gateway",
                        identities[2]], ["core:1", "core:2", "oauth:1"]]
            loss = [identities, ["core:2", "oauth:1"]]
            upgraded = [entries[0], ["core:1", "core:2", "oauth:1", "new-module:1"]]
            restart_rows = altered[0] if restart_rows_drift else upgraded[0]
            restart_history = (upgraded[1] + ["new-module:2"]
                               if restart_history_drift else upgraded[1])
            snapshots = [tuple(entries),
                         tuple(altered if altered_rows else loss if lost_history else upgraded),
                         (restart_rows, restart_history)]
            processes = []
            commands = []
            def fake_spawn(args, **kwargs):
                commands.append((args, kwargs))
                p = FakeProcess()
                processes.append(p)
                return p
            def fake_fetch(out, token): out.write_bytes(b"prior jar")
            class FakeThread:
                def __init__(self, **kwargs): pass
                def start(self): pass
                def join(self, timeout=None): pass
            with (patch.dict(os.environ, self.env(root)),
                  patch.object(gate, "fetch_previous_jar", side_effect=fake_fetch),
                  patch.object(gate, "mysql_query", return_value=[]),
                  patch.object(gate, "snapshot", side_effect=snapshots),
                  patch.object(gate, "require_v23_mrtr_upgrade") as v23,
                  patch.object(gate, "post_json") as seed,
                  patch.object(gate, "verify_authorization_and_fixtures") as verify,
                  patch.object(gate, "seed_old_session",
                               return_value=("historic.payload.signature", "original-jti")) as login,
                  patch.object(gate, "check_session_active") as active,
                  patch.object(gate, "revoke_upgraded_session") as revoked,
                  patch.object(gate, "check_port_absent") as port,
                  patch.object(gate, "validate_base_url"),
                  patch.object(gate.ssl, "create_default_context", return_value=None),
                  patch.object(gate.request, "build_opener", return_value=object()),
                  patch.object(gate, "wait_ready"),
                  patch.object(gate, "ThreadingHTTPServer", return_value=FakeServer()),
                  patch.object(gate, "Thread", FakeThread),
                  patch.object(gate.subprocess, "Popen", side_effect=fake_spawn)):
                failed_before_restart = altered_rows or lost_history
                expected_error = ("identity changed" if altered_rows else
                                  "Migration history lost" if lost_history else
                                  "Restart changed persisted identities or migration history"
                                  if (restart_history_drift or restart_rows_drift) else None)
                if expected_error:
                    with self.assertRaisesRegex(gate.UpgradeEvidenceError, expected_error):
                        gate.upgrade(jar, root / "audit.log", "a" * 64)
                else:
                    sha = gate.upgrade(jar, root / "audit.log", "a" * 64)
                    self.assertEqual(sha, hashlib.sha256(jar.read_bytes()).hexdigest())
                phases = 2 if failed_before_restart else 3
                self.assertEqual(port.call_count, phases + 1)
                self.assertEqual(seed.call_count, 2)
                self.assertEqual(verify.call_count, phases)
                self.assertEqual(login.call_count, 1)
                self.assertEqual(v23.call_count, 0 if failed_before_restart else 1)
                self.assertEqual(active.call_count, phases - 1)
                self.assertEqual(active.call_args_list[0].args[-1], "original-jti")
                self.assertEqual(revoked.call_count, 0 if expected_error else 1)
            self.assertEqual(len(commands), phases)
            self.assertEqual(commands[0][0][:2], ["java", "-jar"])
            self.assertEqual(commands[1][0], ["java", "-jar", str(jar.resolve())])
            if not failed_before_restart:
                self.assertEqual(commands[2][0], commands[1][0])
            self.assertTrue(all(p.terminated for p in processes))
            self.assertTrue(all("GH_TOKEN" not in opts["env"] for _, opts in commands))
            self.assertFalse(list(root.glob("clever-prior-jvm-*")))

    def test_cross_build_upgrade_preserves_existing_ids_and_history(self):
        self.exercise_two_builds()

    def test_mismatched_stable_catalog_ids_fail_release(self):
        self.exercise_two_builds(altered_rows=True)

    def test_lost_legacy_migration_history_fails_release(self):
        self.exercise_two_builds(lost_history=True)

    def test_restart_changing_migration_history_blocks_release(self):
        self.exercise_two_builds(restart_history_drift=True)

    def test_restart_changing_persisted_catalog_blocks_release(self):
        self.exercise_two_builds(restart_rows_drift=True)

    def test_workflow_calls_exact_upgrade_without_new_native_build(self):
        for filename in ("jvm-release-candidate.yml", "release-candidate.yml"):
            source = (ROOT / ".github" / "workflows" / filename).read_text()
            step = "      - name: Upgrade MySQL from SHA-pinned prior JVM candidate"
            self.assertEqual(source.count(step), 1)
            body = source.split(step, 1)[1].split("\n      - name:", 1)[0]
            self.assertIn("python3 scripts/smoke_jvm_candidate_upgrade.py", body)
            self.assertIn("GH_TOKEN: " + chr(36) + "{{ github.token }}", body)
            self.assertIn("CLEVER_AUTH_REQUIRED: 'true'", body)
            self.assertIn("job.services.mysql.id", body)
            self.assertIn("CLEVER_DB_URL: " + gate.UPGRADE_DB_URL, body)
            self.assertNotIn("continue-on-error", body)
            self.assertLess(source.index("scripts/smoke_mysql_backup_restore.py"),
                            source.index("scripts/smoke_jvm_candidate_upgrade.py"))
            if filename == "release-candidate.yml":
                self.assertLess(source.index("scripts/smoke_jvm_candidate_upgrade.py"),
                                source.index("      - name: Build exact Native Image"))
                self.assertEqual(source.count("run: ./scripts/build-native.sh"), 1)
            else:
                self.assertIn("--launcher", body)
                self.assertNotIn("run: ./scripts/build-native.sh", source)


if __name__ == "__main__":
    unittest.main()
