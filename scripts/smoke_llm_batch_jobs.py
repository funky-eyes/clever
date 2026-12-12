#!/usr/bin/env python3
"""Validate the OpenAI Batch SDK against a packaged JVM and a disposable HTTP provider."""

import argparse
import base64
from contextlib import contextmanager, ExitStack
from http.server import ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import shutil
import tempfile
import threading
import time

from openai import APIStatusError, OpenAI

from smoke_llm_files import Provider as FileProvider, await_list, denied
from smoke_llm_openai_sdk import api, gateway, policy_changed_probe, wait_caller_snapshots


def await_jobs(client, upstream, secondary, *, present=(), absent=(), statuses=None):
    """Poll local Batch state; reject dispatch before repeating a fenced read."""
    baseline = (len(upstream.calls), len(secondary.calls))
    deadline = time.monotonic() + 15
    while True:
        if time.monotonic() >= deadline:
            raise TimeoutError("batch list snapshot did not settle")
        try:
            visible = {item.id: item.status for item in client.batches.list(limit=100)}
        except APIStatusError as error:
            if not policy_changed_probe(error.status_code, error.response.json(), error.response.headers):
                raise
            assert (len(upstream.calls), len(secondary.calls)) == baseline, "Batch list dispatched upstream"
        else:
            assert (len(upstream.calls), len(secondary.calls)) == baseline, "Batch list dispatched upstream"
            if (set(present) <= visible.keys() and set(absent).isdisjoint(visible)
                    and all(visible.get(key) == value for key, value in (statuses or {}).items())):
                return
        if time.monotonic() >= deadline:
            raise TimeoutError("batch list snapshot did not settle")
        time.sleep(0.1)


def start_provider(stack, provider_class):
    provider = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), provider_class))
    provider.key = secrets.token_urlsafe(32)
    provider.calls, provider.files, provider.jobs = [], {}, {}
    provider.content_mode = "normal"
    provider.cancelled = threading.Event()
    threading.Thread(target=provider.serve_forever, daemon=True).start()
    stack.callback(provider.shutdown)
    return provider


@contextmanager
def job_gateways(jar, engine, provider_class, *, installer=None):
    """Start an authorized HTTP provider and two JVM replicas for each real shared database."""
    settings = {
        "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": "A1!" + secrets.token_urlsafe(24),
        "CLEVER_MAX_REQUEST_BYTES": "2097152",
        "CLEVER_UPSTREAM_MAX_RESPONSE_BYTES": "2097152",
    }
    if engine != "h2":
        prefix = "CLEVER_TEST_" + engine.upper() + "_"
        settings.update(CLEVER_DB_DIALECT="postgresql" if engine == "postgres" else "mysql",
                        CLEVER_DB_URL=os.environ[prefix + "URL"], CLEVER_DB_USER=os.environ[prefix + "USER"],
                        CLEVER_DB_PASSWORD=os.environ[prefix + "PASSWORD"])
    if engine == "mysql" and (installer is None or os.environ.get("CLEVER_MYSQL_DRIVER_JAR")):
        settings["CLEVER_MYSQL_DRIVER_JAR"] = os.environ["CLEVER_MYSQL_DRIVER_JAR"]

    with ExitStack() as stack:
        provider = start_provider(stack, provider_class)

        def replica():
            directory = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            if installer is not None:
                shutil.copytree(installer, directory, dirs_exist_ok=True)
            return stack.enter_context(gateway(
                jar, directory, settings, installed=installer is not None, startup_timeout=150))

        first, admin, proc = replica()
        second = first
        if engine != "h2":
            second, _, peer = replica()
            assert second != first and peer.pid != proc.pid
        yield stack, first, second, admin, provider


class Provider(FileProvider):
    def do_POST(self):
        if self.path == "/v1/files":
            return super().do_POST()
        if not self.authorized():
            self.reply(403, {})
            return
        raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.path == "/v1/batches":
            body = json.loads(raw)
            if body["input_file_id"] not in self.server.files:
                self.reply(404, {})
                return
            key = "batch-native-" + secrets.token_hex(12)
            job = dict(body, object="batch", id=key, created_at=int(time.time()), status="validating",
                       model="provider-model", request_counts=dict(completed=0, total=1, failed=0),
                       private_payload="provider-private")
            self.server.jobs[key] = job
            self.reply(200, job)
        elif self.path.startswith("/v1/batches/") and self.path.endswith("/cancel"):
            job = self.server.jobs.get(self.path.split("/")[3])
            if job is None:
                self.reply(404, {})
                return
            job.update(status="cancelled", cancelled_at=int(time.time()))
            self.reply(200, job)
        else:
            self.reply(404, {})

    def do_GET(self):
        if self.path.startswith("/v1/files/"):
            return super().do_GET()
        if not self.authorized():
            self.reply(403, {})
            return
        job = self.server.jobs.get(self.path.removeprefix("/v1/batches/"))
        self.reply(200 if job else 404, job or {})


def run_signature():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("engines", nargs="*", metavar="ENGINE", help="h2 (default), postgres or mysql")
    return parser


def verify(jar, engine):
    with job_gateways(jar, engine, Provider) as (stack, first, second, admin, upstream):
        def manage(method, path, data, expected=201):
            status, obj = api(first, method, path, data, admin)
            assert status == expected, (method, path, status)
            return obj

        secondary = start_provider(stack, Provider)

        def tenant():
            team = manage("POST", "/teams", {"name": "batch-" + secrets.token_hex(8)})["id"]
            root = f"/teams/{team}/llm/"
            provider = manage("POST", root + "providers", {
                "name": "native", "adapter": "openai", "secret": upstream.key,
                "base_url": f"http://127.0.0.1:{upstream.server_port}/v1"})
            alternate = manage("POST", root + "providers", {
                "name": "alternate", "adapter": "openai", "secret": secondary.key,
                "base_url": f"http://127.0.0.1:{secondary.server_port}/v1"})
            models = {}
            for name, capability, target in (("documents", "files", provider), ("jobs", "batch", provider),
                                             ("hidden", "batch", alternate), ("other-files", "files", alternate)):
                models[name] = manage("POST", root + "models", {
                    "provider_id": target["id"], "name": name, "capability": capability,
                    "provider_model": "provider-model"})["id"]

            def token(*grants):
                bearer = manage("POST", "/tokens", {"name": "batch-" + secrets.token_hex(5), "team_id": team,
                              "permissions": ["llm.invoke"], "allowed_model_ids": [models[x] for x in grants]})["access_token"]
                wait_caller_snapshots((first, second), bearer)
                return bearer
            return root + "providers/" + provider["id"], token

        def client(base, token):
            return stack.enter_context(OpenAI(base_url=base + "/v1", api_key=token, timeout=15, max_retries=0))

        path, issue = tenant()
        reader = issue("documents", "jobs")
        a = client(first, reader)
        b = client(second, issue("documents", "jobs"))
        ambiguous = client(second, issue("documents", "jobs", "hidden"))
        narrow = client(second, issue("documents", "hidden"))
        alternates = client(second, issue("documents", "other-files", "jobs", "hidden"))
        no_files = client(second, issue("jobs"))
        file_only = client(second, issue("documents"))
        _, issue_foreign = tenant()
        foreign_token = issue_foreign("documents", "jobs")
        foreign = client(second, foreign_token)
        foreign_reader = client(first, foreign_token)
        endpoint = "/v1/chat/completions"

        def await_files(client, *, present=(), absent=()):
            await_list(client.files, present=present, absent=absent, providers=(upstream, secondary))

        def upload(c, content, purpose="batch", alias="documents"):
            return c.files.create(file=("requests.jsonl", content, "application/jsonl"), purpose=purpose,
                                  extra_headers={"X-Clever-Model": alias})

        row = dict(custom_id="report", method="POST", url=endpoint,
                   body=dict(model="provider-model", messages=[dict(role="user", content="Hello")]))
        payload = json.dumps(row).encode() + b"\n"
        good = upload(a, payload)
        hidden = upload(foreign, payload)
        invalid_model = upload(a, payload.replace(b"provider-model", b"forbidden-model"))
        bad_url = upload(a, payload.replace(b"/v1/chat/completions", b"/v1/files"))
        wrong_purpose = upload(a, payload, "fine-tune")

        def create(c, file_id, alias=None):
            headers = {"X-Caller-Private": "fixture-caller"}
            if alias is not None:
                headers["X-Clever-Model"] = alias
            return c.batches.create(endpoint=endpoint, completion_window="24h", input_file_id=file_id,
                                    metadata={"test": "sdk"}, extra_headers=headers)

        other_input = upload(alternates, payload, alias="other-files")
        # A missing binding must not accidentally satisfy a denial check.
        await_files(a, present=(good.id, invalid_model.id, bad_url.id, wrong_purpose.id))
        await_files(b, present=(good.id,))
        await_files(foreign_reader, present=(hidden.id,))
        await_files(alternates, present=(other_input.id,))
        before_secondary = len(secondary.calls)
        baseline = len(upstream.calls)
        denied(lambda: create(alternates, other_input.id, "jobs"), 403, 404, 409)
        denied(lambda: create(alternates, good.id, "hidden"), 403, 404, 409)
        assert len(secondary.calls) == before_secondary and not secondary.jobs
        denied(lambda: create(a, hidden.id), 403, 404)
        denied(lambda: create(no_files, good.id), 403, 404)
        denied(lambda: create(ambiguous, good.id), 400)
        denied(lambda: create(a, wrong_purpose.id), 400, 403, 404)
        assert len(upstream.calls) == baseline
        denied(lambda: create(a, invalid_model.id), 400)
        denied(lambda: create(a, bad_url.id), 400)
        assert not upstream.jobs

        job = create(a, good.id)
        cancel_me = create(b, good.id, "jobs")
        assert len(upstream.jobs) == 2 and job.id != cancel_me.id
        native, cancelled_native = list(upstream.jobs)
        assert job.id != native and job.input_file_id == good.id
        assert job.status == "validating" and job.model == "jobs" and job.usage is None
        assert job.metadata == {"test": "sdk"} and "private_payload" not in job.model_dump()
        assert job.object == "batch" and job.endpoint == endpoint
        baseline = len(upstream.calls)

        await_jobs(a, upstream, secondary, present=(job.id, cancel_me.id))
        await_jobs(b, upstream, secondary, present=(job.id, cancel_me.id))
        assert len(upstream.calls) == baseline
        page = b.batches.list(limit=1)
        assert len(page.data) == 1 and page.has_next_page()
        assert {entry.id for entry in page} == {job.id, cancel_me.id}
        for other in (foreign, narrow):
            assert list(other.batches.list(limit=1)) == []
            denied(lambda: other.batches.retrieve(job.id), 403, 404)
            denied(lambda: other.batches.cancel(job.id), 403, 404)
            denied(lambda: other.batches.list(after=job.id), 400, 403, 404)
        assert len(upstream.calls) == baseline

        cancelled = a.batches.cancel(cancel_me.id)
        assert upstream.jobs[cancelled_native]["status"] == "cancelled"
        assert cancelled.id == cancel_me.id and cancelled.status == "cancelled"
        assert b.batches.retrieve(cancel_me.id).usage is None

        raw_output = b'{"custom_id":"report","response":{"status_code":200}}\n'
        native_output = "file-provider-output-" + secrets.token_hex(12)
        upstream.files[native_output] = (dict(id=native_output, object="file", filename="batch-output.jsonl",
                                             bytes=len(raw_output), created_at=int(time.time()),
                                             purpose="batch_output", status="processed"), raw_output)
        upstream.jobs[native].update(status="completed", completed_at=int(time.time()), output_file_id=native_output,
                                     request_counts=dict(completed=1, failed=0, total=1),
                                     usage=dict(input_tokens=7, output_tokens=3, total_tokens=10,
                                                input_tokens_details=dict(cached_tokens=1),
                                                output_tokens_details=dict(reasoning_tokens=2)))
        finished = b.batches.retrieve(job.id)
        assert finished.status == "completed" and finished.completed_at > 0
        assert finished.request_counts.completed == finished.request_counts.total == 1
        assert (finished.usage.input_tokens, finished.usage.output_tokens, finished.usage.total_tokens) == (7, 3, 10)
        assert finished.usage.input_tokens_details.cached_tokens == 1
        assert finished.output_file_id != native_output and finished.output_file_id.startswith("file-")
        await_files(b, present=(finished.output_file_id,))
        assert a.batches.retrieve(job.id).output_file_id == finished.output_file_id
        assert a.batches.retrieve(job.id).usage.total_tokens == 10
        assert b.files.content(finished.output_file_id).read() == raw_output
        baseline = len(upstream.calls)
        for restricted in (foreign, file_only, narrow):
            assert all(f.id != finished.output_file_id for f in restricted.files.list(limit=1))
            denied(lambda: restricted.files.content(finished.output_file_id), 403, 404)
            denied(lambda: restricted.files.retrieve(finished.output_file_id), 403, 404)
            denied(lambda: restricted.files.delete(finished.output_file_id), 403, 404)
        assert len(upstream.calls) == baseline

        # Providers may omit a previously published partial output until the final observation.
        partial_job = create(a, good.id)
        await_jobs(b, upstream, secondary, present=(partial_job.id,))
        partial = upstream.jobs[next(reversed(upstream.jobs))]
        partial_id = "file-provider-partial-" + secrets.token_hex(12)
        metadata_call = ("GET", "/v1/files/" + partial_id)
        upstream.files[partial_id] = (dict(upstream.files[native_output][0], id=partial_id), raw_output)
        partial.update(status="in_progress", output_file_id=partial_id)
        partial_public = b.batches.retrieve(partial_job.id).output_file_id
        assert partial_public != partial_id and upstream.calls.count(metadata_call) == 1
        await_files(a, present=(partial_public,))
        assert a.files.delete(partial_public).deleted and partial_id not in upstream.files
        partial.pop("output_file_id")
        assert b.batches.retrieve(partial_job.id).output_file_id is None
        partial.update(status="completed", output_file_id=partial_id, completed_at=int(time.time()),
                       request_counts=dict(total=1, completed=1, failed=0), usage=upstream.jobs[native]["usage"])
        final = a.batches.retrieve(partial_job.id)
        assert final.status == "completed" and final.output_file_id == partial_public and final.usage.total_tokens == 10
        await_jobs(b, upstream, secondary, statuses={partial_job.id: "completed"})
        await_files(b, absent=(partial_public,))
        baseline = len(upstream.calls)
        assert b.batches.retrieve(partial_job.id).usage.total_tokens == 10
        denied(lambda: b.files.content(partial_public), 404)
        assert upstream.calls.count(metadata_call) == 1 and len(upstream.calls) == baseline

        expired_file_job = create(b, good.id)
        await_jobs(a, upstream, secondary, present=(expired_file_job.id,))
        missing = "file-provider-expired-" + secrets.token_hex(12)
        upstream.jobs[next(reversed(upstream.jobs))].update(
            status="completed", completed_at=int(time.time()), error_file_id=missing,
            request_counts=dict(total=1, completed=0, failed=1), usage=upstream.jobs[native]["usage"])
        expired_file = a.batches.retrieve(expired_file_job.id)
        assert expired_file.status == "completed" and expired_file.error_file_id is None
        assert expired_file.usage.total_tokens == 10 and upstream.calls.count(("GET", "/v1/files/" + missing)) == 1
        await_jobs(b, upstream, secondary, statuses={expired_file_job.id: "completed"})
        baseline = len(upstream.calls)
        assert b.batches.retrieve(expired_file_job.id).error_file_id is None and len(upstream.calls) == baseline

        failed_job = create(a, good.id)
        await_jobs(b, upstream, secondary, present=(failed_job.id,))
        failed_native = next(reversed(upstream.jobs))
        upstream.jobs[failed_native].update(status="failed", failed_at=int(time.time()), errors={
            "object": "list", "data": [{"code": "bad", "message": "private provider internals"}]})
        failed = b.batches.retrieve(failed_job.id)
        assert failed.status == "failed" and failed.usage is None and "private provider internals" not in failed.to_json()
        live = create(a, good.id)
        await_jobs(b, upstream, secondary, present=(live.id,))
        baseline = len(upstream.calls)
        new_key = secrets.token_urlsafe(30)
        manage("PUT", path, {"version": 0, "secret": new_key}, 200)
        upstream.key = new_key
        await_jobs(b, upstream, secondary, absent=(job.id, cancel_me.id, partial_job.id, expired_file_job.id, failed_job.id, live.id))
        for operation in (b.batches.retrieve, b.batches.cancel):
            denied(lambda: operation(live.id), 403, 404, 409)
        assert list(b.batches.list(limit=1)) == [] and len(upstream.calls) == baseline
        assert len(secondary.calls) == before_secondary and not secondary.jobs
        alternate_job = create(alternates, other_input.id, "hidden")
        assert alternate_job.id and len(secondary.jobs) == 1 and len(upstream.calls) == baseline
        alternate_reader = client(first, issue("hidden", "other-files"))
        secondary_before_list = len(secondary.calls)
        # Creation is queued on the other replica. Its confirmed binding must reach
        # this replica's snapshot before a single retrieve can use the new public ID.
        await_jobs(alternate_reader, upstream, secondary, present=(alternate_job.id,))
        assert len(secondary.calls) == secondary_before_list and len(upstream.calls) == baseline
        assert alternate_reader.batches.retrieve(alternate_job.id).id == alternate_job.id
        print(f"PASS {engine}: SDK batch create/list/get/cancel; credential grants, cross-team isolation, "
              "row validation, provider affinity, output download/deletion, terminal usage and provider rotation", flush=True)


if __name__ == "__main__":
    parser = run_signature()
    args = parser.parse_args()
    for database in args.engines or ["h2"]:
        if database not in {"h2", "postgres", "mysql"}:
            parser.error(f"Unsupported database: {database}")
        verify(args.jar.resolve(strict=True), database)
