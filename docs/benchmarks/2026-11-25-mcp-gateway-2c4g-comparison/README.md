# MCP gateway comparison: 2 CPU / 4 GiB

Date: 2026-11-25 (Asia/Shanghai)
Status: diagnostic; Context Forge's `tools/call` run was stopped early for poor performance; a separate 10,000-request `tools/list` run completed.

## Summary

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

## Versions and artifacts

| Product | Tested version and artifact identity |
| --- | --- |
| Clever | `0.3.42`; source SHA `f2756fafa64bee1df368b4910bca6513b6b3756b`; candidate JAR SHA-256 `a3eee4b019a15b4686fbfc8030dcefcd637643d1376afe1cccc12d9c41d843cc` |
| AISIX | `1.11.0`; Linux amd64 OCI manifest `sha256:3ac44d5e0f19ec5471fe64a0b037dc322b8cf9accc55bd4897fad176878e434d` |
| IBM Context Forge | official tag `v1.1.1`; Linux amd64 OCI manifest `sha256:88479e8dc90867656ee89c9b79b7cff53464f4ec33f56b71e4ead4e43519ba40`; image config `sha256:a7bff954435f9da504475ccd35cfba3a490f1a4c07f9d15169626ef010d52743` |

The Context Forge release identifies `v1.1.1` as released on 2026-11-10 ([official release](https://github.com/IBM/mcp-context-forge/releases/tag/v1.1.1)). OCI digests above are from the locally pulled and verified image metadata used for this run.

## Test setup and procedure

- One gateway Pod per product, limited to 2 CPU and 4 GiB; four concurrent HTTP/1.1 load workers. Gateways, load generator and the Spring AI demo upstream ran on separate k3s nodes.
- Shared upstream: `upstream.clever-cpu-isolated-20261123.svc.cluster.local:18081`, pod `10.42.0.226`. The tested call was the upstream immediate-response Tool. Clever and Context Forge exposed four demo Tools; the AISIX configuration exposed only one, `springai__immediate`.
- The intended completed scenario was 15,000 warmup requests per method, a 5-second wait, then 500,000 measured requests per method. Clever and AISIX completed both methods. Context Forge's `tools/call` was stopped early for poor performance; the separate `tools/list` measurement used the same 15,000-request warmup and 5-second wait, followed by 10,000 measured requests.
- Clever used a human-delegated API bearer token through the cached snapshot authorization path; AISIX used an API key; Context Forge used a bearer JWT. These authentication paths are not equivalent. The Clever numbers are diagnostic and do not demonstrate per-request JDBC revalidation of delegated token ownership, team membership and roles.
- Context Forge's final tested Pod used `GUNICORN_WORKERS=2`, an ephemeral SQLite database (`sqlite:////tmp/contextforge.db`), `TOOL_RATE_LIMIT=1000000` and `TOOL_CONCURRENT_LIMIT=10`. Bearer authentication and SSRF protection remained enabled. Its route-level limiter was disabled only in the disposable benchmark deployment because the default MCP route limit prevented the required warmup; the [official configuration reference](https://github.com/IBM/mcp-context-forge/blob/v1.1.1/docs/docs/manage/configuration.md) describes tool rate/concurrency settings, and the [official rate-limit discussion](https://github.com/IBM/mcp-context-forge/discussions/6449) documents the default 100 requests/minute MCP tier and `RATE_LIMITING_ENABLED=false`. The official [Helm values](https://github.com/IBM/mcp-context-forge/blob/v1.1.1/charts/mcp-stack/values.yaml) also set two Gunicorn workers in the constrained-cluster configuration. This worker count is an explicit benchmark setting, not an inference about the container's default.
- An earlier Context Forge attempt was excluded: its time-limited admin JWT expired during the run. The final instance used a refreshed token. A first inspection also found the image's automatic worker count could oversubscribe the 2-core Pod; the final run fixed workers at two.

## Measurement notes

- QPS and client RT for completed Clever/AISIX runs come from their load-driver summaries. Gateway CPU uses cgroup CPU counter deltas over the measured window; percentage is relative to the 2-core quota. AISIX and the Context Forge call window use cAdvisor `container_memory_working_set_bytes` sampled about every 3 seconds; the Context Forge list window was sampled about every 1.3 seconds. Clever memory uses cgroup `memory.current` samples. The memory accounting differs, so do not rank memory across products from these numbers.
- Context Forge partial-call start is estimated from the completed warmup marker plus the configured 5-second pause; its end is the last cAdvisor sample taken as the client was stopped. CPU uses interpolated cAdvisor counters; memory is a time-weighted mean of sampled working set. The partial-call QPS is the upstream-success estimate divided by that interval. No latency percentile or error count is inferred from throughput. For the `tools/list` run, the Java client reported exact elapsed time and latency percentiles; cAdvisor was sampled about every 1.3 seconds and filtered to the client's reported measurement interval. CPU counter interpolation slightly exceeded the configured quota, so the result is reported as effectively quota-saturated with the raw interpolation value disclosed.
- `nr_throttled / nr_periods` is the fraction of CFS scheduling periods that encountered throttling; it is not the percentage of CPU time lost.
- Clever's `request_local` wall-clock mean was 0.492 ms for call and 0.326 ms for list. It begins after request headers are decoded and excludes upstream connection/response waiting; it is not client end-to-end RT.
- The partial Context Forge call and the 10,000-request list run both show low throughput compared with the completed Clever/AISIX windows. The list run measured 78.878 QPS, 50.699 ms mean RT and 98.203 ms P99 while the gateway was at its 2-core CPU limit. That is about 56.4 times lower QPS than Clever's completed list run and 21.9 times lower than AISIX's; AISIX exposed one Tool while Clever and Context Forge exposed four, and authentication paths differ. This is a strong diagnostic signal of poor performance in this Context Forge setup, not a controlled capacity ranking or release acceptance result.

## Completed-run results

### Clever `0.3.42`

Source `f2756fafa64bee1df368b4910bca6513b6b3756b`; JAR SHA-256 `a3eee4b019a15b4686fbfc8030dcefcd637643d1376afe1cccc12d9c41d843cc`.

| Method | QPS | Client mean / P99 | Gateway local mean | Avg CPU | Avg / sampled max memory | CFS throttling |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `tools/call` | 2,022.7 | 1.977 / 5.776 ms | 0.492 ms | 1.572 cores (78.6%) | 604 / 656 MiB | 432 / 2,742 periods; 19.59 s |
| `tools/list` | 4,451.5 | 0.898 / 2.595 ms | 0.326 ms | 1.342 cores (67.1%) | 698 / 741 MiB | 2 / 1,382 periods; 0.004 s |

Both methods completed 500,000 requests with zero client errors. The detailed run notes identify the authorization-path limitation above.

### AISIX `1.11.0`

Linux amd64 OCI manifest `sha256:3ac44d5e0f19ec5471fe64a0b037dc322b8cf9accc55bd4897fad176878e434d`.

| Method | QPS | Client mean / P99 | Avg CPU | Avg / sampled max memory | CFS throttling |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tools/call` | 1,795.7 | 2.227 / 4.595 ms | 1.034 cores (51.7%) | 17.32 / 17.75 MiB | 0 / 2,721 periods |
| `tools/list` | 1,724.1 | 2.320 / 5.386 ms | 1.031 cores (51.6%) | 17.09 / 17.52 MiB | 0 / 2,892 periods |

Both methods completed 500,000 requests with zero errors. AISIX exposed one Tool while the full Spring AI demo had four, so list work and tool inventory differ.

### IBM Context Forge `v1.1.1` (partial call and 10,000-request list)

Linux amd64 manifest `sha256:88479e8dc90867656ee89c9b79b7cff53464f4ec33f56b71e4ead4e43519ba40`.

| Method | Upstream-observed requests | Approx QPS | Client RT | Avg CPU | Avg / sampled max working set | CFS throttling |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `tools/call` | ~39,541 successes; target 500,000 | ~48.8 | Not emitted | 1.820 cores (91.0%) | 817.7 / 819.9 MiB | 69 / 7,959 periods; 1.842 s |
| `tools/list` | 10,000 successes / 0 errors | 78.878 | 50.699 / 34.182 / 81.289 / 98.203 ms (mean / P50 / P95 / P99) | 2.024 cores (101.2%*) | 781.5 / 781.9 MiB | 367 / 1,342 periods; 0.240 s |

The partial call run followed the required 15,000-call warmup and 5-second wait. The upstream counter changed from `8,436,449` to `8,490,990` (delta `54,541`); subtracting the 15,000 successful warmup calls gives an estimate of `39,541` measured successes. Since the client was stopped before writing its final summary, the report does not claim a final client request count, zero errors, mean RT, or P99.

The `tools/list` window ran for 126.778 seconds and returned all 10,000 successful requests. Its CPU counter delta interpolates to 2.024 cores, 1.2% above the configured 2-core quota; interpret this as approximately 2 cores and quota saturation, not extra CPU capacity. Its 27.35% throttled-period rate confirms the gateway was frequently waiting on its CPU quota. The benchmark-specific route limiter override and SQLite database are material differences from a default or production deployment. The `tools/call` window remains incomplete; neither run establishes a production capacity ceiling.

## Raw evidence

Raw client summaries, upstream-counter and cAdvisor captures (including `list-10k.json` and `list-cadvisor.tsv`) remain in `/private/tmp/contextforge-mcp-2c4g-20261125/`; this repository contains only the human-readable report. The benchmark namespace was deleted after collecting the results. The Spring AI upstream was left running and unchanged. No Clever production code or default GC configuration was changed for this comparison.
