# JVM local health-load evidence (pre-GA measurement helper)

This **manual, local-only, bounded** tool records latency and throughput for the
running JVM candidate's `GET /health` endpoint. It is not a sustained stress
test, an HA failover test, an MCP throughput benchmark, a SQL benchmark, nor
proof of production capacity. It does **not** run automatically in CI.

Use a dedicated, disposable, isolated local environment. Start the exact
candidate JVM package using the operator runbook, then run (from the repository):

```bash
python3 scripts/measure_jvm_health_load.py \
  --url http://127.0.0.1:8080/health \
  --requests 1000 --concurrency 8 --timeout 3 \
  > jvm-health-load.json
```

To use TLS, verify the certificate for the local server with a trusted CA;
**do not** disable certificate validation:

```bash
python3 scripts/measure_jvm_health_load.py \
  --url https://localhost:8080/health \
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
Do not use this local tool as a shortcut to mark the GA performance gate green.

Run contract tests:

```bash
python3 -m unittest discover -s scripts/tests -p 'test_jvm_health_load_evidence.py' -v
```
