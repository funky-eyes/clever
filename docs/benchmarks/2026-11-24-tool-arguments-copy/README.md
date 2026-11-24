# Federated Tool argument-copy comparison — k3s

This sequential, closed-loop comparison measures the additional request-parameter copy reduction. The baseline already contains the Tool access projection and pre-dispatch snapshot optimizations; the optimized candidate adds a single-use isolated parameter snapshot between the post-plugin/schema-validated request and upstream serialization. Both candidates were built from local `main` commit `2cd1a9d` with GraalVM JDK 25. The baseline JAR SHA-256 is `739a90a6ef361a10d95b22d2c0469439826a0c01612a895aa5ac10f9b44d742c`; the optimized JAR SHA-256 is `db898ece63400c1ccabe9f830c995bd52f6d70e5e16e7328178449a732eb74eb`. The full production patch SHA-256 for the optimized working tree was `596097d9ab9010c0ac08f6fd00a3a8ab6b8686a1e7634212a14ee0a849ac5c03`. These were diagnostic JARs, not exact-candidate release builds.

## Conditions

Each version ran in a fresh gateway Pod with 2 CPU / 2 GiB limits on the same k3s node. The client ran on a separate 4 CPU / 1 GiB Pod, and the MCP upstream ran on a third node in a 2 CPU / 2 GiB Pod. Both runs used GraalVM CE 25.4.4.1.1, G1, `-XX:ActiveProcessorCount=2 -XX:MaxRAMPercentage=70`, HTTP/1.1, Netty NIO, in-memory H2, and four closed-loop workers.

Before each measurement, each candidate completed 15,000 successful `tools/list` and 15,000 successful `tools/call` warmups. The client then performed another 128 requests per worker before the measurement barrier. Each method measured 500,000 requests. All four measured rows had zero errors; upstream `immediate` calls increased by exactly 500,000 for `call` and zero for `list`.

The `call` used the benchmark's small `immediate` Tool arguments. It does not represent large or deeply nested real-world payloads. The runs were sequential on shared nodes and were performed once per version, so node activity and JIT variation limit causal claims.

## Results

Gateway-local RT is the HTTP/1.1 `request_local` duration sum delta divided by its count delta. Client RT includes network and upstream time. CPU is the gateway cgroup `usage_usec` delta divided by the wall interval between cgroup snapshots. CFS throttling is the number of periods with throttling divided by observed periods; it does not mean that the same percentage of CPU time was lost. Memory is sampled about every five seconds during the measurement. `memory.current` includes file cache; `anon` is anonymous cgroup memory, not Java heap alone. Sampled maxima are not instantaneous peaks.

| Method | Version | Gateway local mean | Client mean / P99 | QPS | Gateway CPU | CFS throttled periods | `memory.current` mean / sampled max | Anonymous mean / sampled max |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| list | baseline | 0.353 ms | 0.954 / 3.504 ms | 4,190.2 | 1.474 cores | 134 / 1,201 (11.16%) | 433.6 / 508.6 MiB | 261.2 / 302.3 MiB |
| list | optimized | 0.350 ms | 0.982 / 3.856 ms | 4,072.1 | 1.458 cores | 162 / 1,235 (13.12%) | 427.8 / 474.3 MiB | 254.6 / 267.0 MiB |
| call | baseline | 0.466 ms | 1.898 / 5.321 ms | 2,107.3 | 1.525 cores | 172 / 2,377 (7.24%) | 558.6 / 614.1 MiB | 301.3 / 319.3 MiB |
| call | optimized | 0.472 ms | 1.923 / 5.536 ms | 2,079.9 | 1.521 cores | 195 / 2,411 (8.09%) | 524.1 / 567.5 MiB | 267.3 / 280.7 MiB |

## Allocation samples

Separate fresh Pods were used for async-profiler 4.6 allocation profiles (`-e alloc -i 524288`), with the same 15,000-per-method warmup and 100,000 measured calls at concurrency four. Both profile runs had zero errors and exactly 100,000 upstream `immediate` invocations. Profiling was not enabled during the 500,000-request performance measurements.

| Sampled allocation measure | Baseline | Optimized |
| --- | ---: | ---: |
| Whole-process sample-weighted allocation estimate | 13.858 GB | 13.966 GB |
| Inclusive `ObjectNode.deepCopy` stack share | 6.390% | 5.826% |
| Inclusive `invokeToolAttempt` stack share | 40.003% | 39.874% |

The `ObjectNode.deepCopy` share fell by 0.564 percentage points (about 8.8% relative). Whole-process sample-weighted allocation was about 0.8% higher in the optimized recording; these are sampled totals that include background activity, not exact per-request allocation. Stack shares overlap and must not be added. The profile supports a reduction in the targeted copy stack, but the workload's small arguments make the impact modest and the samples do not prove an overall allocation-rate reduction.

## Interpretation and limits

For `call`, the optimized run had 1.3% lower QPS, 1.3% higher client mean, 4.0% higher client P99, and 1.3% higher gateway-local mean. Average gateway CPU was nearly unchanged. Sampled `memory.current` mean fell 6.2%, and anonymous mean fell 11.3%. The `list` path does not exercise the changed federated Tool parameter path; it also drifted in the same direction for client latency and QPS. The figures are single sequential observations, not statistically established effects of the change.

The gateway still hit its 2-CPU CFS quota in both runs: `call` throttling was observed in 7.24% of baseline periods and 8.09% of optimized periods; `list` was 11.16% and 13.12%. Average CPU below two cores does not rule out short bursts that exhaust a quota period. This benchmark therefore does not show that CPU throttling was removed.

The result supports fewer redundant copies at the validated-to-send boundary while preserving plugin isolation, schema validation and pre-dispatch authorization checks, but it does not show a measurable throughput or latency gain for this small-argument scenario. Larger nested inputs may change the allocation effect and were not part of this same-condition run. H2 omits database network and disk costs. Human-delegated API Token snapshot authentication has a pre-existing discrepancy with the repository requirement for per-request JDBC revalidation; this change does not address it.

## Local benchmark artifacts

This directory's README and `analyze-args.py` are kept in Git. Per-run JSON, metrics, cgroup and memory samples, profiler summaries, folded allocation stacks, HTML flamegraphs and cluster-specific fixtures are retained in the working copy but excluded by `.gitignore`. Raw JFR recordings remain in a mode-0600 temporary directory outside the repository. The analysis script recomputes the result table when the ignored capture files are present.
