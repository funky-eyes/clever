# Clever MCP benchmark report

English | [简体中文](README.zh-CN.md) | [日本語](README.ja-JP.md) | [한국어](README.ko-KR.md)

<a id="mcp-http1-b1-2026-12-30"></a>

## Clever MCP on HTTP/1.1 · B1 (2026-12-30)

B1 was the first optimized run. Both methods completed 500,000 requests with zero errors. The two optimized runs together reached 4,849.8 QPS for list and 1,997.8 QPS for call.

| B1 method | QPS | Client mean / P99 / P99.9 (ms) | Gateway mean / P99 / P99.9 (ms) | Mean upstream RTT (ms) | Upstream calls |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 4,911.9 | 0.812 / 2.435 / 7.198 | 0.376 / 1.290 / 4.635 | 0.000 | 0 |
| `tools/call` | 1,995.0 | 2.004 / 5.040 / 11.018 | 0.547 / 1.244 / 3.680 | 0.966 | 500,000 |

Gateway time runs from decoded request headers to response write completion. We subtracted each request’s upstream wait before computing percentiles. The client measured the whole round trip. Spring AI recorded 500,000 HTTP dispatches and 500,000 executions of `immediate` during call. The four-tool list required no upstream dispatch.

| B1 method | Mean JVM cores | Mean / peak RSS (MiB) | G1 pauses | Total / max pause (ms) | CFS throttled periods |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 1.539 | 321.8 / 338.1 | 441 | 711.53 / 21.08 | 0.098% |
| `tools/call` | 1.345 | 320.1 / 344.7 | 1,105 | 2,009.53 / 29.48 | 0.000% |

### ABBA crossover · pooled by version

A is the baseline and B includes the request-path optimizations.

| Pooled runs | QPS | Mean JVM cores | Mean RSS (MiB) | G1 pause total (ms) | Gateway P99 / P99.9 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| A · `tools/list` | 4,465.1 | 1.621 | 347.1 | 1,881.2 | 1.445 / 5.526 |
| B · `tools/list` | 4,849.8 | 1.555 | 320.9 | 1,440.3 | 1.383 / 4.668 |
| A · `tools/call` | 1,886.6 | 1.375 | 350.7 | 3,555.4 | 1.386 / 3.683 |
| B · `tools/call` | 1,997.8 | 1.339 | 326.6 | 3,696.5 | 1.215 / 3.513 |

We ran A1 → B1 → B2 → A2, with a fresh gateway and load generator for each run. Each version completed 1,000,000 requests per method with zero errors. We divided total successes by total measured seconds and calculated percentiles from pooled samples. Throughput rose 8.62% for list and 5.89% for call. Total call pause time rose 3.97%, including a 29.48 ms G1 remark pause in B1.

<details>
<summary>Measurement conditions and artifact hashes</summary>

The three k3s nodes ran GraalVM JDK 25. The gateway used CPUs 0–1, a 2 CPU / 4 GiB limit, G1, `-Xmx1300m`, no explicit `-Xms`, H2, `memory` authorization and a delegated API token. The load generator used CPUs 1–3 (4 CPU / 1 GiB limit). Spring AI used CPUs 2–3 (2 CPU / 2 GiB limit). CPU figures cover the JVM process and RSS is its sampled resident memory.

The Apache HttpClient 5.6.5 driver used four closed-loop workers. We warmed each method with 15,000 requests, fetched authenticated `/metrics` eight times, then waited five seconds. An extra 120,000 list and 75,000 call requests preceded their respective timed windows. B1 ran at 07:06–07:13 UTC.

Both test JARs used the same timing instrumentation and a separately controlled driver. The commits identify the production code. Only tests changed after measurement. The [November comparison](#java-comparison-500k) used a different client and warmup. AISIX and Context Forge were not rerun. These measurements describe this workload only.

[A · c76a64844](https://github.com/funky-eyes/clever/commit/c76a64844d1270a5cd43883f0459b83d0b94f1db) → [B · 9f3275872](https://github.com/funky-eyes/clever/commit/9f3275872175794c103b73ab5ff1dca51fc32474)

| Artifact | SHA-256 |
| --- | ---: |
| A · Gateway JAR | `2a55f730c56a99f287a0c41da021b84890cb6324c36cff5127a47047a94e4041` |
| B · Gateway JAR | `1733227ce39f87a045ebbc5ddfe0e5092ddd87290c99101af59fbbee743efb34` |
| clever-benchmark.jar | `41360d3b6a904ff350f81cd17933b7c5696feb9c2f943c3ec55ced5a4f2e97c4` |
| BenchmarkMain.class | `1030deb1a72feabd86e64c0c605b04e11788dbc2eae8b32a1741ddbd79ff486f` |
| Spring AI JAR | `662d14fad7bcd9f5fc63047b5241dee937f8c7564d46d9df458a127d50de9b07` |

</details>

<a id="java-comparison-500k"></a>

## MCP gateway comparison with the Java benchmark

The Reactor Netty 1.3.7 Java benchmark used HTTP/1.1 and four closed-loop workers. Clever and AISIX ran 500,000 requests per method. Each cell warmed up list and call with 15,000 requests each, then waited five seconds. All three exposed four corresponding tools from one Spring AI upstream.

Context Forge's throughput in this setup was too low for the 500,000-request windows. The shortened measurements used 50,000 list requests (43.49 QPS) and 10,000 call requests (33.72 QPS).

![MCP gateway comparison with the Java benchmark](../images/benchmarks/mcp-java-comparison-500k.png)

2026-11-29 18:48:59 – 20:13:59 · Context Forge call 2026-11-29 20:56:07 – 21:01:04 (UTC+8)

| Product / version | Method | Successful / error | QPS | Mean RT / P99 / P99.9 | Mean CPU (cores) | Mean / peak memory | CFS throttling | Upstream calls |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Clever 87adbaeb | `tools/list` | 500,000 / 0 | 5,124.5 | 0.776 / 1.720 / 7.495 ms | 1.513 | 1,615 / 1,653 MiB | 6.392% | 0 |
| Clever 87adbaeb | `tools/call` | 500,000 / 0 | 1,973.2 | 2.024 / 7.541 / 15.375 ms | 1.427 | 1,711 / 1,766 MiB | 3.781% | 500,000 |
| AISIX 1.11.0 | `tools/list` | 500,000 / 0 | 1,337.2 | 2.990 / 9.290 / 18.309 ms | 0.705 | 52.0 / 52.3 MiB | 0.000% | 0 |
| AISIX 1.11.0 | `tools/call` | 500,000 / 0 | 1,480.0 | 2.580 / 7.501 / 14.717 ms | 0.865 | 52.9 / 53.3 MiB | 0.000% | 500,000 |
| IBM Context Forge v1.1.1 | `tools/list` | 49,998 / 2 | 43.5 | 91.947 / 421.880 / 542.067 ms | 1.071 | 815 / 964 MiB | 4.044% | 0 |
| IBM Context Forge v1.1.1 | `tools/call` | 10,000 / 0 | 33.7 | 99.971 / 516.938 / 713.965 ms | 1.262 | 807 / 809 MiB | 0.068% | 10,000 |

In this batch, Clever reached 3.83× AISIX list throughput and 1.33× AISIX call throughput. AISIX used less container memory and had slightly lower call P99 and P99.9. Compared with the previous Clever HTTP/1.1 Java run, list QPS was 3.3% higher and call QPS was 5.9% lower.

The original 500,000-request list run was stopped for low throughput. Its 50,000-request replacement returned 49,998 valid responses and two transport SocketException errors. The 10,000-request call follow-up ran in a fresh namespace with the same Context Forge image, resource limits, node placement, benchmark binary, and Spring AI upstream JAR.

<a id="java-comparison-topology"></a>

### Comparison topology and Pod configuration

The comparison ran on k3s `v1.35.5+k3s1` across three shared amd64 nodes. Each reported 4 vCPUs and about 7.5 GiB of memory to Kubernetes. Node A ran Rocky Linux 9.4 and reported a Xeon E5-2630 v4 at 2.20 GHz. Node B ran Rocky Linux 9.4 and reported a Xeon E5-2630 v3 at 2.40 GHz. Node C ran Rocky Linux 9.6 and reported a Xeon Silver 4114 at 2.20 GHz. Node specs are from the inventory checked after the runs. The table gives the Pod requests and limits from the test configuration.

The Java client on Node A sent HTTP/1.1 requests to each product's ClusterIP. Clever and AISIX exposed `/mcp`. Context Forge used `/servers/<id>/mcp`. The Gateways took turns on Node B. For the measured `tools/call`, Clever used plain HTTP directly to the upstream Pod. AISIX and Context Forge used plain HTTP through the upstream ClusterIP. Both paths reached the Spring AI MCP endpoint `:18081/mcp` on Node C. The formal `tools/list` windows generated zero upstream tool invocations.

| Role | Node | CPU / memory request | CPU / memory limit |
| --- | --- | --- | --- |
| Java load generator | A | 0 CPU / 256 MiB | 4 CPU / 1 GiB |
| Clever | B | 100m CPU / 384 MiB | 2 CPU / 4 GiB |
| AISIX | B | 0 CPU / 256 MiB | 2 CPU / 4 GiB |
| Context Forge | B | 0 CPU / 256 MiB | 2 CPU / 4 GiB |
| Spring AI upstream | C | 100m CPU / 384 MiB | 2 CPU / 2 GiB |

The load generator ran the Reactor Netty 1.3.7 benchmark on GraalVM JDK 25. Clever and the upstream used GraalVM JDK 25 with ZGC and `-Xms1300m -Xmx1300m`. The upstream was the Spring AI 2.1.0 WebMVC benchmark server serving the immediate-response tool.

Clever used a delegated bearer token and in-memory H2. AISIX used its API key and standalone resources. Context Forge used a benchmark admin JWT, a federated virtual server, SQLite, two Gunicorn workers, and a route rate-limit override confined to the temporary deployment. Authentication, catalog encoding, and persistence remain product-specific.

All three used the same benchmark response validation and latency calculation. A small adapter passed the Context Forge virtual-server path and longer deadline into the existing benchmark entry point. Transport, warmup, sample storage, and result checks were unchanged.

Memory uses the same cAdvisor container cgroup-usage series for all products, including file-backed charges. CPU and CFS counter deltas are interpolated at the Java measurement boundaries. Shared-node background load can affect the results.

| Product / version | Artifact identity |
| --- | --- |
| Clever 87adbaeb | `e2d657327c9093fd44c046a3a9f55e0594a6f38f668a698d6f9dd5d72fefcda2` |
| AISIX 1.11.0 | `ghcr.io/api7/aisix@sha256:d9afc83cfac6f743380ac0af1cc009907a6c6d234a1c9505367af1145834f449` |
| IBM Context Forge v1.1.1 | `sha256:a7bff954435f9da504475ccd35cfba3a490f1a4c07f9d15169626ef010d52743` |

Spring AI JAR SHA-256 `b16f84d080989ad4fbbaf45e7e164b7939a260867ca362bdad253b080d696e21`

<a id="clever-zgc-xms-ab"></a>

### Clever ZGC retest with only an explicit maximum heap

The retest ran 2026-11-29 21:45:57 to 2026-11-29 22:05:02 (UTC+8). Each cell used a fresh Clever Gateway Pod on Node B. The same Java load-generator Pod on Node A sent HTTP/1.1 through the Gateway ClusterIP. Call requests reached the same Spring AI Pod on Node C directly. The Clever `87adbaeb` JAR, upstream JAR, benchmark archive, GraalVM CE 25.4.4.1.1, ZGC, 2 CPU / 4 GiB Gateway limit, and in-memory H2 configuration matched the earlier comparison. The load generator used four closed-loop workers, 15,000 successful warmups for each method and a five-second settle before each 500,000-request measured window. The run order was fixed-list, automatic-list, automatic-call, fixed-call.

Both configurations used `-Xmx1300m`. The fixed-heap cells also set `-Xms1300m`. With `-Xms` omitted, the JVM reported an initial heap of 64 MiB and a minimum heap of 8 MiB. ZGC can uncommit unused heap down to its minimum. The JVM reported `ZUncommit=false` with the fixed heap and `ZUncommit=true` with `-Xms` omitted. Committed Java heap measures JVM capacity and container cgroup usage includes all charged memory. ZGC reported a 300-second uncommit delay with the initial-size flag omitted. These measurements cover load windows. [Oracle JDK 25 ZGC guide](https://docs.oracle.com/javase/jp/25/gctuning/z-garbage-collector.html)

| Gateway JVM | Method | Success / error | QPS | Mean RT / P99 / P99.9 | Mean CPU (cores) | Container mean / peak | CFS throttling | Heap committed mean / peak | Heap used mean / peak |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `-Xms1300m -Xmx1300m` | `tools/list` | 500,000 / 0 | 4,919.4 | 0.804 / 2.296 / 11.640 ms | 1.566 | 1,622 / 1,658 MiB | 12.403% | 1,300 / 1,300 MiB | 636 / 1,168 MiB |
| `-Xmx1300m` | `tools/list` | 500,000 / 0 | 4,674.9 | 0.845 / 3.542 / 10.739 ms | 1.449 | 1,543 / 1,585 MiB | 5.744% | 1,217 / 1,220 MiB | 557 / 1,202 MiB |
| `-Xms1300m -Xmx1300m` | `tools/call` | 500,000 / 0 | 1,722.5 | 2.314 / 13.049 / 23.058 ms | 1.336 | 1,626 / 1,679 MiB | 5.966% | 1,300 / 1,300 MiB | 533 / 1,140 MiB |
| `-Xmx1300m` | `tools/call` | 500,000 / 0 | 1,578.2 | 2.521 / 12.558 / 22.149 ms | 1.225 | 1,538 / 1,585 MiB | 4.324% | 1,216 / 1,216 MiB | 565 / 1,140 MiB |

With no explicit `-Xms`, mean container memory fell by 4.9% for list and 5.4% for call relative to the fixed heap. Throughput was 5.0% lower for list and 8.4% lower for call in these windows.

Container memory uses the same cAdvisor usage series as the original comparison. Heap gauges use the Gateway's Prometheus metrics. Each method and configuration ran in one formal window on shared nodes. For fixed-heap call, cAdvisor counters cover the window through approximately three seconds before it ended. With no explicit `-Xms`, the mean committed heap still reached 93.6% of the maximum for list and 93.5% for call. The AISIX figures come from the earlier comparison.

<a id="clever-g1-zgc-xmx"></a>

### Clever G1 and ZGC retest with only an explicit maximum heap

The measurement windows ran 2026-11-29 22:17:05 to 2026-11-29 22:34:10 (UTC+8). Clever `87adbaeb`, the same artifacts, nodes, direct upstream Pod path, HTTP/1.1 Gateway ClusterIP, GraalVM CE 25.4.4.1.1, and 2 CPU / 4 GiB Gateway limit were reused. Each window started a fresh Gateway JVM, warmed up both MCP methods with 15,000 successful requests each, and waited five seconds before 500,000 measured requests. Run order was G1 list, ZGC list, ZGC call, G1 call.

The Gateway used `-XX:+UseG1GC -Xmx1300m` or `-XX:+UseZGC -Xmx1300m`. JVM flags showed initial/minimum heaps of 64/8 MiB for G1 and 64/8 MiB for ZGC. G1's pause-time target was 200 ms. G1 can resize committed heap during GC, so the results below describe the heap under load. [Oracle JDK 25 G1 guide](https://docs.oracle.com/en/java/javase/25/gctuning/garbage-first-g1-garbage-collector1.html)

| Collector | Method | Success / error | QPS | Mean RT / P99 / P99.9 | Mean CPU (cores) | Container mean / peak | CFS throttling | Heap committed mean / peak | Heap used mean / peak |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| G1 | `tools/list` | 500,000 / 0 | 4,998.5 | 0.797 / 2.251 / 7.724 ms | 1.469 | 400 / 445 MiB | 6.682% | 108 / 112 MiB | 53 / 88 MiB |
| ZGC | `tools/list` | 500,000 / 0 | 4,469.1 | 0.879 / 4.078 / 10.781 ms | 1.354 | 1,545 / 1,579 MiB | 6.627% | 1,219 / 1,220 MiB | 649 / 1,196 MiB |
| G1 | `tools/call` | 500,000 / 0 | 2,177.9 | 1.833 / 4.744 / 22.825 ms | 1.597 | 415 / 452 MiB | 13.844% | 118 / 118 MiB | 72 / 103 MiB |
| ZGC | `tools/call` | 500,000 / 0 | 2,141.8 | 1.865 / 4.710 / 24.802 ms | 1.619 | 1,543 / 1,579 MiB | 13.532% | 1,217 / 1,218 MiB | 608 / 1,214 MiB |

Relative to ZGC, G1's mean container memory changed by -74.1% for list and -73.1% for call. Throughput changed by +11.8% and +1.7%, respectively.

The table uses the previous cAdvisor cgroup memory and Gateway Prometheus heap metrics. Each collector and method ran once on shared nodes. Upstream counters confirmed 500,000 formal calls per collector.

### Earlier Clever Java run, 500,000 per method and protocol

Earlier figures come from the 2026-11-29 three-protocol run before the final merge. They provide the requested Clever reference. The same-batch comparison above uses HTTP/1.1 and includes a new Clever run on the merged tree.

This run kept the same node roles as the comparison. The client on A requested 0 CPU / 256 MiB with a 4 CPU / 1 GiB limit. The Gateway on B requested 100m CPU / 512 MiB with a 2 CPU / 4 GiB limit. The upstream on C requested 100m CPU / 512 MiB with a 2 CPU / 2 GiB limit. The client reached `:6011/mcp` through a ClusterIP over TCP for HTTP/1.1 and h2c, and over UDP with certificate verification for HTTP/3. The Gateway registered the upstream Pod's plain HTTP `:18081/mcp` endpoint directly. Clever used in-memory H2, and the Gateway and the Spring AI upstream used GraalVM JDK 25 with ZGC and `-Xms1300m -Xmx1300m`.

This run used a separate upstream JAR with SHA-256 `e3bac3c59c92600d47aa432c5acdcf52a83f31d115743eac71cdf32459f7cf8b`.

| HTTP | Method | Successful / error | QPS | Mean RT / P99 / P99.9 |
| --- | --- | ---: | ---: | ---: |
| HTTP/1.1 | `tools/list` | 500,000 / 0 | 4,962.1 | 0.796 / 1.582 / 7.318 ms |
| HTTP/1.1 | `tools/call` | 500,000 / 0 | 2,097.6 | 1.904 / 6.373 / 16.779 ms |
| HTTP/2 h2c | `tools/list` | 500,000 / 0 | 4,757.2 | 0.838 / 1.627 / 5.286 ms |
| HTTP/2 h2c | `tools/call` | 500,000 / 0 | 2,036.4 | 1.964 / 5.588 / 13.106 ms |
| HTTP/3 TLS | `tools/list` | 500,000 / 0 | 2,564.7 | 1.558 / 2.579 / 6.196 ms |
| HTTP/3 TLS | `tools/call` | 500,000 / 0 | 1,643.9 | 2.432 / 6.166 / 12.746 ms |

[AISIX](https://github.com/api7/aisix) · [Context Forge v1.1.1](https://github.com/IBM/mcp-context-forge/releases/tag/v1.1.1)

<a id="mcp-ha-soak-2026-11-29"></a>

## Clever MCP one-hour HTTP/2 soak (2026-11-29)

At a target of 2,000 requests/s per method, all 14,398,953 submitted requests returned valid responses. The load generator left 1,047 scheduled requests unsent. Both gateways were Ready in all 1,078 status samples, with zero restarts or OOM kills.

![One-minute HTTP/2 throughput, client latency, Gateway CPU, memory, CFS throttling, and readiness curves](../images/benchmarks/mcp-ha-soak-2026-11-29.png)

| Method | Valid / scheduled | QPS | Mean RT | P99 | P99.9 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/list` | 7,199,479 / 7,200,000 | 1,999.855 | 1.428 ms | 8.703 ms | 25.899 ms |
| `tools/call` | 7,199,474 / 7,200,000 | 1,999.854 | 2.865 ms | 15.988 ms | 67.863 ms |

<a id="mcp-ha-soak-topology"></a>

### Soak topology and Pod configuration

The k3s version and Node A/B/C inventory are listed in the [comparison topology](#java-comparison-topology). The Java client on Node C sent HTTP/2 h2c to the Gateway ClusterIP at `:6011/mcp`. The Service routed connections to Gateway Pods on Nodes A and B. Both Gateways used a single PostgreSQL 16 Service on port 5432 for registry and authentication state. For `tools/call`, both Gateways used plain HTTP through the upstream ClusterIP at `:18081/mcp` to the Spring AI Pods on Nodes A and C. The client therefore shared Node C with one upstream and the database.

| Role | Node | CPU / memory request | CPU / memory limit |
| --- | --- | --- | --- |
| Java load generator | C | 100m CPU / 256 MiB | 4 CPU / 1,536 MiB |
| Gateway A | A | 0 CPU / 512 MiB | 2 CPU / 2 GiB |
| Gateway B | B | 100m CPU / 512 MiB | 2 CPU / 2 GiB |
| Spring AI upstream A | A | 0 CPU / 512 MiB | 2 CPU / 2 GiB |
| Spring AI upstream B | C | 100m CPU / 512 MiB | 2 CPU / 2 GiB |
| PostgreSQL 16 | C | 0 CPU / 256 MiB | 1 CPU / 1,536 MiB |

The GraalVM CE 25.4.4.1.1 client used Reactor Netty 1.3.7, `-Xms256m -Xmx768m`, four Netty event-loop threads, and 32 h2c pools. It scheduled 2,000 requests/s per method with a 512-request cap on in-flight requests. Both Clever Gateways (commit `87adbaeb`, started via `bin/clever run`) and both Spring AI 2.1.0 WebMVC upstreams used GraalVM CE 25.4.4.1.1, ZGC and `-Xms1300m -Xmx1300m`. The client warmed each method with 15,000 successful requests at about 1,000 QPS, waited five seconds and passed a one-minute preflight.

The first minute missed 23 arrivals due to generator scheduling delay. In minute 48, another 1,024 were unsent when inflight requests reached the cap of 512. Gateway A averaged 21.75 ms for the HTTP/2 request phase over the affected 15-second sample interval, compared with 1.68 ms on Gateway B. The cgroup samples showed little CPU throttling during the interval. Both methods returned to 2,000 QPS in the following minute. The upstream counted exactly 7,199,474 measured calls.

| Pod | Mean CPU (cores) | Mean / peak memory | CFS throttling |
| --- | ---: | ---: | ---: |
| gateway-a | 1.159 | 1,522 / 1,561 MiB | 0.512% |
| gateway-b | 1.126 | 1,870 / 2,048 MiB | 0.474% |
| upstream-a | 0.330 | 1,473 / 1,508 MiB | 0.000% |
| upstream-b | 0.366 | 1,479 / 1,516 MiB | 0.003% |
| postgres | 0.025 | 50 / 98 MiB | 0.000% |
| client | 0.878 | 307 / 375 MiB | 0.000% |

Latency pools all successful responses over 60 windows. Memory is cgroup usage including file-backed charges, sampled every five seconds. CFS is the share of scheduler periods that experienced throttling. Gateway B touched 2 GiB with no OOM kills. Its average JVM heap was 588 MiB in the first half and 587 MiB in the second half.
