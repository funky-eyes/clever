# Warmed HTTP/1.1 gateway CPU and GC investigation

This diagnostic used the candidate JAR SHA-256 `e2350dc53a11415468a08327c25e8d3dcf7ebf61d9003dabee1bbed949e272a5`, GraalVM CE 25.0.4.1.1 and the isolated API-token fixture described in the [parent report](../README.md). Gateway and Spring AI upstream had 2 CPU / 2 GiB limits on different k3s nodes; the load generator used a third shared node, with a 4-CPU limit. The gateway used the H2 in-memory snapshot configuration, HTTP/1.1, `-XX:ActiveProcessorCount=2`, `-XX:MaxRAMPercentage=70`, GC/safepoint logging and the explicitly recorded JFR configuration. These are diagnostics, not an isolated capacity, security, or release-acceptance result.

Every JVM was restarted for its group. Before each measured group, 15,000 validated `tools/list` and 15,000 validated `tools/call` requests were sent through an actual human-subject API token; the driver also issued 128 extra warmup requests per worker. All requested warmup results, gateway Prometheus snapshots, measured result JSON, JFR GC events, and access logs are retained with no credential values. Warming exercises the paths but does not prove JIT compilation has stopped or guarantee absence of quota throttling.

## CPU stack recording

The main G1 recording used four closed-loop workers and 100,000 valid `immediate` calls, with no errors; upstream counters and gateway success counters both increased by exactly 100,000. The driver measured 65.855 seconds and 1,518.5 successful requests/s; gateway Prometheus deltas gave request mean 1.988 ms, `request_local` 0.714 ms and `business_local` 0.408 ms. JFR included Java execution sampling at 10 ms and GC/safepoint events. Sampling and logging have overhead; the throughput is not a no-profiler capacity number. The container experienced CPU quota throttling during this diagnostic. The rolling P99/P99.9 after this short run also includes its preceding warmup and is not an isolated call-only measurement.

The [Java execution flame graph](g1hotprofile.svg) is built from **6,530** `jdk.ExecutionSample` events whose timestamps fell within the driver's measurement interval. Hover over a frame for its inclusive sample count; width means share of Java samples, not request time or total process CPU. JFR execution samples do not cover all native, JVM compiler or GC CPU. 207 recorded stacks were truncated. The [sample summary](g1hotprofile.summary.json), [category breakdown](g1hotprofile.breakdown.json), and compressed folded stacks are available for recalculation. Values below are *exclusive leaf* groups and add across groups; Java/library work is apportioned by the sampled leaf, not by the caller's module:

| Sampled leaf group | Samples | Share of Java execution samples |
| --- | ---: | ---: |
| Netty | 1,160 | 17.76% |
| Clever methods | 997 | 15.27% |
| Jackson | 718 | 11.00% |
| Reactor | 564 | 8.64% |
| `HashMap` methods | 512 | 7.84% |
| String methods | 361 | 5.53% |
| JDK crypto | 87 | 1.33% |
| H2 | 31 | 0.47% |
| Other JVM and libraries | 2,100 | 32.16% |

Inclusive stack presences overlap and **must not be added**: `McpUpstreamClient.invokeInternal` appears in 1,490 samples (22.82%), `AuthService` in 865 (13.25%), `LocalJwtService.verify` in 373 (5.71%), request validation in 226 (3.46%), and `JdbcGatewayToolSnapshotLoader.Snapshot.copy` in 223 (3.42%). A sample with `AuthService.constantTime` as its leaf occurred 114 times (1.75%). The named snapshot-refresh thread produced 52 samples; H2 activity is not proof of request-thread JDBC or lack thereof.

Source and candidate-bytecode inspection showed `findToolsByName` constructs a list and defensively copies Tool records, including deep copies of mutable JSON nodes; copied nodes must retain isolation and authorization/freshness fences. The authentication path performs a constant-time comparison with the bootstrap token and cryptographic verification. Potential work includes reducing repeated snapshot copies without exposing mutable schema data, reducing repeated header normalization and object allocation, and investigating crypto/allocation costs while retaining constant-time and authorization semantics. These are measured investigation candidates, not demonstrated safe changes or promised speedups.

## Low-rate warmed GC comparison

Each collector used a new, equivalently warmed JVM. The single worker waited 10 ms *after* each completed call; each measured group had 30,000 successful calls and no errors. Measured durations exceeded 394 seconds, longer than the gateway percentile implementation's maximum 300-second rolling window; hence the final rolling estimates contain post-warmup `call` traffic rather than the earlier `list`/`call` warmups. They remain rolling-window estimates, not exact whole-run quantiles. `request_local` starts after header decoding and subtracts the same request's recorded upstream interval. It is wall time, not CPU time, and omits protocol work before decoded headers. `business_local` is contained within that scope; read/write phases overlap other phases, so do not sum their percentiles or subtract unrelated percentile estimates.

| Collector | Successful QPS | `request_local` mean | Rolling local P99 | Rolling local P99.9 | `business_local` mean | Largest recorded GC pause |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| G1 | 76.1 | 0.636 ms | 1.188 ms | 4.882 ms | 0.410 ms | 40.194 ms |
| ZGC | 76.0 | 0.673 ms | 1.475 ms | 4.456 ms | 0.444 ms | 0.069 ms |

G1 recorded 54 GC pauses above 2 ms; ZGC recorded none. The corresponding full gateway request means were 2.035 and 2.074 ms; the separately recorded upstream round trips account for the difference from local means. The G1 container reported no throttled periods during its measurement; ZGC reported one. Parent-cgroup sampling was not available for the complete G1 measurement. The user subsequently requested focusing on the CPU profile instead of further cgroup investigation.

The G1 and ZGC sample-end `memory.current` readings were 312 MiB and 1,553 MiB. These are two readings rather than peak memory and include file cache/shared memory. A separate ZGC inspection showed significant committed/cached heap; the values should not be interpreted as retained Java live objects. This short comparison does not justify changing the default collector under a 2 GiB limit.

Access-log timestamps and the JFR GC pause timeline were compared for the **full gateway request** interval with a ±1 ms tolerance. Each group had exactly 30,000 matching successful POST access records. Of the slowest approximately 0.1%, 7 of 31 G1 requests and 2 of 31 ZGC requests overlapped a recorded GC pause. Timing overlap is not proof of causation, and this is not a per-request `request_local`/GC correlation. Non-GC scheduling, I/O, concurrent GC and measurement overhead remain possible contributors to tail latency.

## Reproduction and evidence limits

`analyze.py` recomputes measurement-window Prometheus mean/count deltas, cgroup counters and JFR pause summaries; it asserts the request/phase counts match successes. `correlate.py` recomputes the limited access-log correlation. `flamegraph.py` consumes JDK 25 `jfr print --json --stack-depth 64 --events jdk.ExecutionSample` and accepts the measured result JSON to filter timestamps. The raw JFR is retained locally outside the repository; publishing it requires separate review. The XML SVG and 6,530 sample count were validated. Scripts contain fixture addresses and must be adapted for a new deployment.

No default GC, production code or release configuration was changed. The API-token snapshot fixture is not evidence that all production MCP paths avoid synchronous JDBC; the repository's human-delegated token requirement for per-request authoritative JDBC revalidation remains a separate security contract.
