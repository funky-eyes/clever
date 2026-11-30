# MCP performance baseline and benchmark procedure

This document records preliminary Clever measurements from 2026-11-20 and a reusable benchmark procedure. The later [Java gateway comparison](benchmarks/README.md#java-comparison-500k) records the completed comparison with AISIX and Context Forge. Use [Context Forge](COMPATIBILITY.md) for functional alignment and [GA ledger #72](https://github.com/funky-eyes/clever/issues/72) for current release acceptance.

## Available measurements

On 2026-11-20, an isolated synthetic authenticated HTTPS MCP workload exercised a local macOS ARM64 JVM and a remote PostgreSQL connection forwarded over the network. Each case used 200 requests and a no-side-effects test Tool. The measured JVM payload predates the current uncommitted snapshot work. Results below are from `/private/tmp/clever-mcp-perf-20261120/results.json`; those temporary files are not a durable release artifact.

| Method | Concurrent clients | Completed requests/s | P50 ms | P95 ms | P99 ms | Errors |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| tools/list | 4 | 8.947 | 440.909 | 488.586 | 528.865 | 0/200 |
| tools/list | 16 | 31.879 | 447.918 | 723.767 | 852.118 | 0/200 |
| tools/call | 4 | 4.723 | 839.613 | 887.720 | 916.307 | 0/200 |
| tools/call | 16 | 16.791 | 852.456 | 1627.657 | 1631.524 | 0/200 |

The loader validates HTTP status, MCP response structure and matching JSON-RPC ID, rather than counting HTTP 200 alone. These observations include client and network overhead, PostgreSQL forwarding and upstream execution; they do not isolate gateway-only latency. Each operation creates a new HTTPS connection (`Connection: close`), so the test includes a TLS handshake per request. The small sample, closed-loop fixed concurrency, local load generator, lack of a direct-upstream baseline, and forwarded database path preclude a production capacity or relative-product conclusion. The stored result has no JVM CPU or RSS sample for these four cases; other sampled data must not be attributed to them without a proven common measurement window. Zero errors in 200 requests is not evidence of a production error-rate SLO.

A separate short diagnostic run after the installed-plugin empty-hook fast path used 50 requests per method at concurrency 4: tools/list 11.649 requests/s, P95 380.846 ms, P99 381.377 ms; tools/call 5.197 requests/s, P95 760.881 ms, P99 762.485 ms; both had zero recorded errors. It is an independent diagnostic and does not benchmark the composite snapshot path, which is not wired to production routes. More extensive testing was interrupted. The available script is deliberately capped at 16 concurrent requests and 1000 total requests and cannot establish saturation capacity.

## Reference methods

- [Apache APISIX's HTTP benchmark](https://apisix.apache.org/docs/apisix/benchmark/) compares a baseline proxy with plugin configurations. It is a generic HTTP benchmark, not an MCP result. The [API7 benchmark repository](https://github.com/api7/api7-gateway-performance-benchmark) provides separate load-generator, gateway and upstream deployment and a fixed-arrival-rate approach.
- [AISIX performance and sizing](https://docs.api7.ai/ai-gateway/deployment/performance-and-sizing) reports latency distributions and resource use across load levels with a mock upstream and direct-upstream baseline. Its chat-proxy workload is not MCP. Its [worker documentation](https://docs.api7.ai/ai-gateway/deployment/thread-per-core-workers) explains why connection distribution affects interpretation.
- [Higress HiMarket MCP observability](https://higress.ai/en/docs/himarket/himarket-observability-overview/) is useful for selecting status, latency and Tool/Server monitoring dimensions. It is not a reproducible MCP load-test report.

## Benchmark procedure

Use a dedicated environment and disposable PostgreSQL/MySQL instances where applicable. Record exact commit/tree and dirty state, artifact digest, JVM vendor/version and flags, OS/kernel, CPU architecture and assigned cores, memory, database and connection-pool settings, network/TLS and certificate setup, transport, topology, replica count, registered object counts and payload sizes. Collect an upstream control and measure network/database latency where practical. Never use production credentials or real side-effecting Tools.

1. Measure direct synthetic upstream, then MCP `server/discover`, `tools/list`, `tools/call` and the explicitly specified mixed logical-client workflow. Include warm connections and a separately labeled new-connection case; document authentication, scopes, virtual-server associations, Tool schema and upstream delay. Measure plugins, audit and OAuth in separate named configurations instead of silently disabling them.
2. Use the selected Clever workload and include concurrency and offered-load sweeps. Document warm-up, duration, offered load, achieved success throughput, concurrency, connection count, repetitions and timeout/error classification. Report generator capacity and dropped or queued requests so coordinated omission and client saturation do not hide tail latency. Sample counts must be adequate for the reported percentiles.
3. At each load record P50/P95/P99/max, throughput, error and timeout rates, response-size distribution, CPU, RSS and JVM heap/GC, gateway connections/threads, database query/connection activity and database CPU/memory. Record whether metrics include failed requests. Measure upstream/gateway time separately where instrumentation permits; do not claim a subtraction of unrelated percentiles is gateway latency.
4. Verify authenticated request correctness and retry behavior under load, and count **request-thread** JDBC operations separately from asynchronous refresh. Test multi-replica metadata changes, credential and permission revocation, snapshot expiry, refresh failure, database interruption and recovery. Verify configured staleness and fail-closed behavior; report availability and consistency failures, not only successful requests.
5. Pin the JVM artifact under test. Run Native measurements only when separately authorized at the Native RC stage. Save raw samples, load-generator configuration, machine-readable summaries, resource time series and provenance/checksums. Record skipped scenarios and their reasons.

## Historical Context Forge reference

[Context Forge performance testing, version 0.9.0](https://ibm.github.io/mcp-context-forge/0.9.0/testing/performance/) describes Locust MCP-specific discovery, calls, churn and sustained-load workloads. Its legacy handshake examples require an updated handshake for modern Clever clients: Clever's supported downstream version is 2026-07-28. Its [profiling guidance](https://ibm.github.io/mcp-context-forge/latest/development/profiling/) distinguishes MCP from other interfaces.

The earlier comparison plan evaluated published throughput, average and median latency, and failure rates. The source figures below remain available for interpreting that plan. The completed project comparison and its measured conditions are in the [Java benchmark report](benchmarks/README.md#java-comparison-500k).

One historical source is IBM's [OpenShift with CrunchyData PGO report at source revision `a97ef7df7e4f1326aaf5b8da641f8677eac458d0`](https://github.com/IBM/mcp-context-forge/blob/a97ef7df7e4f1326aaf5b8da641f8677eac458d0/docs/docs/deployment/openshift-pgo.md). It reports an OCP 4.20 topology with three gateway pods, three NGINX and PGO PostgreSQL; its no-plugin row gives **292 RPS, 59 ms average, 44 ms median and 0% failures**, and its three-enforce-plugin row gives **288 RPS, 57 ms average, 44 ms median and 0% failures**. The document describes a Locust MCP workload with 125 users, spawn rate 30/s and 60s runtime, but does not supply P95/P99 in these rows or establish that the result was obtained with release 1.1.1.

The same source separately reports an OCP Large table with ranges across clusters: 125 users, 262–331 RPS and 242–357 ms average; 300 users, 260–522 RPS and 449–929 ms average; 500 users, 328–601 RPS and 657–1275 ms average; and 750 users, 300–669 RPS and 1029–1888 ms average. Its reported failures are 0% for the first three rows and 0–0.2% for 750 users. The source does not establish which endpoints of these independent ranges came from the same run, so do not fabricate per-run pairings or combine these rows with the separate OCP 4.20 plugin table. Verify the published report and revision before using the figures; treat missing workload, version or environment details as unknown rather than inventing them.
