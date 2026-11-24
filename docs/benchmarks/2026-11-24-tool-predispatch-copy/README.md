# Federated Tool pre-dispatch snapshot comparison — k3s

This is a sequential closed-loop diagnostic comparison, not release or capacity acceptance. Both versions use the same 2 CPU / 2 GiB gateway Pod specification on the same shared k3s node, a real Spring AI MCP upstream on a second node, and a four-worker JDK HTTP/1.1 client on a third. Both gateway Pods start fresh and receive only one candidate JAR. The gateway uses GraalVM CE 25.4.4.1.1, G1, `-XX:ActiveProcessorCount=2 -XX:MaxRAMPercentage=70`, Netty NIO and in-memory H2. The fixture uses a human-delegated API token. Each candidate performs 15,000 successful checked `tools/list` and 15,000 `tools/call` requests before the formal measurements; the driver performs another 128 per worker before each measurement barrier. Each method then runs 500,000 measured requests. The earlier allocation-profile Pod is deleted before the baseline performance Pod is started; no allocation sampler runs during the formal performance comparisons.

Baseline is the previous Tool access-projection change, built on commit `2cd1a9d` with production patch SHA-256 `13d6103f7273ef99118a3abf0ddbe10fc5044bf5093682ad448d706725f19213` and candidate JAR SHA-256 `c6cdf0156b858e2065485e74bab318797d69b7538b7bc54649e8bf925cc6b0d7`. The next candidate applies the additional pre-dispatch comparison change; its production patch SHA-256 is `a800aa4f724c1019908d9926cc1e0988bbd0200d3313668608d3b9a5f6fc3dbf`, and its JAR SHA-256 is `739a90a6ef361a10d95b22d2c0469439826a0c01612a895aa5ac10f9b44d742c`. The duplicate patch file is local-only and excluded from Git; the source change is included in repository history. The Maven JDK 25 builds reused existing frontend build output and skipped frontend npm; they are not exact-candidate release builds. The JARs and test credentials are not included.

The allocation samples use async-profiler 4.6 (`-e alloc -i 524288`) in separate fresh gateway Pods. Each profiler run follows 15,000 checked warmups per method and captures 100,000 successful `tools/call` requests with four workers, after an additional 128 per-worker barrier warmup. Whole-process sample-weighted allocation sizes include background work and overlapping stacks; they are estimates, not exact bytes per request. The profiles are independent sequential samples and their proportions are not additive. Raw JFR may contain runtime metadata and is kept in a mode-0600 temporary directory, outside this report. The flamegraphs and folded stacks contain stack names, not request parameters.

## Allocation profiles

Both profiles recorded 100,000 successful calls and exactly 100,000 upstream `immediate` invocations, with zero driver errors. The allocation recording reported 28,407 samples before the additional optimization and 26,166 afterward. `jfrconv --alloc --total` produced approximately 14.89 GB and 13.72 GB of sample-weighted whole-process allocation respectively; the numbers are estimates and include background activity.

| Stack present in sample | Before | After |
| --- | ---: | ---: |
| `Snapshot.getTool` | 6.98% | 0 observed |
| `Snapshot.copy` | 8.87% | 1.67% |
| `requireCurrentFederatedToolSnapshot` | 10.54% | 2.01% |
| `ObjectNode.deepCopy` | 12.73% | 6.88% |

These are inclusive stack-presence shares of each recording's sample-weighted bytes, and rows overlap. An unobserved stack is not proof of zero allocations in all workloads. Sampling intervals, whole-process background work, JVM warmup and shared-node variation limit direct size comparisons; the samples support the target path change but do not establish exact allocation savings. Recompute with `python3 analyze-allocation.py` when the local capture files are available. The HTML flamegraphs, folded stacks, and raw profiler recordings are local-only artifacts excluded from Git.

## Performance results

Each row completed 500,000 requests with zero driver errors. The HTTP/1.1 local and full request metrics each counted 500,000 requests per row. Upstream `immediate` invocation counters increased by exactly 500,000 in each `call` measurement and zero during `list`.

| Method | Version | Gateway local mean | Client mean / P99 | QPS | Gateway CPU | `memory.current` mean / sampled max | Anonymous mean / sampled max |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| list | baseline | 0.353 ms | 0.953 / 3.330 ms | 4,197.3 | 1.489 cores | 427.2 / 456.1 MiB | 255.2 / 269.8 MiB |
| list | optimized | 0.349 ms | 0.949 / 3.512 ms | 4,212.7 | 1.488 cores | 424.6 / 462.4 MiB | 251.6 / 262.5 MiB |
| call | baseline | 0.492 ms | 1.932 / 5.131 ms | 2,069.9 | 1.531 cores | 532.7 / 589.7 MiB | 275.4 / 293.9 MiB |
| call | optimized | 0.479 ms | 1.941 / 5.558 ms | 2,059.9 | 1.500 cores | 508.2 / 552.1 MiB | 250.8 / 271.1 MiB |

For `call`, local mean fell about 2.6% and average cgroup CPU fell about 2.1%, while QPS fell about 0.5% and client P99 rose about 8.3%. Average anonymous memory fell about 8.9%. These differences are observations from single sequential runs, not statistically established effects of the change. The `list` path does not exercise the changed pre-dispatch Tool check. Throttled CFS periods were 15.6% / 10.8% for baseline / optimized `list` and 8.3% / 8.0% for `call`. Mean file-cache samples were 168.2 / 169.2 MiB for `list` and 253.4 / 253.5 MiB for `call`.

## Interpretation

Gateway local RT is the HTTP/1.1 `request_local` Prometheus sum delta divided by its count delta; measured upstream wait is excluded, and this value is not CPU time. Client RT includes the network and upstream. Driver P99 is calculated from all successful samples in memory, but raw per-request latency samples were not retained. CPU is gateway cgroup CPU usage divided by the wall interval between cgroup snapshots, which extends slightly beyond the client interval. CFS throttling is the percentage of observed periods with throttling. Memory is sampled approximately every five seconds; `memory.current` includes file cache, and cgroup `anon` includes anonymous native and JVM memory, not only the Java heap. Sampled maxima are not instantaneous peaks.

The two versions were measured once, sequentially, on shared nodes. Fifteen thousand warmups do not prove JIT stabilization, and changes in node activity, compilation and throttling limit causal conclusions. H2 excludes database-network and disk latency. Human-delegated API Token snapshot authentication has a pre-existing discrepancy with the repository's requirement for per-request JDBC revalidation; this optimization does not resolve it. The fixture scripts contain run-specific addresses, namespaces and temporary paths and need adaptation before reuse.

The report and analysis scripts are kept in Git. The per-run JSON summaries, metric snapshots, upstream counters, cgroup and memory samples, Pod addresses, fixture scripts, client source, flamegraphs, folded stacks and candidate patches remain local-only and are excluded by `.gitignore`; those files are the inputs to `python3 analyze-next.py` and `python3 analyze-allocation.py` in the original working copy. Tool inputs, API credentials, candidate JARs and raw JFR are not stored here.
