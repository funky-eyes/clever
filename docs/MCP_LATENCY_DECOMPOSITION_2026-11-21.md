# MCP latency decomposition diagnostic — 2026-11-21

**Diagnostic only; not an RC or GA benchmark.** This uses the earlier, uncommitted candidate JAR and an isolated in-process H2 database. It is not a test of the current working tree, PostgreSQL/MySQL, an exact release candidate, Context Forge comparison, or proof that every data-plane request avoids JDBC. No Native image was built.

The candidate SHA-256 is `53a48b191d066d4428631c94270ef294360fa1fda7ce9b0f45a050dfc5da5b52`. The earlier source archive SHA-256 is `87f15ac33d357af84a503b2da2616bb0e3a9b92ec8a14975c997ca3ff77b0302`; its relation to the previously run diagnostic is documented in [the earlier protocol report](MCP_PROTOCOL_DIAGNOSTIC_2026-11-21.md). It is not a clean Git commit. JVM: Oracle GraalVM 25+37.1.

## Topology and interpretation

- **Same-host series:** load generator, JVM, and synthetic upstream on the test server (4 vCPU, Linux 5.14.0-570.52.1). The upstream uses the original Python `BaseHTTPRequestHandler` HTTP/1.0 fixture, which closes each response connection.
- **Split-host series:** generator on the test client (4 vCPU, Linux 5.14.0-427.33.1); JVM and synthetic upstream on the test server. The upstream supports HTTP/1.1 persistence and uses TCP_NODELAY. No instrument in this run counted the gateway-to-upstream connections, so upstream reuse by the JVM is not independently proven.
- All MCP rows use TLS with certificate validation, actual negotiated HTTP/1.1 or HTTP/2 or HTTP/3 ALPN, one persistent client connection per worker, a 500-request warm-up followed by 2,000 measured closed-loop operations. A `tools/call` sends an actual loopback HTTP GET to the synthetic Tool upstream; these are end-to-end results, not pure in-memory timings. Authorization and fixture/JVM work are included. Error-free latencies exclude failed requests. A P99.9 from 2,000 successes has only about two observations above it.
- Requests in a closed loop wait for completion before issuing another. Increasing concurrency, CPU competition, server scheduling and client saturation can all increase latency. In the old 16-worker HTTP/1.1 list run, 16 / 492.737 requests/s is approximately 32.47 ms, consistent with its measured mean 32.458 ms. This identity does not isolate which component consumes the time.

## Same-host results — HTTP/1.0 synthetic upstream

| Workers | Protocol | Method | Success req/s | Mean ms | P95 ms | P99 ms | P99.9 ms | Errors / 2000 | JVM CPU % | Peak RSS MiB |
| ---: | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | h1 | tools/list | 323.331 | 3.090 | 4.158 | 7.963 | 21.167 | 0 (0.00%) | 147.86 | 277.9 |
| 1 | h1 | tools/call | 173.993 | 5.744 | 8.809 | 17.555 | 25.351 | 0 (0.00%) | 154.16 | 297.1 |
| 1 | h2 | tools/list | 282.656 | 3.535 | 4.777 | 11.149 | 23.922 | 0 (0.00%) | 131.12 | 306.3 |
| 1 | h2 | tools/call | 160.848 | 6.213 | 9.738 | 17.331 | 26.139 | 0 (0.00%) | 113.46 | 325.7 |
| 1 | h3 | tools/list | 583.915 | 1.709 | 2.242 | 5.752 | 13.304 | 0 (0.00%) | 152.46 | 327.7 |
| 1 | h3 | tools/call | 259.538 | 3.850 | 5.891 | 12.225 | 21.439 | 0 (0.00%) | 137.43 | 341.2 |
| 4 | h1 | tools/list | 398.873 | 9.958 | 14.466 | 21.467 | 31.267 | 0 (0.00%) | 175.24 | 290.7 |
| 4 | h1 | tools/call | 285.013 | 13.970 | 21.752 | 28.689 | 36.409 | 0 (0.00%) | 208.10 | 318.6 |
| 4 | h2 | tools/list | 331.720 | 12.031 | 16.526 | 20.813 | 27.430 | 0 (0.00%) | 147.77 | 330.8 |
| 4 | h2 | tools/call | 242.016 | 16.403 | 24.658 | 32.779 | 45.886 | 0 (0.00%) | 174.85 | 336.0 |
| 4 | h3 | tools/list | 860.284 | 4.633 | 7.180 | 10.950 | 20.060 | 0 (0.00%) | 184.23 | 341.1 |
| 4 | h3 | tools/call | 414.714 | 9.539 | 16.209 | 24.767 | 30.524 | 6 (0.30%) | 194.36 | 360.4 |
| 16 | h1 | tools/list | 461.814 | 34.539 | 46.623 | 55.318 | 69.772 | 0 (0.00%) | 183.54 | 291.7 |
| 16 | h1 | tools/call | 314.623 | 50.467 | 73.885 | 85.442 | 97.069 | 4 (0.20%) | 213.71 | 323.5 |
| 16 | h2 | tools/list | 351.021 | 45.438 | 57.194 | 66.959 | 81.287 | 0 (0.00%) | 162.77 | 331.4 |
| 16 | h2 | tools/call | 284.280 | 55.950 | 74.927 | 89.051 | 108.979 | 5 (0.25%) | 183.62 | 348.6 |
| 16 | h3 | tools/list | 892.110 | 17.678 | 33.428 | 45.087 | 63.944 | 0 (0.00%) | 186.58 | 355.1 |
| 16 | h3 | tools/call | 427.559 | 37.242 | 56.609 | 64.886 | 74.653 | 2 (0.10%) | 201.52 | 376.5 |

The per-row JVM process CPU and RSS are coarse samples spanning warm-up and measurement; 100% equals one logical CPU. See the original JSON for warm-up errors and their categories. A separate, short two-second sample during this series saw JVM 188.4% and the load generator 86.4% CPU. This is not an isolated server CPU-capacity measurement.

## Split-host results — HTTP/1.1-capable synthetic upstream

| Workers | Protocol | Method | Success req/s | Mean ms | P95 ms | P99 ms | P99.9 ms | Errors / 2000 |
| ---: | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | h1 | tools/list | 344.641 | 2.899 | 3.581 | 7.705 | 16.542 | 0 (0.00%) |
| 1 | h1 | tools/call | 212.849 | 4.695 | 6.883 | 13.504 | 23.274 | 0 (0.00%) |
| 1 | h2 | tools/list | 283.978 | 3.519 | 4.226 | 9.534 | 16.176 | 0 (0.00%) |
| 1 | h2 | tools/call | 202.787 | 4.929 | 6.960 | 12.982 | 22.000 | 0 (0.00%) |
| 1 | h3 | tools/list | 525.574 | 1.900 | 2.402 | 5.302 | 14.456 | 0 (0.00%) |
| 1 | h3 | tools/call | 298.314 | 3.350 | 4.809 | 11.418 | 20.484 | 0 (0.00%) |
| 4 | h1 | tools/list | 579.829 | 6.860 | 8.248 | 12.756 | 23.280 | 0 (0.00%) |
| 4 | h1 | tools/call | 498.475 | 8.004 | 12.406 | 18.743 | 26.900 | 0 (0.00%) |
| 4 | h2 | tools/list | 385.121 | 10.364 | 11.957 | 16.334 | 21.584 | 0 (0.00%) |
| 4 | h2 | tools/call | 365.492 | 10.882 | 15.000 | 20.270 | 27.431 | 0 (0.00%) |
| 4 | h3 | tools/list | 894.321 | 4.459 | 5.403 | 6.309 | 12.955 | 0 (0.00%) |
| 4 | h3 | tools/call | 662.669 | 6.008 | 10.699 | 15.715 | 24.372 | 0 (0.00%) |
| 16 | h1 | tools/list | 628.380 | 25.401 | 27.587 | 34.125 | 37.557 | 0 (0.00%) |
| 16 | h1 | tools/call | 583.518 | 27.220 | 32.558 | 38.105 | 45.465 | 0 (0.00%) |
| 16 | h2 | tools/list | 436.049 | 36.566 | 43.244 | 52.851 | 56.993 | 0 (0.00%) |
| 16 | h2 | tools/call | 413.085 | 38.429 | 43.195 | 47.437 | 52.083 | 0 (0.00%) |
| 16 | h3 | tools/list | 807.413 | 19.741 | 22.182 | 23.018 | 29.367 | 0 (0.00%) |
| 16 | h3 | tools/call | 746.513 | 21.333 | 26.191 | 31.358 | 33.902 | 0 (0.00%) |

All split-host rows had zero warm-up errors. Over the overlapping sampled interval, JVM CPU averaged 107.16% (maximum interval 229.54%; 212 half-second intervals), and observed peak JVM RSS was 374.4 MiB. The Python generator averaged 76.65% CPU (maximum interval 101.39%; 194 intervals) with observed peak RSS 48.8 MiB. Sampling started after the run had already begun; these are aggregate overlapping-interval observations, include gaps and warm-up, and cannot be assigned to individual rows. The two hosts were shared k3s machines, not CPU-isolated.

## Cross-host direct-upstream control

The test-client Python standard-library HTTP client directly requested the test-server Python synthetic fixture, without Clever, authentication, TLS, MCP framing or database. Each condition has 2,000 requests, no warm-up, one run, and no measured errors. The HTTP/1.0 server closed each response; the HTTP/1.1 server allowed persistent connections and had TCP_NODELAY enabled.

| Upstream | Workers | Success req/s | Mean ms | P95 ms | P99 ms | P99.9 ms | Errors |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| HTTP/1.0 | 1 | 821.944 | 1.213 | 1.439 | 2.082 | 6.157 | 0 |
| HTTP/1.0 | 4 | 1828.556 | 2.177 | 3.033 | 4.941 | 8.509 | 0 |
| HTTP/1.0 | 16 | 2235.481 | 7.037 | 9.000 | 15.898 | 18.872 | 0 |
| HTTP/1.1 + TCP_NODELAY | 1 | 2024.787 | 0.492 | 0.634 | 0.767 | 4.108 | 0 |
| HTTP/1.1 + TCP_NODELAY | 4 | 3710.652 | 1.063 | 1.445 | 1.889 | 7.474 | 0 |
| HTTP/1.1 + TCP_NODELAY | 16 | 4060.387 | 3.748 | 7.557 | 10.389 | 14.237 | 0 |

The HTTP/1.1 direct-server counter observed 21 connections, matching 1 + 4 + 16 workers for 6,000 requests. HTTP/1.0 observed 12,000 connections, including the 6,000-request preliminary pass. This control changes HTTP version, connection reuse and TCP_NODELAY together; it does not establish their separate contributions. It cannot be subtracted from MCP timings as a server-only processing measurement.

The old HTTP/1.0 fixture and the newer HTTP/1.1 fixture are different test conditions, so the absence of errors in the split-host test does not by itself establish the root cause of historical `tools/call` errors. A separate controlled JDK/fixture experiment is required to attribute those failures to a specific mechanism.

## Published Context Forge reference

The [Context Forge OpenShift PGO report](https://ibm.github.io/mcp-context-forge/latest/deployment/openshift-pgo/) reports a 125-user, 60-second Locust workload with three gateway pods and PostgreSQL: without plugins, 292 requests/s, 59 ms mean, 44 ms median and 0% failures; with three enforcing plugins, 288 requests/s, 57 ms mean, 44 ms median and 0% failures. It does not publish P95, P99 or P99.9 for those rows.

The measurements in this document use different workload mix, concurrency, gateway count, database, infrastructure and upstream. Their numerical values are **not** an apples-to-apples comparison and do not satisfy the requirement to outperform that published benchmark. That gate requires a separately documented, equivalent workload on the final candidate, including plugin configuration and zero failures.

## Evidence and reproduction

The aggregate result files and process-counter samples are in [the diagnostic evidence directory](benchmarks/2026-11-21-mcp-latency-diagnostic/). They contain per-run aggregates and sampled process counters, not request payloads, token values, private keys or database passwords. `network-results.jsonl` SHA-256: `7272fb3e397ec548202df6546f0c34b0249c77a82f90307f4feee34068a15009`. The scripts under `driver-snapshots/` are diagnostic snapshots with private host addresses replaced by documentation addresses; they are not general-purpose release benchmarking tools.

To reproduce the recorded setup, provision disposable test-server and test-client environments with the recorded candidate JAR and archived source/scripts, GraalVM 25, Python `httpx[http2]==0.27.2` and `aioquic==1.2.0`. Use the same-host `driver.py` for each concurrency with `--requests 2000 --warmup 500`; it launches H2, the original fixture, random credentials and the JVM. For the split-host run, run `network_driver.py` on the test server from the archived source directory with its scripts on `PYTHONPATH`, supply a temporary dummy H2 password file, and transfer only the generated public certificate to the test client. Pipe the generated, short-lived token securely to `network_client.py` on stdin and use the port from the generated ready JSON. Run the direct controls with `direct_server.py` on the test server and `client.py` on the test client; preserve the server-side connection counts. Stop the processes, remove the token, and retain only sanitized aggregate files. The snapshot scripts have hard-coded paths and IPs and require deliberate adaptation for any new environment.

For release evidence, repeat with the final frozen candidate, production snapshot settings, independently measured request-thread JDBC access, real PostgreSQL/MySQL as required, controlled upstream variants, repeated runs and resource isolation. Compare against the published Context Forge workload using its actual scenario and acceptance criteria.
