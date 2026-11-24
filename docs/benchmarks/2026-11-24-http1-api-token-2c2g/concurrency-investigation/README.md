# HTTP/1.1 call latency and concurrency investigation

These are short diagnostics after the 500,000-request measurements in the [parent report](../README.md), not a new saturation or release acceptance benchmark. The same JAR SHA-256, protocol, 2 CPU / 2 GiB gateway and upstream limits, API-token snapshot configuration, immediate Tool, and three-node topology were used. The diagnosis uses a newly created gateway fixture and a newly issued temporary API token. The client node was shared; its container had a 4-CPU limit. Results vary with node load and offered throughput.

The parent test measured 500,000 successful calls at client mean 8.358 ms, P95 14.053 ms and 1,894.210 RPS. Prometheus `request` mean was 3.377 ms, `request_local` mean 1.621 ms and upstream round trip 1.756 ms. `request_local` is elapsed time less recorded upstream time, not CPU time; it does not include all work before header decoding. The client timer includes request creation, client scheduler delay, network, complete response and JSON-RPC validation. Thus the numbers measure different boundaries; subtracting their percentiles would be invalid. The original upstream used 0.500 CPU on average and had no observed throttled periods; this does not prove every upstream request or tail was fast.

## Repeated concurrency sweep

For each row, 512 successful warmup requests preceded 20,000 measured calls, 4 client processes except concurrency 2 (2 processes), closed-loop persistent HTTP/1.1 connections. Counts before/after are gateway Prometheus counter deltas. QPS is the success counter delta divided by the client's measured run interval; it is not Prometheus `rate()` over the scrape interval. Request and local RT are `_sum` delta divided by `_count` delta. Each delta was exactly 20,000; all runs had zero errors. Cgroup samples approximately one second apart were restricted to samples inside the run, so edge intervals are excluded.

| Concurrency | Run | Prometheus QPS | Prometheus request mean ms | Prometheus local mean ms | Client mean ms | Gateway cores | Gateway throttled periods |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 2 | 1 | 578 | 1.645 | 0.626 | 3.424 | 0.54 | 0 / 343 |
| 2 | 2 | 604 | 1.585 | 0.617 | 3.304 | 0.56 | 0 / 323 |
| 4 | 1 | 1,010 | 1.833 | 0.651 | 3.906 | 0.84 | 0 / 192 |
| 4 | 2 | 1,089 | 1.621 | 0.641 | 3.656 | 0.91 | 0 / 172 |
| 8 | 1 | 1,661 | 2.095 | 0.965 | 4.730 | 1.24 | 2 / 112 |
| 8 | 2 | 1,735 | 1.914 | 0.878 | 4.567 | 1.31 | 1 / 102 |
| 16 | 1 | 1,974 | 3.021 | 1.506 | 7.856 | 1.43 | 4 / 92 |
| 16 | 2 | 1,928 | 2.737 | 1.481 | 8.008 | 1.39 | 0 / 91 |

Throttled-period fraction is neither the fraction of elapsed time throttled nor the fraction of requests affected. These two short runs cannot establish a universal concurrency threshold; instantaneous workload and scheduler behavior change quota consumption. In the original longer 16-concurrency call run, 422 / 2,609 sampled periods were throttled. Upstream CPU in the repeat call runs reached about 0.50 cores at concurrency 16 with no observed upstream throttling, providing no evidence of CPU saturation there. Upstream/network latency distribution was not separately isolated.

## Independent client check

The existing Python/httpx driver measured direct upstream calls at concurrency 16 (6,000 requests): client mean 7.843 ms, 2,006 RPS and approximately 3.42 client cores. An independent GraalVM 25 JDK HttpClient driver, 12,000 requests after 64 warmups per worker, measured direct upstream at the same concurrency: 5.787 ms mean, 2,761 RPS, approximately 2.39 client cores. For the gateway, the independent driver obtained 6.574 ms mean and 2,431 RPS, with Prometheus request mean 2.527 ms; a separate short Python gateway run measured 10.099 ms mean, 1,523 RPS, and Prometheus request mean 5.161 ms. All had zero errors. Java validates the response envelope, ID and immediate Tool result; the exact implementation and traffic rates differ. These are separate, non-paired closed-loop runs with different loads and durations, not a controlled measurement of the overhead of either client. They support investigating generator scheduling/CPU and network as contributors; they do not prove the Python timer is broken or assign the full difference to client overhead.

Both clients include their own scheduling and response verification, so Prometheus is appropriate for server-side request mean and throughput, while client latency, errors, and semantic validation remain necessary for the end-user view. Do not use the server's rolling percentile gauges as full-run percentiles unless the measurement window is controlled; mean cannot establish P95/P99.

## Sampling and evidence

Two 35-second JFR profile recordings were made while generating call/list traffic, including startup and potential idle time. Call produced 2,151 `jdk.ExecutionSample` events; top frames include HashMap operations, Netty scheduling, string case conversion and JSON deep copying. Call stacks also include snapshot copying and outbound handling. List samples share several of these paths. The recordings are statistical and workloads/running intervals differ: they identify areas for future profiling, not a demonstrated dominant root cause or a precise allocation of CPU time. A sanitized aggregate is retained; raw JFR recordings can contain sensitive runtime data and were not exported.

The `results/` files contain Prometheus snapshots, per-run JSON, upstream counters and compressed raw samples; the JSON records their hashes. Cgroup CSVs include sampling during more than the displayed runs. `python3 analyze.py` reproduces the table, verifies Prometheus counts, and restricts cgroup data to each measurement window. `IndependentClient.java` is the one-off comparison driver and `sustain.sh` documents the diagnostic commands. Gateway and upstream cgroup sampling agents were stopped after the test; temporary test gateway and client Pods were removed. The existing upstream Pod was retained.
