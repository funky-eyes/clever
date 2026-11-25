# HTTP/1.1 MCP API-token benchmark — 2026-11-24

This records an initial closed-loop measurement, not gateway saturation capacity or GA acceptance. One gateway and one real Spring AI MCP upstream each had Kubernetes requests and limits of **2 CPU / 2 GiB**, on different shared k3s nodes; the load generator ran on a third shared node. Each MCP operation had a separate 2,000-request warmup followed by **500,000 measured requests**, concurrency 16, four client processes and persistent per-worker HTTP/1.1 connections. The client validated the JSON-RPC envelope and ID, and each `tools/call` required a successful `immediate` result containing `ok`. The credential was an actual API token issued to a test human account, with `tools.read` and `tools.execute` permissions. The bootstrap token was used only for setup and metrics.


Related diagnostics: [concurrency](concurrency-investigation/README.md), [CPU and GC](gc-investigation/README.md), and [async-profiler/JIT](gc-investigation/async-profiler/README.md). Later sequential A/B reports cover [Tool access projection](../2026-11-24-tool-snapshot-ab/README.md), [pre-dispatch copies](../2026-11-24-tool-predispatch-copy/README.md), and [argument copies](../2026-11-24-tool-arguments-copy/README.md); their candidates and conditions differ. The [2026-11-25 2 CPU / 4 GiB comparison](../2026-11-25-mcp-gateway-2c4g-comparison/README.md) has separate conditions and a partially stopped Context Forge call run. Read each report's scope before comparing numbers; its associated data and scripts are evidence, not a substitute for the report.

## Results

| Method | Successful / errors | Successful RPS | Client mean | P50 | P95 | P99 | P99.9 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 500,000 / 0 | 2,045.749 | 7.755 ms | 7.139 ms | 11.469 ms | 20.206 ms | 46.402 ms |
| `tools/call` | 500,000 / 0 | 1,894.210 | 8.358 ms | 7.281 ms | 14.053 ms | 32.632 ms | 51.041 ms |

These are client end-to-end latencies; successful-request percentiles exclude errors. The call interval recorded 500,000 upstream attempts and 500,000 `immediate` entries. Mean upstream round-trip was **1.756 ms**, measured at the gateway and including connection, network, upstream work and full-body response handling. The upstream's internal tool-method counter averaged approximately 0.000204 ms; it excludes the upstream HTTP/MCP stack and the network, and its extremely short measured interval should not be interpreted as a network latency.

Gateway timing uses measurement-interval differences of the actual Prometheus `_sum` and `_count` values, collected via a separate h2c connection after warmup and immediately after each measured run. HTTP/1.1 `request_local` and `business_local` counts each increased by exactly 500,000 per method:

| Method | `request_local` mean | `business_local` mean | Full gateway `request` mean |
| --- | ---: | ---: | ---: |
| `tools/list` | 1.415 ms | 0.207 ms | 1.415 ms |
| `tools/call` | 1.621 ms | 0.357 ms | 3.377 ms |

`request_local` is a per-request wall-clock interval from decoded headers to the locally completed response write, less the upstream wait observed on that request. It is not CPU time and omits codec work before decoded headers. A value below 2 ms alone does not prove the complete gateway-processing gate. Do not derive per-request percentiles by subtracting separately aggregated percentiles.

## Resources and timing caveats

The following are cgroup-v2 samples every approximately five seconds, using samples falling inside each measured interval. CPU is expressed in logical cores; 1.0 is one fully used core. `memory.current` includes page cache; the maxima are sampled values, not a proven instantaneous peak. Container-lifetime `memory.peak` is retained in the CSV, not attributed to a single interval.

| Method | Component | Mean CPU cores | Mean memory.current | Max sampled memory.current | Throttled periods / observed periods |
| --- | --- | ---: | ---: | ---: | ---: |
| list | Gateway | 0.927 | 316.7 MiB | 371.9 MiB | 208 / 2,356 (8.83%) |
| call | Gateway | 1.561 | 469.3 MiB | 523.4 MiB | 422 / 2,609 (16.17%) |
| list | Upstream | 0.002 | 220.9 MiB | 221.1 MiB | 0 / 478 |
| call | Upstream | 0.500 | 228.1 MiB | 238.5 MiB | 0 / 2,605 |
| list | Client | 3.315 | 211.3 MiB | 217.3 MiB | 0 / 2,376 |
| call | Client | 3.097 | 213.2 MiB | 225.5 MiB | 0 / 2,570 |

The client had a four-core limit and its node was observed at roughly 97% CPU during the run. It was close to node capacity even without client-cgroup throttling. The gateway also experienced quota throttling. Both conditions limit interpretation of throughput and tail latency; this is not a no-throttling pure-CPU acceptance run. A temporary database helper was started on the upstream node during the last part of the call run; the measured gateway did not connect to it, but its startup is another possible shared-node disturbance. Five-second samplers themselves execute inside the measured containers and contribute a small amount of resource usage.

## JDBC and security boundaries

The measured service used an in-memory H2 JDBC database and enabled the production snapshot route. Process-wide counters increased by 1,296 successful JDBC connection acquisitions and 10,588 SELECTs during list, and 1,394 acquisitions and 11,397 SELECTs during call. They include background snapshot refresh and other background activity; these process counters do **not** distinguish request-thread JDBC from background JDBC. H2 is in-memory, so this run cannot characterize database network or disk wait.

Existing instrumented tests in `McpJdbcRequestProbeTest` and `ApplicationRoutesSnapshotTest` cover selected successful API-token snapshot requests with zero request-thread JDBC. They do not prove every production path has no request-thread JDBC. Dynamic proxy bindings, tasks, unsupported configurations and other fallbacks may still use JDBC. A `tools/call` also necessarily waits on the network/upstream even when local lookup uses memory.

There is a separate unresolved security-contract issue: the repository instructions require human-delegated API tokens to revalidate the JDBC account, membership and roles on every request, whereas the measured snapshot path resolves those checks from an age-bounded authentication snapshot. This measurement demonstrates current behavior; it does not establish compliance with that requirement or immediate revocation.

## Context Forge reference

IBM's [pinned OpenShift/PGO report](https://github.com/IBM/mcp-context-forge/blob/a97ef7df7e4f1326aaf5b8da641f8677eac458d0/docs/docs/deployment/openshift-pgo.md) reports 292 RPS, 59 ms mean, 44 ms median and zero failures for its no-plugin mixed workload, and 288 RPS, 57 ms mean, 44 ms median and zero failures for three enforce plugins. The report describes 125 users, 30/s spawn and a 60-second run with three gateway Pods, three NGINX Pods and PostgreSQL. It does not publish P95/P99 for those rows.

Those figures are useful published reference points, not a valid per-method comparison: its mixed workload, replicas, proxy, backend, machine resources, protocol and dataset differ from this single-gateway closed-loop run. The measured list/call RPS cannot be labeled a Context Forge win. An equivalent mixed workload and independently verified candidate and resource conditions remain necessary for the comparison gate.

## Provenance and files

- Candidate JAR SHA-256: `e2350dc53a11415468a08327c25e8d3dcf7ebf61d9003dabee1bbed949e272a5`; retained at `/private/tmp/clever-6011-benchmark-results-1124/final/candidate.jar`. It was built from an uncommitted working tree based on Git HEAD `51bee3a991275aef6b9238d5ea3e14e59ff09f23`; HEAD alone does not identify the candidate source tree.
- Runtime: GraalVM CE `25.0.4.1.1`, JVM with `-XX:ActiveProcessorCount=2 -XX:MaxRAMPercentage=70`; Netty NIO. Upstream demo JAR SHA-256 `86c4579214b956e68a6ba652990c5c3fefc18042477d486d3998a3680f211f46`.
- Driver SHA-256: `31dc37e3b145c8d7d55f8125abd979361996fe1c0e4448a21fb3ef749789de64`; Python 3.12.16, httpx 0.27.2. Gateway and upstream communication and client-to-gateway traffic used cleartext HTTP/1.1 in a private test network.
- `list.json`, `call.json`, warmup JSON, metric snapshots, upstream counters, sanitized progress logs, cgroup CSVs and compressed signed nanosecond samples are retained here. Raw sample files contain 500,000 positive samples each, and their hashes were checked against the summaries. `python3 analyze.py` recomputes the resource-window and metric deltas from the retained files.
- A redundant second-backend run was stopped after user clarification; it is not included in the reported results.
