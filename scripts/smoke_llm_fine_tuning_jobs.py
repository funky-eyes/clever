#!/usr/bin/env python3
"""Exercise tenant-owned fine-tuning via the OpenAI SDK against an isolated HTTP provider."""

import argparse
import json
from pathlib import Path
import secrets
import time
from urllib.parse import parse_qs, urlsplit

from openai import APIStatusError, OpenAI

from smoke_llm_batch_jobs import job_gateways
from smoke_llm_files import Provider as FileProvider, await_list, denied
from smoke_llm_openai_sdk import api, wait_caller_snapshots


JOBS = "/v1/fine_tuning/jobs"
MODEL = "private-base-model"
PUBLIC_MODEL = "trainer"


class Provider(FileProvider):
    def do_POST(self):
        if self.path == "/v1/files":
            return super().do_POST()
        if not self.authorized():
            return self.reply(403, {})
        raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.path == JOBS:
            body = json.loads(raw)
            if body.get("model") != MODEL or body.get("training_file") not in self.server.files:
                return self.reply(400, {})
            if body.get("validation_file") is not None and body["validation_file"] not in self.server.files:
                return self.reply(400, {})
            key = "ftjob-native-" + secrets.token_hex(8)
            job = dict(body, id=key, object="fine_tuning.job", organization_id="private-org",
                       status="queued", seed=body.get("seed", 17), trained_tokens=None, created_at=int(time.time()),
                       fine_tuned_model=None, result_files=[], finished_at=None, error=None,
                       hyperparameters={"n_epochs": "auto"}, metadata={"secret": "private-provider"})
            self.server.jobs[key] = job
            return self.reply(200, job)
        if self.path.startswith(JOBS + "/") and self.path.endswith("/cancel"):
            job = self.server.jobs.get(self.path.split("/")[-2])
            if job is not None:
                job.update(status="cancelled", finished_at=int(time.time()))
                return self.reply(200, job)
        return self.reply(404, {})

    def do_GET(self):
        if self.path.startswith("/v1/files/"):
            return super().do_GET()
        if not self.authorized():
            return self.reply(403, {})
        url = urlsplit(self.path)
        if not url.path.startswith(JOBS + "/"):
            return self.reply(404, {})
        path = url.path.removeprefix(JOBS + "/").split("/")
        job = self.server.jobs.get(path[0])
        if job is None:
            return self.reply(404, {})
        if len(path) == 1:
            return self.reply(200, job)
        if path[1:] != ["events"]:
            return self.reply(404, {})
        q = parse_qs(url.query)
        events = [
            dict(id="ft-event-" + path[0] + "-last", object="fine_tuning.job.event", created_at=3,
                 level="info", message="private-native-model", type="metrics", data={"step": 12, "train_loss": 0.2}),
            dict(id="ft-event-" + path[0] + "-first", object="fine_tuning.job.event", created_at=2,
                 level="warn", message="private-org details", type="message", data=None),
        ]
        offset = 0
        if "after" in q:
            if q["after"] != [events[0]["id"]]:
                return self.reply(400, {})
            offset = 1
        limit = int(q.get("limit", ["20"])[0])
        return self.reply(200, dict(object="list", data=events[offset:offset + limit], has_more=offset + limit < len(events)))


def verify(jar, engine):
    with job_gateways(jar, engine, Provider) as (stack, first, second, admin, upstream):
        def manage(method, path, data, expected=201):
            status, obj = api(first, method, path, data, admin)
            assert status == expected, (method, path, status)
            return obj

        def tenant():
            team = manage("POST", "/teams", {"name": "fine-tune-" + secrets.token_hex(8)})["id"]
            root = f"/teams/{team}/llm/"
            provider = manage("POST", root + "providers", {
                "name": "trainer", "adapter": "openai", "secret": upstream.key,
                "base_url": f"http://127.0.0.1:{upstream.server_port}/v1"})
            aliases = {}
            for name, capability in (("documents", "files"), (PUBLIC_MODEL, "fine_tuning"), ("other", "fine_tuning")):
                aliases[name] = manage("POST", root + "models", {
                    "provider_id": provider["id"], "name": name, "capability": capability,
                    "provider_model": MODEL})["id"]

            def token(*grants):
                bearer = manage("POST", "/tokens", {"name": "fine-tune-" + secrets.token_hex(5), "team_id": team,
                              "permissions": ["llm.invoke"], "allowed_model_ids": [aliases[x] for x in grants]})["access_token"]
                wait_caller_snapshots((first, second), bearer)
                return bearer
            return team, root + "providers/" + provider["id"], token

        def client(base, token):
            return stack.enter_context(OpenAI(base_url=base + "/v1", api_key=token, max_retries=0, timeout=20))

        team, provider_path, issue = tenant()
        a = client(first, issue("documents", PUBLIC_MODEL))
        b = client(second, issue("documents", PUBLIC_MODEL))
        no_files = client(second, issue(PUBLIC_MODEL))
        files_only = client(second, issue("documents"))
        no_training = client(second, issue("documents", "other"))
        _, _, foreign_issue = tenant()
        foreign_token = foreign_issue("documents", PUBLIC_MODEL)
        foreign = client(second, foreign_token)
        foreign_reader = client(first, foreign_token)

        def await_jobs(client, *, present=(), absent=(), statuses=None, allow_policy_transition=False):
            baseline = len(upstream.calls)
            deadline = time.monotonic() + 15
            visible = {}
            while True:
                try:
                    visible = {item.id: item.status for item in client.fine_tuning.jobs.list(limit=100)}
                except APIStatusError as error:
                    if not allow_policy_transition:
                        raise
                    # This list is local and read-only; a new read may observe revocation
                    # only after verifying the fenced attempt sent nothing upstream.
                    assert (error.status_code, error.code) == (409, "policy_changed")
                    body = error.response.json()["error"]
                    assert body["outcome"] == "unknown" and body["retryable"] is False
                    assert error.response.headers.get("x-should-retry") == "false"
                    assert len(upstream.calls) == baseline
                else:
                    if (set(present) <= visible.keys() and set(absent).isdisjoint(visible)
                            and all(visible.get(key) == value for key, value in (statuses or {}).items())):
                        break
                assert time.monotonic() < deadline, (present, absent, statuses, visible)
                time.sleep(0.1)
            assert len(upstream.calls) == baseline

        payload = b'{"messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":"Hi"}]}\n'

        def await_files(client, *, present=(), absent=()):
            await_list(client.files, present=present, absent=absent, providers=(upstream,))

        def upload(c, content=payload, purpose="fine-tune"):
            return c.files.create(file=("examples.jsonl", content, "application/jsonl"), purpose=purpose,
                                  extra_headers={"X-Clever-Model": "documents"})

        def create(c, training, validation=None):
            options = {} if validation is None else {"validation_file": validation}
            return c.fine_tuning.jobs.create(model=PUBLIC_MODEL, training_file=training, seed=42,
                                             method={"type": "supervised"}, metadata={"run": "tenant"},
                                             extra_headers={"X-Caller-Private": "fixture-caller"}, **options)

        train, validate, hidden = upload(a), upload(b), upload(foreign)
        invalid = upload(a, b'{"messages":[{"role":"assistant","content":[{"image_url":"external"}]}]}\n')
        wrong_purpose = upload(a, purpose="batch")
        # Confirm the binding on the consuming replica before testing access or validation.
        await_files(a, present=(train.id, validate.id, invalid.id, wrong_purpose.id))
        await_files(b, present=(train.id,))
        await_files(foreign_reader, present=(hidden.id,))
        for action in (lambda: create(a, hidden.id), lambda: create(a, train.id, hidden.id),
                       lambda: create(no_files, train.id), lambda: create(no_training, train.id),
                       lambda: create(a, wrong_purpose.id)):
            denied(action, 400, 403, 404)
        denied(lambda: create(a, train.id, invalid.id), 400)
        assert upstream.jobs == {}, "Unauthorized or invalid dataset created an upstream job"
        main = create(a, train.id, validate.id)
        native = next(reversed(upstream.jobs))
        assert main.object == "fine_tuning.job" and main.id.startswith("ftjob-") and main.id != native
        assert main.model == PUBLIC_MODEL and main.validation_file == validate.id and main.training_file == train.id
        assert main.seed == 42 and main.organization_id == team and main.metadata == {"run": "tenant"}
        assert "private-" not in main.to_json() and main.trained_tokens is None and main.fine_tuned_model is None

        additional = create(b, train.id)
        cancelled_id = next(reversed(upstream.jobs))
        await_jobs(a, present=(main.id, additional.id))
        await_jobs(b, present=(main.id, additional.id))
        assert a.fine_tuning.jobs.retrieve(additional.id).id == additional.id
        before = len(upstream.calls)
        page = a.fine_tuning.jobs.list(limit=1)
        assert page.has_next_page() and len(page.data) == 1
        end = b.fine_tuning.jobs.list(limit=1, after=page.data[0].id)
        assert not end.has_next_page() and {page.data[0].id, end.data[0].id} == {main.id, additional.id}
        assert len(list(a.fine_tuning.jobs.list(limit=1))) == 2
        for c in (no_training, foreign):
            jobs = c.fine_tuning.jobs
            assert list(jobs.list(limit=1)) == []
            denied(lambda: jobs.retrieve(main.id), 403, 404)
            denied(lambda: jobs.cancel(main.id), 403, 404)
            denied(lambda: jobs.list_events(main.id), 403, 404)
            denied(lambda: jobs.list(after=main.id), 400, 403, 404)
        assert len(upstream.calls) == before, "Foreign requests reached the native provider"

        events = a.fine_tuning.jobs.list_events(main.id, limit=1)
        ev = events.data[0]
        assert events.has_next_page() and ev.type == "metrics" and ev.data["step"] == 12 and "native" not in ev.id
        assert b.fine_tuning.jobs.list_events(main.id, limit=1).data[0].id == ev.id
        end = b.fine_tuning.jobs.list_events(main.id, after=ev.id, limit=1)
        assert not end.has_next_page() and end.data[0].level == "warn" and "private" not in end.to_json()
        assert [x.created_at for x in b.fine_tuning.jobs.list_events(main.id, limit=1)] == [3, 2]
        before = len(upstream.calls)
        denied(lambda: b.fine_tuning.jobs.list_events(additional.id, after=ev.id), 400, 404)
        denied(lambda: b.fine_tuning.jobs.list_events(main.id, after=ev.id + "x"), 400, 404)
        assert len(upstream.calls) == before, "Invalid event cursor reached the native provider"

        cancelled = a.fine_tuning.jobs.cancel(additional.id)
        assert cancelled.status == "cancelled" and upstream.jobs[cancelled_id]["status"] == "cancelled"
        assert b.fine_tuning.jobs.retrieve(additional.id).status == "cancelled"

        native_result = "file-result-provider-" + secrets.token_hex(8)
        report = b"step,train_loss\n1,0.5\n"
        upstream.files[native_result] = (dict(id=native_result, object="file", filename="results.csv",
                                              bytes=len(report), created_at=int(time.time()),
                                              purpose="fine-tune-results", status="processed"), report)
        upstream.jobs[native].update(status="succeeded", trained_tokens=321,
                                     fine_tuned_model="ft:private-base-model:private-org:example",
                                     finished_at=int(time.time()), result_files=[native_result])
        finished = b.fine_tuning.jobs.retrieve(main.id)
        assert finished.status == "succeeded" and finished.trained_tokens == 321
        assert finished.fine_tuned_model == "ft:" + main.id and "private" not in finished.to_json()
        result_file = finished.result_files[0]
        assert result_file != native_result
        await_files(b, present=(result_file,))
        assert b.files.content(result_file).read() == report
        before = len(upstream.calls)
        for unauthorized in (foreign, files_only, no_files):
            denied(lambda: unauthorized.files.retrieve(result_file), 403, 404)
            denied(lambda: unauthorized.files.content(result_file), 403, 404)
            denied(lambda: unauthorized.files.delete(result_file), 403, 404)
            assert list(unauthorized.files.list(purpose="fine-tune-results")) == []
        assert len(upstream.calls) == before
        upstream.jobs[native].update(status="running", trained_tokens=None)
        await_jobs(a, statuses={main.id: "succeeded"})
        stored = a.fine_tuning.jobs.retrieve(main.id)
        assert stored.trained_tokens == 321 and stored.status == "succeeded" and stored.result_files == [result_file]
        failed_job = create(a, train.id)
        await_jobs(b, present=(failed_job.id,))
        upstream.jobs[next(reversed(upstream.jobs))].update(status="failed", finished_at=int(time.time()),
                error={"code": "private", "message": "private", "param": "training_file"})
        failed = b.fine_tuning.jobs.retrieve(failed_job.id)
        assert failed.status == "failed" and failed.error.param == "training_file" and "private" not in failed.to_json()

        live = create(b, train.id)
        await_jobs(a, present=(live.id,))
        await_jobs(b, present=(live.id,))
        before = len(upstream.calls)
        new_key = secrets.token_urlsafe(30)
        manage("PUT", provider_path, {"version": 0, "secret": new_key}, 200)
        upstream.key = new_key
        await_jobs(a, absent=(main.id, additional.id, failed_job.id, live.id), allow_policy_transition=True)
        await_jobs(b, absent=(main.id, additional.id, failed_job.id, live.id), allow_policy_transition=True)
        for operation in (b.fine_tuning.jobs.retrieve, b.fine_tuning.jobs.cancel, b.fine_tuning.jobs.list_events):
            denied(lambda: operation(live.id), 403, 404, 409)
        assert list(a.fine_tuning.jobs.list(limit=1)) == [] and len(upstream.calls) == before
        # Even the uploading replica hides the file until persistence confirms its binding.
        fresh_file = upload(b)
        await_files(b, present=(fresh_file.id,))
        fresh = create(b, fresh_file.id)
        await_jobs(a, present=(fresh.id,))
        assert a.fine_tuning.jobs.retrieve(fresh.id).status == "queued"
        topology = "one JVM" if engine == "h2" else "two JVM replicas"
        print(f"PASS {engine} ({topology}): OpenAI SDK fine-tuning create/list/get/cancel, paginated events, dataset ownership, "
              "provider rotation, result file download, trained tokens and terminal status", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("engines", nargs="*", metavar="ENGINE")
    args = parser.parse_args()
    for database in args.engines or ["h2"]:
        if database not in {"h2", "postgres", "mysql"}:
            parser.error(f"Unsupported database: {database}")
        verify(args.jar.resolve(strict=True), database)
