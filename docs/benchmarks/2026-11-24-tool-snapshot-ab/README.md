# Tool snapshot access projection — k3s A/B

This is a sequential closed-loop diagnostic comparison, not a capacity test or release acceptance. The baseline and optimized gateway each ran in a newly created Pod on the same k3s node, with the same 2 CPU / 2 GiB limits, GraalVM CE 25.4.4.1.1, G1, `-XX:ActiveProcessorCount=2 -XX:MaxRAMPercentage=70`, Netty NIO, HTTP/1.1 and an in-memory H2 database. The same real Spring AI upstream ran on a second node (2 CPU / 2 GiB); a JDK HTTP/1.1 client ran on the third node (4 CPU / 1 GiB). The driver used four closed-loop workers and a human-delegated API token. Each version received 15,000 checked `tools/list` and 15,000 checked `tools/call` warmups, followed by 500,000 measured requests per method. Each driver also performed 128 additional per-worker requests before its measurement barrier. The gateway process was restarted between versions.

The candidate JARs were built with GraalVM JDK 25 from baseline commit `2cd1a9d` (tree `26920e12854aacc3a691fba45bd053b32e5c8fbe`) and that tree plus the production change measured here. The duplicate patch file is kept local and excluded from Git; the source change is included in the repository history. The Maven builds reused existing built frontend assets and skipped frontend npm execution; this is not an exact-candidate release build. Baseline JAR SHA-256: `b87f3475cd891c2b6ca4a4dc7bcdd2816d1dd56a10b2e82066f1b1b8d440c5d9`; optimized JAR SHA-256: `c6cdf0156b858e2065485e74bab318797d69b7538b7bc54649e8bf925cc6b0d7`. The production patch SHA-256 is `13d6103f7273ef99118a3abf0ddbe10fc5044bf5093682ad448d706725f19213`. Test-only edits made after the optimized JAR build did not change production sources.

Each gateway Pod received only its own single JAR copy. An initial same-Pod trial was discarded because extra JAR copies contaminated the second run's cgroup file-cache memory. The accepted measurements use separate Pods and report anonymous and file-cache memory independently.

## Results

Every measured row completed 500,000 requests with zero driver errors. `request_local`, `business_local`, and full `request` counters each increased by exactly 500,000 in every interval; upstream `immediate` calls increased by exactly 500,000 in each call interval and zero in each list interval.

| Method | Version | Gateway local mean | Client mean | Client P99 | QPS | Gateway CPU | `memory.current` mean / sampled max | Anonymous mean / sampled max |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| list | baseline | 0.342 ms | 0.952 ms | 3.365 ms | 4,198.6 | 1.498 cores | 423.9 / 457.8 MiB | 252.2 / 262.6 MiB |
| list | optimized | 0.350 ms | 1.000 ms | 3.851 ms | 3,997.3 | 1.409 cores | 427.2 / 467.6 MiB | 254.8 / 263.2 MiB |
| call | baseline | 0.481 ms | 1.927 ms | 5.390 ms | 2,074.8 | 1.562 cores | 528.3 / 584.6 MiB | 270.7 / 296.1 MiB |
| call | optimized | 0.479 ms | 1.909 ms | 4.866 ms | 2,095.2 | 1.557 cores | 522.2 / 567.2 MiB | 265.2 / 278.3 MiB |

Call gateway local mean decreased by approximately 0.4% and QPS increased by approximately 1.0%; client P99 decreased approximately 9.7%. List QPS decreased approximately 4.8% and client P99 increased approximately 14.4%. The list path does not use the optimized matching-count loop. These single-run differences cannot isolate the effect of the change; in particular, they do not establish a statistically reliable latency improvement or an allocation-rate reduction. This run did not collect an allocation profile.

Mean file-cache memory was 168.1 / 168.8 MiB for baseline / optimized list and 253.7 / 253.0 MiB for baseline / optimized call. Throttled-period percentages were 12.6% / 11.6% for list and 9.9% / 8.0% for call. Memory sample counts were 23 / 24 for list and 48 / 47 for call. See the JSON and `analyze.py` output for additional values and unrounded results.

## Interpretation

Gateway local RT is the difference in HTTP/1.1 `request_local` Prometheus sum divided by the corresponding count over each measurement interval. It excludes measured upstream wait and is not CPU time. Client RT is end-to-end and includes network and, for calls, upstream service time. The Java driver validates response status, JSON-RPC envelope and ID, and a successful `immediate` Tool response. It calculates percentiles from the complete successful request sample in memory; individual latency samples were not retained, so those percentiles cannot be independently recomputed from these files.

CPU is the gateway cgroup `usage_usec` delta divided by wall time between cgroup snapshots; the snapshots slightly extend beyond the client's measured interval. The throttling value is the percentage of observed CFS periods with throttling, not the percentage of CPU time lost. Memory values are approximately five-second cgroup samples inside the client interval: `memory.current` includes file cache; `anon` is cgroup anonymous memory, not Java heap alone. Reported maxima are sampled, not instantaneous peaks. The memory sampler executes inside the gateway container and contributes a small amount of work.

The two versions were measured once, sequentially, on shared nodes. Node load, throttling and JVM compilation can vary; 15,000 warmups per method do not prove JIT compilation has stabilized. The results do not establish causation or a deployment-wide capacity bound. H2 omits real database-network and disk latency. The existing snapshot authentication path uses age-bounded authorization data for human-delegated API tokens, whereas repository instructions require JDBC revalidation on every request; that pre-existing contract discrepancy also applies to these measurements. It is not resolved by this optimization.

The report and `analyze.py` are kept in Git. The per-run JSON summaries, metric snapshots, upstream counters, cgroup samples, Pod addresses, fixture scripts, client source and candidate patch are local-only benchmark artifacts and are excluded by `.gitignore`; they are the inputs to `python3 analyze.py` in the original working copy. Credentials and candidate JARs are not included.
