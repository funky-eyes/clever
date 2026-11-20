# Local MCP snapshot JVM diagnostic — 2026-11-21

This is an isolated short local diagnostic, not a production, k3s, release or GA benchmark. It has not been compared with Context Forge. No Native build was run. Host: macOS 26.4.1, Apple M4, 10 logical cores, 16 GiB RAM; Oracle GraalVM 25.0.3 JVM, `-Xms256m -Xmx512m`. Source checkout HEAD was `9662ad403a0aa4421b01fe5722aca224efbde998`; existing compiled target was copied into `build/` before the run, not freshly built, so its exact source provenance was not proven. Shaded JAR SHA-256: `0d506090b796874e984497e595ed969662dab9e0b0f6c2630b32b05bb8460b2c`; classpath gives the copied `build/classes` and `build/test-classes` precedence over that JAR.

The fixture adapts `McpJdbcRequestProbeTest`: real Netty HTTP/1 transport, real `McpGatewayHandler`, `RegistryMcpGatewayService`, snapshot-based session JWT validation, a fixed preloaded composite snapshot, and a loopback synthetic MCP upstream for calls, which returns a fixed text sentinel. H2 is in-process memory only and is used to initialize the fixture and load the snapshot; there is no local persistent DB. The snapshot is fixed and has no expiry check, not a production background-refresh, cross-replica, expiration or fail-closed test. Plain HTTP, not TLS; synthetic upstream in the same JVM, no external service/network, no plugins, no real client connections across machines, no production authorization diversity. Client, JVM and upstream share one host; simultaneous Maven activity and client Python scheduling can affect tails. The benchmark is closed-loop and has coordinated omission; it does not establish saturation, sustained capacity or production tail latency.

Each case uses 16 client threads, 2,000 untimed warmup requests and 10,000 measured requests. Mean and nearest-rank percentiles are per-request wall time from immediately before `HTTPConnection.request` to complete response read, excluding JSON response parsing. Throughput is measured completed requests / whole-run wall time, including Python scheduling and JSON validation. Responses counted successful require HTTP 200, JSON-RPC 2.0, the matching request ID, a complete result and no JSON-RPC error. The list must contain the echo tool with an object input schema; the call must return the exact synthetic upstream text sentinel; HTTP errors, JSON-RPC errors, malformed responses, exceptions and client timeouts during the measured window count as errors. Warmup errors are cleared before measurement and are not included. These checks are limited to this fixture and are not comprehensive protocol conformance assertions. `new` creates a new TCP connection per request; `keepalive` reuses one per worker.

| method | connection | mean ms | P95 ms | P99 ms | P99.9 ms | successful req/s | errors |
|---|---|---:|---:|---:|---:|---:|---:|
| tools/list | keepalive | 1.629 | 3.455 | 4.860 | 7.882 | 9438 | 0/10000 |
| tools/list | new | 2.499 | 4.241 | 6.982 | 28.287 | 6246 | 0/10000 |
| tools/call | keepalive | 2.486 | 4.827 | 6.824 | 33.409 | 6248 | 0/10000 |
| tools/call | new | 3.131 | 5.039 | 7.119 | 37.671 | 4996 | 0/10000 |

Sampling `ps` for the JVM PID every 0.5 seconds across all four cases (16 observations, including pre-warmup and inter-case time) gave mean CPU 278.4%, max 450.2% (100% = one logical core), max RSS 422,928 KiB. This includes the in-JVM upstream and H2; no per-case or separate upstream/client resource attribution was collected. Sampling is coarse and peaks may be missed.

The existing JDBC datasource/statement proxy was enabled after snapshot initialization for the entire warmup and measurement period: **0 connections, 0 statement executions, 0 commits**; the synthetic upstream observed 24,000 calls (two call cases, each warmup 2,000 plus 10,000 measurements). The probe is a global window using AtomicBoolean and LongAdder rather than thread-local state, so it includes request dispatch and business threads using that wrapped datasource. It counts JDBC operations using that wrapped datasource across threads, not arbitrary JDBC resources outside it or all possible routes and plugins. Fixed snapshot request paths in this fixture accessed no wrapped JDBC. It does not prove all non-console requests have no synchronous DB access, nor that production wiring uses this snapshot.

Raw sorted latency samples and summaries: `snapshot/tools-{list,call}-{keepalive,new}.json`; time-stamped resource samples: `snapshot/resource-samples.json`. The earlier synthetic-handler-only results are at the parent folder and are a lower-level diagnostic without authentication, Registry or actual upstream; they are not interchangeable with the above.

## Reproduction from retained directory

From the checkout root, with GraalVM 25 and the copied `build/` tree retained:

```sh
javac -cp /private/tmp/clever-memory-bench-20261121/build/classes:/private/tmp/clever-memory-bench-20261121/build/test-classes:/private/tmp/clever-memory-bench-20261121/build/clever-core-0.3.42.jar -d /private/tmp/clever-memory-bench-20261121 /private/tmp/clever-memory-bench-20261121/SnapshotBenchServer.java
java -Xms256m -Xmx512m -cp /private/tmp/clever-memory-bench-20261121:/private/tmp/clever-memory-bench-20261121/build/classes:/private/tmp/clever-memory-bench-20261121/build/test-classes:/private/tmp/clever-memory-bench-20261121/build/clever-core-0.3.42.jar icu.funkye.clever.mcp.SnapshotBenchServer
```

The fixture writes a disposable local test session token, prints an ephemeral loopback port and PID. In a second terminal run (requires permission to run `ps`):

```sh
python3 /private/tmp/clever-memory-bench-20261121/snapshot/load.py <port> <pid> 10000
```

Stop the server with Ctrl-C to print the JDBC and upstream counters; remove `/private/tmp/clever-memory-bench-20261121/session-token`. Running the load client overwrites JSON outputs; copy them first to retain prior samples. The fixture and copied dependencies are temporary and may be removed by OS cleanup.
