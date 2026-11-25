# MCP diagnostics — 2026-11-21

These historical JVM investigations used different, generally uncommitted candidates and test setups. They are **diagnostics, not current behavior, release-candidate evidence, production capacity, or a GA/ContextForge comparison**. No Native Image was built. Run current tests on the exact candidate before drawing current conclusions. The complete original reports, tables, candidate hashes, commands and caveats remain in Git (see [Retrieving the full reports](#retrieving-the-full-reports)).

## Transport and protocol

A shared four-vCPU k3s host ran the generator, JVM and synthetic upstream; PostgreSQL was accessed via local port-forward. Oracle GraalVM 25+37.1 ran an uncommitted source archive (SHA-256 `87f15ac33d357af84a503b2da2616bb0e3a9b92ec8a14975c997ca3ff77b0302`), with JAR SHA-256 `53a48b191d066d4428631c94270ef294360fa1fda7ce9b0f45a050dfc5da5b52`. TLS, JSON-RPC validation and actual protocol negotiation, including h3 ALPN, were checked. One closed-loop run per row used 16 workers, 2,000 warmups and 20,000 measured requests; successful-only latency excludes errors.

| Protocol | tools/list success, req/s, P99 ms | tools/call success, req/s, P99 ms | call errors |
| --- | --- | --- | ---: |
| HTTP/1.1 | 20000/20000, 492.737, 53.835 | 19981/20000, 444.352, 60.847 | 19 |
| HTTP/2 | 20000/20000, 401.612, 58.719 | 19966/20000, 359.356, 65.590 | 34 |
| HTTP/3 | 20000/20000, 1062.385, 28.270 | 19915/20000, 604.696, 43.215 | 85 |

Separate, differently instrumented runs observed `-32603`, outer `IOException`, and rate-limited `local_tool_transport/io` events; they cannot attribute individual errors in the first run. The co-located workload, lack of repeated runs, isolated CPU, fixed arrival rate and network baseline preclude protocol-capacity conclusions. The comparison and formal benchmark requirements are in [the performance baseline](../MCP_PERFORMANCE_BASELINE_2026-11-20.md) and [2c2g plan](../MCP_2C2G_BENCHMARK_PLAN_2026-11-21.md).

## Latency decomposition

The same diagnostic JAR was used with in-memory H2 on shared hosts: generator/JVM/upstream co-located with an HTTP/1.0 implicit-close fixture, then generator on a separate host with an HTTP/1.1 TCP_NODELAY fixture. Each cell used 500 warmups and 2,000 closed-loop requests at 1, 4 or 16 workers, validated TLS and negotiated protocol. At 16 workers the split-host `tools/list` / `tools/call` results were respectively 628.380 / 583.518 req/s (HTTP/1.1), 436.049 / 413.085 (HTTP/2), and 807.413 / 746.513 (HTTP/3), with zero measured errors. Same-host calls had errors in several cells; the fixtures and topologies changed together, so this does not establish their cause. The 2,000-sample P99.9 has only about two observations above it.

Direct upstream controls omitted Clever, authentication, TLS and MCP. The HTTP/1.0 and HTTP/1.1 controls changed connection reuse and TCP_NODELAY together; their percentiles cannot be subtracted from MCP latency. Sanitized aggregates and adapted driver snapshots are in [the retained evidence directory](../benchmarks/2026-11-21-mcp-latency-diagnostic/). The original report includes all per-cell percentiles, CPU, RSS, methodology and reproduction details.

## Local Tool upstream I/O

A 3,008-request GraalVM 25 JDK-client isolation experiment at concurrency 16 observed 19 EOF errors with the HTTP/1.0 implicit-close fixture and none with explicit `Connection: close` or persistent HTTP/1.1; these were single runs. A separate Clever/H2 test of 4,000 measured calls saw 4 errors with implicit close and none in the two alternatives. Rate-limited logs do not classify every error. These results reproduce one fixture failure mode; they do not establish the cause of all prior failures or guarantee real upstream reliability.

A loopback experiment also observed a JDK client internally repeat a GET after the upstream had read the first request: two requests reached the upstream while Clever's pre-dispatch callback ran once. This was an observation of that diagnostic candidate, not a claim about today's implementation. A process-wide JDK retry limit was investigated but has unrelated effects and was not adopted as a product fix. See [single-dispatch design](../LOCAL_TOOL_SINGLE_DISPATCH_DESIGN.md) for the separately documented design and status. The diagnostic build reused console classes of unverified same-tree provenance and is not a release candidate; original artifacts were in temporary storage, not a durable release evidence store.

## Snapshot storage

A working-tree build based on HEAD `ae9e7afc9581e1c955f45567761edc1d3423958d` used compiled classes and a JUnit launcher on GraalVM 25, not a remote Maven build. The corrected isolated-database run passed 22 tests: eight each on PostgreSQL 16 and MySQL 8.4, five on H2 and one other. It exercised OAuth cleanup, composite/governance/plugin/discovery snapshots, Resource/Prompt, Tool snapshot hashes and credential fences using production migration discovery. Classpath archive SHA-256: `0c0a2000acae52ca95452497922c04401fb5f1a20e822fca8be09677a605bc0d`.

The first run had two governance-test precondition failures after reusing a database containing another test's fixture; the corrected run used a fresh database per class and passed without changing product assertions. The original report records class hashes, failure analysis and per-engine counts. It is not the complete Storage Matrix, all data-plane paths, or exact-candidate evidence; temporary logs and staging are not durable release artifacts.

## Local fixed-snapshot microbenchmark

An isolated macOS M4 run used a copied build with unproven exact source provenance, H2 initialization, real Netty/handler/registry code, a **fixed non-expiring** snapshot and an in-process synthetic upstream. It used plain HTTP, no plugins, 16 threads, 2,000 warmups and 10,000 measured requests per case. Successful `tools/list` reached 9,438 req/s with keepalive and 6,246 with new connections; `tools/call` reached 6,248 and 4,996 respectively, all with zero measured errors. A wrapped-datasource probe counted zero connections, statements or commits during the window and the upstream saw 24,000 calls. This only covers that fixture and datasource, not all JDBC resources, routes, production wiring, expiry or multi-replica behavior. Co-location and closed-loop load limit the latency and capacity conclusions; temporary inputs may no longer exist.

## Retrieving the full reports

The reports were consolidated from committed tree `2925a7758149dc7cb88a925f75b2bf5396595904`; this command retrieves each original verbatim, including complete methodology, per-row results and checksums:

```sh
git show 2925a7758149dc7cb88a925f75b2bf5396595904:docs/MCP_PROTOCOL_DIAGNOSTIC_2026-11-21.md
git show 2925a7758149dc7cb88a925f75b2bf5396595904:docs/MCP_LATENCY_DECOMPOSITION_2026-11-21.md
git show 2925a7758149dc7cb88a925f75b2bf5396595904:docs/MCP_UPSTREAM_IO_DIAGNOSTIC_2026-11-21.md
git show 2925a7758149dc7cb88a925f75b2bf5396595904:docs/MCP_SNAPSHOT_STORAGE_DIAGNOSTIC_2026-11-21.md
git show 2925a7758149dc7cb88a925f75b2bf5396595904:docs/mcp-snapshot-local-diagnostic-2026-11-21.md
```

Git history retains report text, not necessarily the original temporary candidate binaries, logs or remote artifacts. Do not treat their hashes as proof that those artifacts are still available.
