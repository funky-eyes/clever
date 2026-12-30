# Clever gateway benchmarks

English | [简体中文](README.zh-CN.md) | [日本語](README.ja-JP.md) | [한국어](README.ko-KR.md)

**2026-12-30**　·　[MCP](#mcp-comparison)　·　[LLM](#llm-comparison)　·　[Feature matrix](#llm-features)　·　[B1 and paired runs](#mcp-http1-b1-2026-12-30)　·　[November comparison](#java-comparison-500k)

**MCP**　With four concurrent requests, Clever B1 served **4,911.9 tool lists/s** and **1,995.0 tool calls/s**. Both rates exceeded the November measurements for AISIX and Context Forge.

**LLM**　At 100 RPS, Clever added **22.40 ms** at the client’s P99. BerriAI reported 0.90 ms for LiteLLM Rust and 4.40 ms for Bifrost.

> Only Clever MCP was rerun. The comparison uses November MCP measurements, a separate Clever LLM run from December 30 and public BerriAI data. Environments, enabled features and sampling windows differ.

<a id="mcp-comparison"></a>

## MCP throughput and client latency

Each HTTP/1.1 run kept four requests in flight in a closed loop. `tools/list` returned four tools. `tools/call` invoked an immediate-response Spring AI tool. Clever B1 was the first optimized run on December 30 with Apache HttpClient. The November 29 references used Reactor Netty, a different warm-up and a different network path to the upstream.

![Successful list and call requests per second. Clever B1 reached 4,911.9 and 1,995.0, AISIX 1,337.2 and 1,480.0, Context Forge 43.5 and 33.7.](../images/benchmarks/mcp-throughput-2026-12-30.svg)

| Gateway | Method | OK / errors | Successful QPS | Client P99 / P99.9 (ms) | Mean cores | Mean MiB |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| **Clever B1** | `list` | 500,000 / 0 | **4,911.9** | 2.435 / 7.198 | 1.558 | 1,464.4 |
| AISIX 1.11.0 | `list` | 500,000 / 0 | 1,337.2 | 9.290 / 18.309 | 0.705 | 52.0 |
| IBM Context Forge 1.1.1 | `list` | 49,998 / 2 | 43.5 | 421.880 / 542.067 | 1.071 | 815.0 |
| **Clever B1** | `call` | 500,000 / 0 | **1,995.0** | 5.040 / 11.018 | 1.364 | 1,581.0 |
| AISIX 1.11.0 | `call` | 500,000 / 0 | 1,480.0 | 7.501 / 14.717 | 0.865 | 52.9 |
| IBM Context Forge 1.1.1 | `call` | 10,000 / 0 | 33.7 | 516.938 / 713.965 | 1.262 | 807.0 |

Client timing includes network and upstream waits. CPU and memory cover the container, sampled via cgroup v2 for B1 and cAdvisor for the references. AISIX used less memory and served more calls per core (1,711 vs 1,462 QPS). Context Forge ran shorter samples and recorded two list transport errors.

[MCP CSV](results/2026-12-30/mcp.csv) · [B1 and paired runs](#mcp-http1-b1-2026-12-30) · [November comparison](#java-comparison-500k) · [Test topology](#java-comparison-topology)

<a id="llm-comparison"></a>

## LLM client overhead at 100 RPS

Chat and Messages split the workload roughly evenly. About half the requests streamed. Inputs ranged from 10,000 to 50,000 tokens with a planned 1–5 second upstream delay. The chart includes only runs with 100% success. The table includes every 100 RPS result.

![P50 and P99 overhead for the four runs with 100% success. Clever measured 3.29 and 22.40 ms.](../images/benchmarks/llm-overhead-2026-12-30.svg)

| Gateway | Test configuration | Success | P50 added (ms) | P99 added (ms) | Mean cores | Peak MiB |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| LiteLLM Rust | BerriAI `full` | 100% | 0.40 | 0.90 | 0.260 | 659 |
| Bifrost 2.3.0 | BerriAI `full` | 100% | 1.20 | 4.40 | 0.840 | 5,307 |
| Portkey 1.15.2 | Routing only `none` | 100% | 1.80 | 4.70 | 0.780 | 743 |
| **Clever** | `memory` · async billing | 100% | 3.29 | **22.40** | 0.640 | 2,268 |
| LiteLLM Python | BerriAI `full` | 29.3% | 56,914.80 | 173,336.20 | 3.860 | 16,076 |

Clever ran for 90 seconds on one k3s replica with 4 cores and 2,800 MiB. Each published reference ran for 300 seconds with 4 cores and 16 GiB. Only 29.3% of LiteLLM Python requests succeeded, so its latency is unsuitable for a speedup ratio.

### Why Clever has two P99 values

**Client overhead.** Subtract the planned mock duration from each request. Compute P99 separately for 9,000 requests through Clever and 9,000 direct requests. The difference is **32.16 − 9.76 = 22.40 ms**. Client and network jitter affect this measure.

**Gateway time.** From header decode to the last response write, remove the time overlapping the upstream exchange per request, then take percentiles. This gives **8.829 ms P99** and **32.168 ms P99.9** for Clever. All 24,000 requests including warm-up reconciled. The queue stayed at zero within 1.81 seconds of the final client response.

<a id="llm-features"></a>

### Which features ran?

`full` names BerriAI’s benchmark profile. The implementations differ by gateway. Portkey’s `none` run balanced four deployments with retries and omitted authentication, limits and logging. Clever’s `memory` mode checked access from verified snapshots and reserved quota in-process, then settled charges in background batches.

| Feature | Clever | LiteLLM Rust / Python | Bifrost |
| --- | --- | --- | --- |
| Keys and budgets | 1,000 delegated tokens. Caller, team and member budgets | 1,000 virtual keys. Key, user, team and member budgets | 1,000 virtual keys. Key, team and customer budgets |
| Limits | RPM and TPM per caller, team, member and target. Up to 1,000 concurrent requests per caller | RPM and TPM per budget scope and deployment, dynamic limiting and per-key concurrency | RPM and TPM per key, team, customer and model. No dynamic or per-key concurrency limit |
| Routing | Round robin over 3 targets per model, up to 2 fallbacks. 30 s cooldown after 3 failures | Shuffle across 4 deployments, 2 retries. 30 s cooldown after 3 failures | 4 deployments, 2 retries, no cooldown |
| Accounting and telemetry | Async PostgreSQL writes, `/metrics` and usage exports to an S3-compatible sink | PostgreSQL spend logs, Prometheus and S3 request logs | Own log and budget stores, telemetry plugin and S3 logs |
| Request headers | Sent the Rust test headers. All four mock counters were empty, so matching hook behavior is unverified | Forward, strip, extract spend metadata and add team identity | Filter and log headers without injecting a team header |

RPM and TPM limit requests and tokens per minute. Thresholds exceeded the offered load. Clever had 100 users, 10 teams, 20 model groups and 60 targets. The public runs had 80 deployments. Usage exports and request logs carry different payloads.

[LLM CSV](results/2026-12-30/llm.csv) · [Clever d7d9d02dc](https://github.com/funky-eyes/clever/commit/d7d9d02dc38f37a7e1f0c6fb8a993c4f1418c94b) · [BerriAI sweep.csv](https://github.com/BerriAI/ai-gateway-bench/blob/44365ca99307c2fde47c7ca0aa5e17c1665dcf38/results/better-benchmarks/sweep.csv) · [BerriAI configuration matrix](https://github.com/BerriAI/ai-gateway-bench/blob/44365ca99307c2fde47c7ca0aa5e17c1665dcf38/gateways/full-features/README.md#L29-L49) · [Better Benchmarks](https://docs.litellm.ai/blog/better-benchmarks#general-benchmarks)

---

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

[November 25 comparison](#earlier-comparison) · [AISIX](https://github.com/api7/aisix) · [Context Forge v1.1.1](https://github.com/IBM/mcp-context-forge/releases/tag/v1.1.1)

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

Compared with the November 26 Go-driven soak, list mean RT fell from 1.699 to 1.428 ms and call moved from 2.881 to 2.865 ms. The median of the one-minute call P99.9 values increased from 28.659 to 44.201 ms. The earlier run recorded six invalid MCP responses. Both runs used shared nodes, and driver implementations differed.

## Setup

- k3s: one gateway, one Spring AI MCP upstream, and one load generator on three distinct nodes. The cluster is shared with other workloads.
- Both Java processes use GraalVM CE 25.4.4.1.1. The gateway JAR SHA-256 is `0cf8dfd1d57ede346556674ca23cac9f4ed7a4506f5443309f1d8e134980e40e`; the upstream JAR SHA-256 is `1ec0b5e946462fdd46120f7313fdf9217c19e9bb16050e667b46d703c93f3122`. Source-to-binary provenance for these existing target artifacts is not independently established.
- Gateway and upstream limits: 2 CPU / 2 GiB each. Gateway requests 20m CPU / 512 MiB; upstream requests 100m CPU / 512 MiB. They are Burstable rather than Guaranteed. Results are diagnostic and do not satisfy the separately specified 2 CPU / 2 GiB requests-and-limits isolation contract.
- Gateway storage: in-memory H2; one human-delegated API token. Authorization-path compliance must be assessed separately before presenting this as the required per-request JDBC authorization benchmark.
- `tools/list` exercises the catalog in memory. `immediate` returns immediately with CPU and memory work and no artificial delay; it does not allocate a prescribed memory workload. `sleep_1ms`, `sleep_5ms`, and `sleep_10ms` simulate wait on virtual threads; sleep is a minimum, not an exact delay.
- Driver: four processes, four total concurrent requests, closed loop. The restarted run warms `tools/list` with 15,000 requests and `tools/call` with 15,000 requests before each cell, waits 5 seconds, then measures 500,000 requests. For a sleep cell, the call warmup uses the same sleep Tool; for list it uses `immediate`. Successful request latency excludes errors. All reported measurements completed with zero client errors.
- HTTP/1.1 and HTTP/2 use cleartext; HTTP/3 used certificate-verified TLS. Sampled memory is cgroup `memory.current`; `memory.peak` is a lifetime high-water mark and is not a measured-interval peak. Resource snapshots include short capture overhead around the interval.

The historical formal gate requires all immediate protocol runs, zero errors, sufficient client capacity, no service throttling, and additional evidence for gateway work excluded by `request_local`. This diagnostic run does not establish that gate. Sleep scenarios are included at the user's explicit request.

## Earlier diagnostic: 2,000 warmup requests

This earlier cell used only 2,000 warmup requests and does not follow the requested 15,000-request warmup. It is retained for traceability; the scenario was rerun with the corrected procedure below.

| Protocol | Scenario | Success / errors | Throughput | Client mean / P95 / P99 / P99.9 |
| --- | --- | ---: | ---: | --- |
| HTTP/1.1 cleartext | `tools/list` | 500,000 / 0 | 1,799.729 requests/s | 2.207 / 2.921 / 5.248 / 11.278 ms |

For `tools/list`, the driver ran for 277.820 seconds. Its four processes averaged 2.830 CPU cores in total; client cgroup counters show no additional throttled periods in the broader capture window. Gateway cgroup counters show three throttled periods (9,710 µs of throttled time), so the no-throttling criterion was not met. Gateway `request_local` sum/count deltas are 266.598407445 seconds and 500,005 events, yielding approximately 0.533 ms per event. The five extra events include concurrent metrics scrapes, so this is an approximate diagnostic average rather than an exactly reconciled 500,000-request gate. The interval starts after HTTP header decoding and excludes upstream wait.

Raw observations for this cell are not included in the repository. The warmup was a separate driver run and the measured run opened new connections.

## Restarted run: both methods warmed 15,000 times

| Protocol | Scenario | Success / errors | Throughput | Client mean / P95 / P99 / P99.9 |
| --- | --- | ---: | ---: | --- |
| HTTP/1.1 cleartext | `tools/list` | 500,000 / 0 | 1,803.821 requests/s | 2.206 / 2.972 / 5.416 / 11.612 ms |
| HTTP/1.1 cleartext | `tools/call immediate` | 500,000 / 0 | 1,204.651 requests/s | 3.307 / 4.555 / 7.467 / 13.307 ms |
| HTTP/1.1 cleartext | `tools/call sleep_1ms` | 500,000 / 0 | 898.161 requests/s | 4.442 / 5.383 / 7.771 / 12.616 ms |
| HTTP/1.1 cleartext | `tools/call sleep_5ms` | 500,000 / 0 | 459.095 requests/s | 8.704 / 9.778 / 12.762 / 17.915 ms |
| HTTP/1.1 cleartext | `tools/call sleep_10ms` | 500,000 / 0 | 288.748 requests/s | 13.844 / 14.967 / 18.130 / 23.394 ms |
| HTTP/2 cleartext | `tools/list` | 500,000 / 0 | 2,542.763 requests/s | 1.549 / 2.050 / 4.412 / 10.308 ms |
| HTTP/2 cleartext | `tools/call immediate` | 500,000 / 0 | 1,456.937 requests/s | 2.734 / 3.695 / 6.424 / 12.260 ms |
| HTTP/2 cleartext | `tools/call sleep_1ms` | 500,000 / 0 | 993.184 requests/s | 4.017 / 5.002 / 8.329 / 14.707 ms |
| HTTP/2 cleartext | `tools/call sleep_5ms` | 500,000 / 0 | 487.810 requests/s | 8.192 / 9.151 / 12.354 / 18.022 ms |
| HTTP/2 cleartext | `tools/call sleep_10ms` | 500,000 / 0 | 300.003 requests/s | 13.325 / 14.308 / 17.338 / 22.362 ms |

The measured runs reconnected after the separate warmups. Each `tools/call` measurement increased the matching upstream Tool counter by exactly 500,000. `request_local` excludes that request's upstream wait and begins after header decoding. The HTTP/1.1 averages include one additional metrics-scrape event per cell. Tool-body timing excludes upstream protocol processing and network.

| Protocol | Scenario | Gateway `request_local` mean | Upstream Tool-body mean |
| --- | --- | ---: | ---: |
| HTTP/1.1 | list / immediate | 0.525 / 0.718 ms | — / 0.000149 ms |
| HTTP/1.1 | sleep 1 / 5 / 10 ms | 0.719 / 0.767 / 0.803 ms | 1.154 / 5.178 / 10.188 ms |
| HTTP/2 | list / immediate | 0.362 / 0.570 ms | — / 0.000162 ms |
| HTTP/2 | sleep 1 / 5 / 10 ms | 0.596 / 0.638 / 0.683 ms | 1.157 / 5.181 / 10.194 ms |

In the broader capture windows, the HTTP/1.1 immediate gateway had one throttled period; HTTP/2 list and immediate had 41 and nine gateway throttled periods respectively, and HTTP/2 sleep 10 ms had one client throttled period. The other HTTP/1.1 and HTTP/2 measured cells recorded no additional throttling on gateway, upstream or client. HTTP/2 used h2c prior knowledge with a separate connection per worker; this is not a multiplexing benchmark.

## HTTP/3 setup and first warmup attempt

On 2026-11-26 the gateway JVM was restarted with HTTP/3 enabled on UDP 6011 and certificate-verified TLS. The same gateway JAR and GraalVM image were used, but the in-memory H2 database, bootstrap credentials and API token were recreated. The JVM restart and authentication state change limit direct comparison with the previous HTTP/1.1 and HTTP/2 runs; HTTP/3 also includes TLS while they use cleartext. A 20-request HTTP/3 connectivity check succeeded.

The first HTTP/3 `tools/list` warmup completed 15,000/15,000 successfully, but its subsequent immediate `tools/call` warmup had one 10-second timeout (14,999 successes, one error). The run stopped before measurement. The reason has not been established. The warmup summaries and logs are not included in the repository; these results are not included in measured statistics. A new, separately identified attempt repeated both 15,000-request warmups before measurement.

| Protocol | Scenario | Success / errors | Throughput | Client mean / P95 / P99 / P99.9 |
| --- | --- | ---: | ---: | --- |
| HTTP/3 TLS | `tools/list` | 500,000 / 0 | 2,198.313 requests/s | 1.812 / 2.582 / 4.443 / 10.309 ms |
| HTTP/3 TLS | `tools/call immediate` | 500,000 / 0 | 1,437.306 requests/s | 2.773 / 4.197 / 7.645 / 13.626 ms |
| HTTP/3 TLS | `tools/call sleep_1ms` | 500,000 / 0 | 1,029.352 requests/s | 3.875 / 4.849 / 7.150 / 12.692 ms |
| HTTP/3 TLS | `tools/call sleep_5ms` | 500,000 / 0 | 484.873 requests/s | 8.243 / 9.356 / 12.225 / 17.717 ms |
| HTTP/3 TLS | `tools/call sleep_10ms` | 500,000 / 0 | 298.103 requests/s | 13.409 / 14.595 / 17.708 / 23.607 ms |

Each measured HTTP/3 cell used successful separate list and call warmups, then waited 5 seconds. The matching upstream Tool counter increased by exactly 500,000 per `tools/call` cell. Gateway `request_local` means for list, immediate, and sleep 1 / 5 / 10 ms were 0.391, 0.625, 0.622, 0.719 and 0.767 ms; the corresponding upstream Tool-body means were 0.000165 ms for immediate and 1.140 / 5.170 / 10.179 ms for the sleep Tools. The Tool-body interval includes the simulated wait but excludes upstream protocol processing and network.

In the broader capture windows, HTTP/3 list had five gateway and one client throttled periods; immediate had 43 gateway throttled periods; sleep 5 ms had one client throttled period. No additional throttling was recorded for the remaining HTTP/3 cells.

At the time of measurement, all 15 measured cells were checked for 500,000 positive per-request samples, zero client errors, and two separate 15,000-success warmups. Raw samples have since been removed from the working tree and cannot be independently recalculated from this report. A successful retry does not explain the first HTTP/3 warmup timeout.

## Resources

CPU uses `usage_usec` deltas divided by elapsed wall time between timestamped cgroup captures, which include short capture overhead. Memory is the arithmetic mean and maximum of approximately 10-second cgroup `memory.current` samples inside the client measurement window; it includes file cache and is not process RSS or a precise instantaneous peak. Client cgroup CPU includes all activity in the load Pod. These are single runs, with 4 closed-loop workers; they do not establish capacity or fixed-arrival-rate behavior.

| Protocol | Scenario | Gateway / upstream / client CPU cores | Gateway / upstream / client mean memory MiB | Gateway / upstream / client sampled peak MiB | Samples |
| --- | --- | --- | --- | --- | ---: |
| h1 | list | 0.598 / 0.003 / 2.807 | 790.0 / 774.6 / 201.3 | 830.0 / 774.8 / 201.7 | 26 |
| h1 | immediate | 0.879 / 0.379 / 1.899 | 891.3 / 779.6 / 202.1 | 951.6 / 804.3 / 202.6 | 39 |
| h1 | sleep_1ms | 0.648 / 0.292 / 1.448 | 990.2 / 786.2 / 204.7 | 1033.8 / 794.4 / 205.3 | 52 |
| h1 | sleep_5ms | 0.360 / 0.158 / 0.755 | 1084.5 / 787.1 / 208.1 | 1139.4 / 787.8 / 208.5 | 102 |
| h1 | sleep_10ms | 0.242 / 0.103 / 0.478 | 1177.2 / 788.3 / 210.6 | 1220.5 / 825.1 / 211.2 | 163 |
| h2 | list | 0.912 / 0.003 / 2.027 | 1304.7 / 788.1 / 236.9 | 1343.2 / 788.5 / 257.3 | 18 |
| h2 | immediate | 1.059 / 0.349 / 1.166 | 1396.7 / 788.4 / 238.0 | 1437.5 / 788.7 / 259.9 | 32 |
| h2 | sleep_1ms | 0.732 / 0.300 / 0.793 | 1488.2 / 788.8 / 241.6 | 1531.2 / 794.3 / 262.8 | 47 |
| h2 | sleep_5ms | 0.390 / 0.157 / 0.396 | 1581.1 / 788.8 / 244.3 | 1623.9 / 789.4 / 265.7 | 96 |
| h2 | sleep_10ms | 0.256 / 0.100 / 0.247 | 1674.2 / 789.2 / 247.5 | 1718.2 / 814.6 / 268.7 | 157 |
| h3 | list | 0.926 / 0.002 / 2.604 | 1721.5 / 789.6 / 321.7 | 1757.3 / 790.0 / 405.0 | 22 |
| h3 | immediate | 1.197 / 0.346 / 1.567 | 1798.4 / 790.0 / 310.7 | 1857.6 / 792.6 / 379.3 | 33 |
| h3 | sleep_1ms | 0.862 / 0.317 / 1.172 | 1854.9 / 790.2 / 312.4 | 1884.6 / 790.8 / 382.1 | 46 |
| h3 | sleep_5ms | 0.447 / 0.162 / 0.583 | 1876.7 / 790.3 / 316.2 | 1915.2 / 791.0 / 385.0 | 97 |
| h3 | sleep_10ms | 0.289 / 0.102 / 0.370 | 1944.0 / 790.4 / 319.8 | 1971.8 / 794.9 / 389.2 | 158 |

Gateway `memory.current` rose during the long test series, so do not interpret its table values as independent steady-state memory consumption per scenario. At final observation, gateway `memory.stat` reported about 272 MiB anonymous memory and 1,690 MiB file cache; `memory.events` showed no `max`, OOM or OOM-kill events, and neither test Pod restarted. The HTTP/3 series used a restarted JVM inside the same Pod, so the cgroup memory history and lifetime peak carry over from the preceding series. The HTTP/3 first-attempt timeout remains an unresolved reliability observation.

`request_local` excludes work before header decoding and excludes upstream connection/response waiting. It is not CPU time or complete gateway execution time. The immediate Tool does no prescribed CPU computation or large memory allocation: it is an immediate-response path, not a CPU saturation microbenchmark or a memory-allocation stress test. These results do not demonstrate per-request JDBC authorization revalidation for the human-delegated token, a release gate, or production capacity. The source tree and existing JAR have not been independently tied by reproducible provenance. CPU/memory requests were below limits and there was measured CPU throttling in some runs; shared-node load and a closed-loop generator further limit comparisons.


<a id="earlier-comparison"></a>
## Earlier comparison: 2 CPU / 4 GiB

Date: 2026-11-25 (Asia/Shanghai)
Status: diagnostic; Context Forge's `tools/call` run was stopped early for poor performance; a separate 10,000-request `tools/list` run completed.

### Summary

Clever and AISIX each completed 500,000 `tools/call` and 500,000 `tools/list` requests with zero errors. Context Forge's performance was too poor, so its `tools/call` run was stopped early after about 39,541 successful measured calls (about 7.9% of the 500,000 target). The partial call window lasted approximately 810 seconds, or about 48.8 successful calls/second; the interrupted client emitted no final latency or error summary. A separate Context Forge `tools/list` run completed 10,000 measured requests with zero errors after 15,000 warmup requests and a 5-second wait.

| Product / version | Method | Measured requests | QPS | Client mean / P99 | Avg CPU | Avg memory | CFS throttling |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Clever `0.3.42` | `tools/call` | 500,000 / 0 errors | 2,022.7 | 1.977 / 5.776 ms | 1.572 cores (78.6%) | 604 MiB | 432 / 2,742 periods (15.75%); 19.59 s |
| Clever `0.3.42` | `tools/list` | 500,000 / 0 errors | 4,451.5 | 0.898 / 2.595 ms | 1.342 cores (67.1%) | 698 MiB | 2 / 1,382 periods (0.14%); 0.004 s |
| AISIX `1.11.0` | `tools/call` | 500,000 / 0 errors | 1,795.7 | 2.227 / 4.595 ms | 1.034 cores (51.7%) | 17.32 MiB | 0 / 2,721 periods |
| AISIX `1.11.0` | `tools/list` | 500,000 / 0 errors | 1,724.1 | 2.320 / 5.386 ms | 1.031 cores (51.6%) | 17.09 MiB | 0 / 2,892 periods |
| IBM Context Forge `v1.1.1` | `tools/call` (partial) | ~39,541 upstream successes / 500,000 target; error total unavailable | ~48.8 | unavailable | 1.820 cores (91.0%) | 817.7 MiB | 69 / 7,959 periods (0.87%); 1.842 s |
| IBM Context Forge `v1.1.1` | `tools/list` | 10,000 / 0 errors | 78.878 | 50.699 / 98.203 ms | 2.024 cores (101.2%*) | 781.5 MiB | 367 / 1,342 periods (27.35%); 0.240 s |

For Context Forge `tools/call`, the partial count is derived from the upstream counter delta (54,541) minus the explicitly completed 15,000-call warmup. Treat it as an upstream-observed estimate rather than a client completion summary. Its cAdvisor working-set samples averaged 817.7 MiB and peaked at about 819.9 MiB during that partial measurement window. The partial CPU average was 1.820 cores, about 91.0% of the 2-core limit. CFS throttling was 69 of 7,959 periods, totaling 1.842 seconds.

For the separate `tools/list` measurement, the client completed all 10,000 requests in 126.778 seconds (78.878 QPS), with a 50.699 ms mean, 34.182 ms P50, 81.289 ms P95 and 98.203 ms P99. It used 15,000 successful warmup requests, waited 5 seconds, then began the measured window; there were zero warmup and measured errors. During the 126.778-second window, 97 cAdvisor samples yielded a time-weighted average working set of 781.5 MiB and a sampled peak of 781.9 MiB. Interpolated CPU usage was 2.024 cores (about 101.2% of the configured 2-core limit), with 367 of 1,342 CFS periods throttled (27.35%) and 0.240 seconds of throttled time. Since the interpolated CPU value is 1.2% above the configured quota, interpret it as approximately 2 cores and quota saturation, not extra capacity. Load-generator CPU averaged 0.129 cores. This shorter 10,000-request result does not replace a full-size run.

### Versions and artifacts

| Product | Tested version and artifact identity |
| --- | --- |
| Clever | `0.3.42`; source SHA `f2756fafa64bee1df368b4910bca6513b6b3756b`; candidate JAR SHA-256 `a3eee4b019a15b4686fbfc8030dcefcd637643d1376afe1cccc12d9c41d843cc` |
| AISIX | `1.11.0`; Linux amd64 OCI manifest `sha256:3ac44d5e0f19ec5471fe64a0b037dc322b8cf9accc55bd4897fad176878e434d` |
| IBM Context Forge | official tag `v1.1.1`; Linux amd64 OCI manifest `sha256:88479e8dc90867656ee89c9b79b7cff53464f4ec33f56b71e4ead4e43519ba40`; image config `sha256:a7bff954435f9da504475ccd35cfba3a490f1a4c07f9d15169626ef010d52743` |

The Context Forge release identifies `v1.1.1` as released on 2026-11-10 ([official release](https://github.com/IBM/mcp-context-forge/releases/tag/v1.1.1)). OCI digests above are from the locally pulled and verified image metadata used for this run.

### Test setup and procedure

- One gateway Pod per product, limited to 2 CPU and 4 GiB; four concurrent HTTP/1.1 load workers. Gateways, load generator and the Spring AI demo upstream ran on separate k3s nodes.
- Shared upstream: `upstream.clever-cpu-isolated-20261123.svc.cluster.local:18081`, pod `10.42.0.226`. The tested call was the upstream immediate-response Tool. Clever and Context Forge exposed four demo Tools; the AISIX configuration exposed only one, `springai__immediate`.
- The intended completed scenario was 15,000 warmup requests per method, a 5-second wait, then 500,000 measured requests per method. Clever and AISIX completed both methods. Context Forge's `tools/call` was stopped early for poor performance; the separate `tools/list` measurement used the same 15,000-request warmup and 5-second wait, followed by 10,000 measured requests.
- Clever used a human-delegated API bearer token through the cached snapshot authorization path; AISIX used an API key; Context Forge used a bearer JWT. These authentication paths are not equivalent. The Clever numbers are diagnostic and do not demonstrate per-request JDBC revalidation of delegated token ownership, team membership and roles.
- Context Forge's final tested Pod used `GUNICORN_WORKERS=2`, an ephemeral SQLite database (`sqlite:////tmp/contextforge.db`), `TOOL_RATE_LIMIT=1000000` and `TOOL_CONCURRENT_LIMIT=10`. Bearer authentication and SSRF protection remained enabled. Its route-level limiter was disabled only in the disposable benchmark deployment because the default MCP route limit prevented the required warmup; the [official configuration reference](https://github.com/IBM/mcp-context-forge/blob/v1.1.1/docs/docs/manage/configuration.md) describes tool rate/concurrency settings, and the [official rate-limit discussion](https://github.com/IBM/mcp-context-forge/discussions/6449) documents the default 100 requests/minute MCP tier and `RATE_LIMITING_ENABLED=false`. The official [Helm values](https://github.com/IBM/mcp-context-forge/blob/v1.1.1/charts/mcp-stack/values.yaml) also set two Gunicorn workers in the constrained-cluster configuration. This worker count is an explicit benchmark setting, not an inference about the container's default.
- An earlier Context Forge attempt was excluded: its time-limited admin JWT expired during the run. The final instance used a refreshed token. A first inspection also found the image's automatic worker count could oversubscribe the 2-core Pod; the final run fixed workers at two.

### Measurement notes

- QPS and client RT for completed Clever/AISIX runs come from their load-driver summaries. Gateway CPU uses cgroup CPU counter deltas over the measured window; percentage is relative to the 2-core quota. AISIX and the Context Forge call window use cAdvisor `container_memory_working_set_bytes` sampled about every 3 seconds; the Context Forge list window was sampled about every 1.3 seconds. Clever memory uses cgroup `memory.current` samples. The memory accounting differs, so do not rank memory across products from these numbers.
- Context Forge partial-call start is estimated from the completed warmup marker plus the configured 5-second pause; its end is the last cAdvisor sample taken as the client was stopped. CPU uses interpolated cAdvisor counters; memory is a time-weighted mean of sampled working set. The partial-call QPS is the upstream-success estimate divided by that interval. No latency percentile or error count is inferred from throughput. For the `tools/list` run, the Java client reported exact elapsed time and latency percentiles; cAdvisor was sampled about every 1.3 seconds and filtered to the client's reported measurement interval. CPU counter interpolation slightly exceeded the configured quota, so the result is reported as effectively quota-saturated with the raw interpolation value disclosed.
- `nr_throttled / nr_periods` is the fraction of CFS scheduling periods that encountered throttling; it is not the percentage of CPU time lost.
- Clever's `request_local` wall-clock mean was 0.492 ms for call and 0.326 ms for list. It begins after request headers are decoded and excludes upstream connection/response waiting; it is not client end-to-end RT.
- The partial Context Forge call and the 10,000-request list run both show low throughput compared with the completed Clever/AISIX windows. The list run measured 78.878 QPS, 50.699 ms mean RT and 98.203 ms P99 while the gateway was at its 2-core CPU limit. That is about 56.4 times lower QPS than Clever's completed list run and 21.9 times lower than AISIX's; AISIX exposed one Tool while Clever and Context Forge exposed four, and authentication paths differ. This is a strong diagnostic signal of poor performance in this Context Forge setup, not a controlled capacity ranking or release acceptance result.

### Additional result details

Sampled maximum memory for Clever was 656 MiB (`tools/call`) and 741 MiB (`tools/list`); AISIX's sampled maximum working sets were 17.75 and 17.52 MiB respectively. These use the differing accounting methods described above. For Context Forge's partial call, the upstream counter increased from 8,436,449 to 8,490,990; subtracting the 15,000 completed warmups yields the approximate 39,541 calls in the summary. The client did not emit a final count, error total or latency distribution.

The complete pre-consolidation report, including repeated per-product result tables, is available from Git:

```sh
git show d2fbdeca2319bf7c7030c00c50d3dae4432aff23:docs/benchmarks/2026-11-25-mcp-gateway-2c4g-comparison/README.md
```

### Raw evidence

The raw client summaries, upstream-counter and cAdvisor captures are not included in the repository. The benchmark namespace was deleted after collecting the results. The Spring AI upstream was left running and unchanged. No Clever production code or default GC configuration was changed for this comparison.



<a id="historical-diagnostics"></a>
## Earlier HTTP/1.1 and profiling diagnostics — 2026-11-24

These diagnostics used an H2 snapshot fixture, a human-delegated API token, GraalVM CE 25.0.4.1.1, and a Spring AI immediate-response upstream. The initial candidate JAR SHA-256 was `e2350dc53a11415468a08327c25e8d3dcf7ebf61d9003dabee1bbed949e272a5`; it came from an uncommitted tree based on `51bee3a991275aef6b9238d5ea3e14e59ff09f23`, so the commit alone does not identify the source. Gateway and upstream had 2 CPU / 2 GiB requests and limits on separate shared nodes; a 4-CPU client ran on a third shared node. With 2,000 warmups, 16 closed-loop workers, and 500,000 measured requests per method, all calls succeeded.

| Method | QPS | Client mean / P95 / P99 / P99.9 | Gateway request-local mean | Gateway CPU | Throttled periods |
| --- | ---: | --- | ---: | ---: | ---: |
| `tools/list` | 2,045.749 | 7.755 / 11.469 / 20.206 / 46.402 ms | 1.415 ms | 0.927 cores | 208 / 2,356 |
| `tools/call` | 1,894.210 | 8.358 / 14.053 / 32.632 / 51.041 ms | 1.621 ms | 1.561 cores | 422 / 2,609 |

The call's mean gateway-observed upstream round trip was 1.756 ms; the upstream's instrumented Tool-body mean was about 0.000204 ms and excludes HTTP and networking. The client node reached roughly 97% CPU and gateway throttling occurred, so neither throughput nor the local metric proves the formal acceptance gate. Process-wide JDBC counters include background activity and cannot establish whether all request paths are JDBC-free.

A separate two-run, 20,000-call-per-row concurrency sweep observed 578–604 QPS at concurrency 2, 1,010–1,089 at 4, 1,661–1,735 at 8, and 1,928–1,974 at 16. These were short, shared-node closed-loop diagnostics, not a universal concurrency threshold. Independent Python and JDK clients produced different observed rates under non-paired conditions, motivating investigation of client scheduling and CPU rather than proving either client timer incorrect.

A 100,000-call JFR profile observed 6,530 Java execution samples, including Netty (17.76%), Clever methods (15.27%), Jackson (11.00%) and Reactor (8.64%) as exclusive leaf groups; these are sample shares, not latency attribution. A low-rate 30,000-call collector comparison observed G1 / ZGC local means of 0.636 / 0.673 ms, largest recorded pauses of 40.194 / 0.069 ms, and sample-end `memory.current` of 312 / 1,553 MiB respectively. Those are individual readings including cache, not peaks or live heap, and do not justify changing the default collector. Async-profiler no-print control versus additional warmup showed JVMCI sample shares of 30.26% versus 3.74%, local means 0.768 versus 0.505 ms, and 1,426.9 versus 1,955.2 QPS. These sequential samples show that 15,000 warmups per method did not guarantee compilation had settled; they do not establish causation.

Three sequential single-run A/B investigations examined Tool access projection, pre-dispatch copies, and argument copies. Each used separate warmed gateway Pods, 500,000 requests per method and four closed-loop workers. The access-projection call baseline / optimized results were 2,074.8 / 2,095.2 QPS and 0.481 / 0.479 ms local mean; pre-dispatch comparison was 2,069.9 / 2,059.9 QPS and 0.492 / 0.479 ms; argument-copy comparison was 2,107.3 / 2,079.9 QPS and 0.466 / 0.472 ms. Variability, shared nodes and throttling prevent claims of statistically established throughput gains. Allocation profiles suggested fewer samples on targeted copy stacks, but sample-weighted whole-process estimates do not establish exact bytes saved per request. Keep mutable schema isolation, authorization, freshness and pre-dispatch fences intact.

Older diagnostic controls omitted Clever, authentication, TLS and MCP, and changed connection reuse and TCP_NODELAY together; their latency percentiles must not be subtracted from MCP results. The fine-grained captures are not included in the repository.
