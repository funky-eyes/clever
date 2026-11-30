# JVM local health-load evidence (pre-GA measurement helper)

This **manual, local-only, bounded** tool records latency and throughput for the
running JVM candidate's `GET /health` endpoint. It is not a sustained stress
test, an HA failover test, an MCP throughput benchmark, a SQL benchmark, nor
proof of production capacity. It does **not** run automatically in CI.

Use a dedicated, disposable, isolated local environment. Start the exact
candidate JVM package using the operator runbook, then run (from the repository):

```bash
python3 scripts/measure_jvm_health_load.py \
  --url http://127.0.0.1:6011/health \
  --requests 1000 --concurrency 8 --timeout 3 \
  > jvm-health-load.json
```

To use TLS, verify the certificate for the local server with a trusted CA;
**do not** disable certificate validation:

```bash
python3 scripts/measure_jvm_health_load.py \
  --url https://localhost:6011/health \
  --ca-file /path/to/approved-test-ca.pem \
  --requests 1000 --concurrency 8 \
  > jvm-health-tls-load.json
```

Allowed targets are only `localhost`, `127.0.0.1`, and `[::1]`, with an
explicit port and exactly `/health`. The tool rejects credentials, query
parameters, other hosts and other paths. It does not use proxies or follow
redirects. Limits: 1–2,000 requests, concurrency 1–32 (not exceeding request
count), and per-request timeout 0.2–10 seconds.

JSON records include client operating system/Python version, request count,
concurrency, HTTP status/error counts, elapsed wall time, requests/second,
and nearest-rank p50/p95/p99/max latency. Failures are included in latency
distribution, and only HTTP 200 counts as healthy. No request/response bodies,
credentials or headers are printed. There are **no invented release targets**.

For a release-owner-selected criterion, optionally pass
`--max-error-rate 0.01` and/or `--max-p99-ms 500`. Those values are
**illustrative, not approved SLOs**; define and review actual targets before
using them. A violated supplied threshold exits 2. With no threshold, the
measurement exits 0 even if errors occur; check the JSON `errors` and
`status_counts` fields explicitly.

## What this does NOT prove

- An isolated loopback health endpoint does not represent real MCP Tool
  execution, HTTP/3 multiplexing, authentication or JDBC throughput.
- A single Python load generator does not model distributed client concurrency,
  multi-replica failover, rate limits, resource leaks or long-running soak.
- Measurements may reflect the client machine, VM scheduling and TLS overhead.
  `p99` on a small sample does not establish a statistically robust tail
  latency for production use.

For GA, separately capture the exact server candidate SHA, archive digest,
database engines/versions, OS/CPU/RAM, number of replicas, client topology,
duration/warm-up, load shape, real authenticated MCP tools/call scenario,
error rate, throughput, p95/p99, CPU/memory/GC, and recoverability during
replica restart, network partition and database outage. Perform this work on
dedicated capacity with explicit release-owner thresholds and a human review.
Use the [GA checklist](https://github.com/funky-eyes/clever/issues/72) and [HA acceptance plan](https://github.com/funky-eyes/clever/issues/86) for release evidence.

Run contract tests:

```bash
python3 -m unittest discover -s scripts/tests -p 'test_jvm_health_load_evidence.py' -v
```


## Bounded authenticated MCP baseline (separate from /health)

For a **synthetic** Local Tool on a disposable loopback JVM, use the
`scripts/measure_jvm_mcp_load.py` script. Unlike the health-only probe, it
requires HTTPS peer verification and a real Bearer credential, sends MCP
`2026-07-28` JSON-RPC requests, and checks the matching result ID/shape.
It does **not** follow redirects or use proxies.

Create a least-privileged test identity and a harmless, already-registered
synthetic Tool. Supply its short-lived session token via a masked environment
variable (never CLI arguments); the script never prints the token or Tool
responses:

```bash
export CLEVER_MCP_BENCH_TOKEN='<masked synthetic session token>'
python3 scripts/measure_jvm_mcp_load.py \
  --url https://localhost:8443/mcp \
  --ca-file /path/to/ephemeral-test-ca.pem \
  --method tools/list --requests 200 --concurrency 4 \
  > mcp-list-baseline.json
python3 scripts/measure_jvm_mcp_load.py \
  --url https://localhost:8443/mcp \
  --ca-file /path/to/ephemeral-test-ca.pem \
  --method tools/call --tool sample_tool \
  --requests 200 --concurrency 4 \
  > mcp-call-baseline.json
unset CLEVER_MCP_BENCH_TOKEN
```

**Safety bounds:** explicit loopback `https://.../mcp` only; 1–1,000
requests, 1–16 workers, 0.2–10-second per-request timeout, at most 1 MiB
of response per call. Only an existing Tool with harmless empty-object
arguments is supported; never load test mutation, payment, account or
production Tools. Client-side success requires HTTP 200, correlated
JSON-RPC and a valid `tools/list` or `tools/call` result. Non-200,
malformed response, MCP error and transport errors count as failures.
The process exits nonzero if any request failed while **still emitting**
the machine-readable sample.

The sample gives p50/p95/p99, throughput and error counts **only for this
single-client-machine loopback scenario**. It does not measure two-host
placement, full end-user Tool workload, GC/SQL resource usage, sustained
soak, availability budget, or SLO acceptance. The human release owner
must choose thresholds and production-representative staging topology
*before* using data for [GA acceptance #86](https://github.com/funky-eyes/clever/issues/86).

Contract regressions:

```bash
python3 -m unittest discover -s scripts/tests -p 'test_jvm_mcp_load_evidence.py' -v
```

## Operator-approved two-host authenticated MCP staging baseline

For [GA acceptance #86](https://github.com/funky-eyes/clever/issues/86), a
**bounded, manual-only** two-host collector is available at
`scripts/measure_jvm_mcp_two_host.py`. It does not change the older
localhost-only probe's default CLI behavior. All remote targets must be
**explicitly approved** by the release/test owner, be dedicated staging
nodes with synthetic non-mutating Tools, and have valid TLS identities.

Preconditions: independently provision two JVM processes on independently
controlled staging hosts sharing a real test PostgreSQL or MySQL deployment;
place the load generator on a separately provisioned client; record exact
artifact SHA/digest, host topology, SQL version, hardware, JVM heap/GC,
connection pool settings, and approved SLO/error budgets separately.
Using distinct DNS names is **not proof** of distinct physical machines.

```bash
export CLEVER_MCP_BENCH_TOKEN='<masked short-lived least-privilege test token>'
python3 scripts/measure_jvm_mcp_two_host.py \
  --url-a https://jvm-a.staging.internal:8443/mcp \
  --url-b https://jvm-b.staging.internal:8443/mcp \
  --approved-host-a jvm-a.staging.internal \
  --approved-host-b jvm-b.staging.internal \
  --ack-isolated-staging \
  --ca-file /path/to/staging-ca.pem \
  --method tools/list --requests 200 --concurrency 4 \
  > two-host-mcp-list.json
unset CLEVER_MCP_BENCH_TOKEN
```

The script runs at most two concurrent *host cohorts* and 1–16 workers
per host, with 1–1,000 requests per host and a 0.2–10 second per-request
deadline. It validates each endpoint's exact hostname and HTTPS
certificate. Neither tokens nor response bodies are written to output.
A separate, opt-in `tools/call --tool synthetic_tool` pass can test a
known harmless Tool with empty arguments, but mutating production Tools,
payment flows and real user data are prohibited.

Records include per-host authenticated MCP result/error counts, wall-time,
p50/p95/p99 and throughput, with the known limitations stamped in JSON.
A successful run **only** shows two bounded staging samples.
It does not demonstrate independent availability, pooled connections,
multi-host RTO/RPO, SQL failover, resource health, sustained soak, or
approved GA SLO compliance. Those still require a supervised #86
scenario with the release owner, independently recorded client/service
samples and explicit stop conditions. Do not run this in routine CI.

Run the no-network contract tests:

```bash
python3 -m unittest discover -s scripts/tests -p 'test_jvm_mcp_two_host_evidence.py' -v
```

## Optional per-request evidence for GA review

For a bounded authenticated MCP run, pass `--include-samples` to either
`measure_jvm_mcp_load.py` or `measure_jvm_mcp_two_host.py`. By default, the
existing summary-only JSON shape is preserved; no per-request records are
emitted. When explicitly enabled, each host report includes up to 1,000
`samples` entries sorted by request ID:

```json
{"request_id":1,"status":200,"latency_ms":2.5,"error_kind":null}
```

The only allowed fields are synthetic request ID, HTTP status (or null
on a transport error), client-observed elapsed milliseconds, and a fixed
error category (`invalid_mcp_response` or `transport_error`). No
Bearer token, response body, request arguments, headers or exception text
is collected. Keep the resulting evidence private and follow staging
data-retention rules.

This makes per-host p50/p95/p99 and error totals independently
recalculable from a small sample, and preserves failed requests in
the latency distribution. Request IDs are correlation identifiers,
**not** wall-clock timestamps. They cannot reconstruct the exact
ordering of simultaneous completions, determine server queueing,
or prove recovery time. The underlying client currently opens a new
HTTPS connection for each request; throughput is therefore not a
pooled-connection or HTTP/2 benchmark.

Example (in the already-approved isolated staging environment):

```bash
python3 scripts/measure_jvm_mcp_two_host.py \
  --url-a https://jvm-a.staging.internal:8443/mcp \
  --url-b https://jvm-b.staging.internal:8443/mcp \
  --approved-host-a jvm-a.staging.internal \
  --approved-host-b jvm-b.staging.internal \
  --ack-isolated-staging \
  --ca-file /path/to/staging-ca.pem \
  --method tools/list --requests 200 --concurrency 4 \
  --include-samples > two-host-mcp-raw-evidence.json
```

The existing explicit authorization, endpoint allowlist, HTTPS,
bounded concurrency, timeout and request count still apply.
Neither raw samples nor a green CI status satisfy #86 without
preapproved SLOs, physical topology proof, fault/soak evidence
and independent release-owner review.

## Offline sample-consistency audit (not GA acceptance)

Once the approved two-host MCP report has been collected with
`--include-samples`, run the stdlib-only verifier against that private JSON:

```bash
python3 scripts/verify_jvm_mcp_evidence.py \
  --report two-host-mcp-raw-evidence.json
```

It enforces a 2 MiB evidence-file cap, rejects duplicate JSON keys and
non-finite numbers, and requires two distinct non-loopback HTTPS MCP
hostnames, a complete set of request IDs (maximum 1,000 per host),
bounded worker counts, and the expected four-field redacted samples.
It independently recalculates the nearest-rank p50/p95/p99/max,
HTTP/transport status counts, MCP-validation failures and aggregate
error rates. An HTTP 200 carrying a malformed MCP response still
counts as a failure. Any mismatch fails closed with exit code 2.

A verified report returns a small JSON result including
`"consistent": true` and **`"ga_approved": false`**. The verifier
does not authenticate the report's origin, establish that DNS names
represent independent machines, independently repeat the live calls,
or supply missing fault windows, SQL/GC metrics, soak evidence or
release-owner approval. Original benchmark artifacts should be
retained under the organization's approved evidence policy; never
substitute this verifier's output for the original samples.

Run the offline contract regressions:

```bash
python3 -m unittest discover -s scripts/tests \
  -p 'test_jvm_mcp_evidence_verifier.py' -v
```
