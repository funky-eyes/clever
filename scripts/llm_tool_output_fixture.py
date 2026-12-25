"""Synthetic plain-text evidence shared by the two CLI evaluation fixtures."""

from contextlib import contextmanager
from http.client import HTTPConnection, HTTPException, HTTPSConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import re
import threading
import time
from urllib.parse import urlsplit
from typing import NamedTuple
from uuid import UUID

VARIANTS = ("baseline", "collapsed", "missing-fact")
REQUIRED_FACTS = (
    "ERROR src/build_fixture.py:17 decode failed (E042)",
    "DETAIL 预期字段 worker_id",
    "Build exited with status 2",
)
REPEATED_LINE = "INFO Checked cached build input; no changes detected"


class Task(NamedTuple):
    label: str
    header: str
    repeated: str
    facts: tuple
    prompt: str
    answer: str


_TASKS = {
    "build-log": Task(
        "repeated build log", "Starting isolated build", REPEATED_LINE, REQUIRED_FACTS,
        "Return exactly three lines copied verbatim, with no Markdown: the ERROR line, "
        "the DETAIL line and the line giving the build exit status, in that order.",
        "\n".join(REQUIRED_FACTS),
    ),
    "locate-code": Task(
        "repeated search results", "Search results for decode_worker",
        "tests/worker.py:37:    assert decode_worker(payload) == expected",
        ("src/worker.py:37:def decode_worker(payload):",
         "src/worker.py:73:    return decode_worker(payload)",
         "src/legacy.py:37:def decode_worker_v1(payload):",
         "Search exited with status 0"),
        "Return only the path:line defining the exact function decode_worker in src, "
        "excluding calls and similarly named functions. No Markdown.",
        "src/worker.py:37",
    ),
    "fix-test": Task(
        "failing boundary assertion", "Running tests/test_limit.py",
        "INFO Resetting the worker queue for the next test",
        ("CONTRACT accepts(n) is True for n <= 8 and False otherwise",
         "FAIL tests/test_limit.py:18: assert accepts(8) is False",
         "AssertionError: assert True is False", "Tests exited with status 1"),
        "Return only the corrected Python assert statement for the failing boundary test. "
        "Keep the input and the 'is' comparison, changing only the expected boolean "
        "to match the contract. No Markdown.",
        "assert accepts(8) is True",
    ),
}
TASKS = tuple(_TASKS)


def task_label(task):
    return _TASKS[task].label


def task_prompt(task):
    return _TASKS[task].prompt


def grade_answer(task, answer):
    # Match the complete answer without executing model-supplied code.
    return isinstance(answer, str) and answer.strip().splitlines() == _TASKS[task].answer.splitlines()


def fixture_text(variant, task="build-log"):
    if variant not in VARIANTS:
        raise ValueError(f"unknown tool-output variant: {variant}")
    if task not in TASKS:
        raise ValueError(f"unknown tool-output task: {task}")
    case = _TASKS[task]
    repetitions = 64 if variant == "baseline" else 1
    facts = case.facts[1:] if variant == "missing-fact" else case.facts
    lines = [case.header, *([case.repeated] * repetitions), *facts]
    return "\n".join(lines) + "\n"


def tool_output_lines(text):
    """Remove Claude Read line numbers without changing the content or order."""
    return [re.sub(r"^\s*\d+[→\t]", "", line) for line in text.splitlines()]


def observe_tool_text(text, task="build-log"):
    lines = tool_output_lines(text)
    return {
        "tool_output_bytes": len(text.encode("utf-8")),
        "evidence_preserved": all(fact in lines for fact in _TASKS[task].facts),
    }


def gateway_origin(gateway_url):
    origin = urlsplit(gateway_url)
    if (not origin.hostname or origin.path or origin.query or origin.fragment or origin.username is not None
            or origin.port == 0 or (origin.scheme != "https"
                                    and (origin.scheme != "http" or origin.hostname != "127.0.0.1"))):
        raise ValueError("Expected an HTTPS or IPv4 loopback origin")
    return origin


def gateway_connection(origin):
    # A direct socket avoids proxy variables and HTTP redirects.
    connection = HTTPSConnection if origin.scheme == "https" else HTTPConnection
    return connection(origin.hostname, origin.port, timeout=10)


@contextmanager
def observe_inference(gateway_url, token, *, inspection=None, local_token=None):
    """Capture request IDs at the CLI boundary."""
    origin = gateway_origin(gateway_url)
    if inspection is None and (origin.scheme != "http" or origin.hostname != "127.0.0.1" or not origin.port):
        raise ValueError("The fixture gateway must be local")
    proxy_token = local_token or token
    requests = []

    class Observer(BaseHTTPRequestHandler):
        timeout = 10

        def log_message(self, *_):
            pass

        def do_GET(self):
            self.forward("/v1/models")

        def do_POST(self):
            self.forward("/v1/messages", "/v1/messages/count_tokens", "/v1/responses")

        def forward(self, *routes):
            path = urlsplit(self.path)
            if path.scheme or path.netloc or path.path not in routes:
                self.send_error(404)
                return
            if (self.headers.get("Authorization") != "Bearer " + proxy_token
                    and self.headers.get("X-Api-Key") != proxy_token):
                self.send_error(401)
                return
            try:
                size = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                self.send_error(400)
                return
            if not 0 <= size <= 1024 * 1024 or self.headers.get("Transfer-Encoding"):
                self.send_error(413)
                return
            connection = gateway_connection(origin)
            started = False
            try:
                payload = self.rfile.read(size) if size else None
                if inspection is not None and not inspection.accept(path, payload):
                    self.send_error(403)
                    return
                connection.putrequest(self.command, self.path)
                for name, value in self.headers.items():
                    key = name.lower()
                    if inspection is not None and key in {"authorization", "x-api-key"}:
                        continue
                    if key in {"accept", "authorization", "content-length", "content-type", "x-api-key"} or key.startswith("anthropic-"):
                        connection.putheader(name, value)
                if inspection is not None:
                    connection.putheader("Authorization", "Bearer " + token)
                connection.endheaders(payload)
                with connection.getresponse() as response:
                    request_id = response.getheader("X-Clever-Request-ID")
                    if inspection is not None:
                        inspection.response(path.path, request_id, response.status)
                    if 300 <= response.status < 400:
                        self.send_error(502)
                        return
                    if path.path in {"/v1/messages", "/v1/responses"}:
                        requests.append((request_id, response.status))
                    self.send_response(response.status)
                    for name, value in response.getheaders():
                        if name.lower() in {"content-type", "request-id", "x-request-id", "x-clever-request-id"}:
                            self.send_header(name, value)
                    self.end_headers()
                    started = True
                    while chunk := response.read1(16384):
                        self.wfile.write(chunk)
            except (OSError, HTTPException):
                if inspection is not None:
                    inspection.transport_failed()
                if not started:
                    self.send_error(502)
            finally:
                connection.close()

    with ThreadingHTTPServer(("127.0.0.1", 0), Observer) as observer:
        threading.Thread(target=observer.serve_forever, daemon=True).start()
        try:
            yield f"http://127.0.0.1:{observer.server_port}", requests
        finally:
            if inspection is not None:
                inspection.seal()
            observer.shutdown()


def settled_usage(api, base, admin, team, caller, requests):
    """Read inference attempts and the dedicated caller's cache usage from Clever."""
    if len(requests) != 2:
        raise RuntimeError("Expected two observed inference requests")
    ids = [request_id for request_id, _ in requests]
    if len(set(ids)) != 2 or any(status != 200 for _, status in requests):
        raise RuntimeError("Inference request capture failed")
    try:
        if not all(isinstance(value, str) and str(UUID(value)) == value for value in ids):
            raise ValueError()
    except ValueError:
        raise RuntimeError("Inference response did not provide valid Clever request IDs") from None
    root = f"/teams/{team}/llm/usage"
    terminal = []
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        terminal.clear()
        for request_id in ids:
            status, data = api(base, "GET", f"{root}/attempts?request_id={request_id}", bearer=admin)
            if status != 200 or data["request_id"] != request_id:
                raise RuntimeError("Clever attempt lookup failed")
            rows = data["attempts"]
            if not rows or any(row["usage_state"] == "pending" for row in rows):
                break
            if len(rows) != 1 or rows[0]["attempt"] != 1 or rows[0]["outcome"] != "success":
                raise RuntimeError("Expected one successful attempt per inference request")
            row = rows[0]
            terminal.append({"request_id": request_id, **{key: row[key] for key in
                             ("attempt", "alias", "provider_model", "operation", "outcome", "usage_state", "tokens")}})
        if len(terminal) == len(ids):
            break
        time.sleep(0.05)
    else:
        raise TimeoutError("Clever usage did not settle")

    status, aggregate = api(base, "GET", f"{root}?caller_id={caller}", bearer=admin)
    if status != 200 or aggregate["usage_states"]["pending"]:
        raise RuntimeError("Clever caller usage lookup did not show settled usage")
    # Token-count requests can also be present in caller usage. They contribute no inference tokens.
    tokens = {key: aggregate["tokens"][key] for key in ("input", "output", "cached", "total")}
    for key in ("input", "output", "total"):
        known = [row["tokens"][key] for row in terminal if row["tokens"][key] is not None]
        if tokens[key] != (sum(known) if known else None):
            raise RuntimeError("Clever caller usage did not match the observed inference attempts")
    states = [row["usage_state"] for row in terminal]
    return {
        "source": "loopback_mock",
        "attempts": terminal,
        "tokens": tokens,
        "provider_reported_attempts": states.count("provider_reported"),
    }
