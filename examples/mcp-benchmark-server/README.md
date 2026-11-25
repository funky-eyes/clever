# Clever MCP benchmark example

This directory contains the Spring AI upstream and the three-protocol load driver used for Clever's MCP diagnostics. It is a test fixture, not a production MCP server. The upstream uses Spring AI 2.1.0, MCP `2026-07-28` modern Streamable HTTP and Java 25 virtual threads. Its four no-argument tools return `ok`:

| Tool | Work |
| --- | --- |
| `immediate` | CPU/memory work without a simulated wait |
| `sleep_1ms` | `Thread.sleep(1)` on a virtual thread |
| `sleep_5ms` | `Thread.sleep(5)` on a virtual thread |
| `sleep_10ms` | `Thread.sleep(10)` on a virtual thread |

The wait is a minimum rather than an exact service time. Each tool fails if it runs on a platform thread. `GET /benchmark/invocations` counts entries into each tool, including failed calls. `GET /benchmark/tool-duration-nanos` returns cumulative execution time inside each tool, including failed calls and simulated sleep. Divide the difference in duration by the difference in invocation count over an idle-bounded measurement interval to estimate mean tool execution time. It does not include Spring AI protocol processing, network transit, or socket writes. `GET /benchmark/http-dispatch` reports a fixed count and duration for the servlet filter chain handling `POST /mcp`, plus the number that started asynchronous processing; this interval is not a final socket-write time, and an asynchronous dispatch can continue after the filter returns. The endpoints use only fixed fields and tool names, reset on restart, and their instrumentation overhead is part of the measured work. Spring AI's MCP endpoint and the diagnostic endpoints are unauthenticated: isolate this fixture in a test network and do not expose it publicly.

## Build and start the upstream

This is a child module of the Clever Maven reactor. Open the repository root `pom.xml` in IntelliJ IDEA or VS Code's Maven extension to import it with the rest of the project and discover `BenchmarkApplication.main`.

From the repository root, with JDK 25 and Maven installed:

```sh
mvn -pl examples/mcp-benchmark-server -am verify
java -jar examples/mcp-benchmark-server/target/mcp-benchmark-server-0.3.42-SNAPSHOT.jar
```

The default listener is `127.0.0.1:18081`; the MCP endpoint is `/mcp`. For containers, build the JAR first, then build and push an image reachable by the test cluster:

```sh
docker build -t YOUR_REGISTRY/clever-mcp-benchmark:YOUR_TAG examples/mcp-benchmark-server
docker push YOUR_REGISTRY/clever-mcp-benchmark:YOUR_TAG
```

Set that image in `k8s-upstream.yaml` and apply the file in a **dedicated test namespace**. It creates one upstream replica and an internal ClusterIP service, with requests and limits of 2 CPU / 2 GiB. The manifest overrides the local-only default with `SERVER_ADDRESS=0.0.0.0` so the service is reachable inside that network. Run the Clever gateway separately with the same 2 CPU / 2 GiB requests and limits, using a Zulu JDK 25 JVM image. Use a separate load-generator environment with enough capacity; capture pod placement and actual CPU, throttling, memory and node utilization for all three components.

Configure the gateway's private-upstream allowlist for the exact service name, for example `CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS=clever-mcp-benchmark-upstream.YOUR_NAMESPACE.svc.cluster.local`. Configure trusted TLS on the gateway for the hostname used by the client. Register `http://clever-mcp-benchmark-upstream.YOUR_NAMESPACE.svc.cluster.local:18081/mcp` as a Streamable HTTP gateway through Clever's management API or console. Wait until its four tools appear in Clever's `tools/list`. The upstream and gateway must use the same protocol revision; the gateway authentication token below is an explicitly provisioned **test** credential.

For a local run, both processes can share loopback. Allowlist `127.0.0.1` and register `http://127.0.0.1:18081/mcp`. A local run is useful for functional checks but is not equivalent to the separately resourced k3s measurement.

## Run the load driver

The `benchmark/` directory contains the diagnostic driver's source and its dependencies so this example remains runnable even on branches with older benchmark scripts. Install the Python dependencies on the load generator:

```sh
python3 -m venv .venv
. .venv/bin/activate
python -m pip install -r examples/mcp-benchmark-server/benchmark/requirements.txt
```

Put the test token in `CLEVER_MCP_BENCH_TOKEN`; the driver does not write it into its output. The following runs **only the immediate scenario**, one protocol at a time. The exact approved host must match the URL; omit `--approved-host` for loopback. Run HTTP/1.1 and HTTP/2 as cleartext on the isolated test network; use certificate-verified TLS for HTTP/3. The HTTP/2 driver uses h2c prior knowledge, and the gateway must have `CLEVER_H2C_ENABLED=true`.

Configure `CLEVER_TCP_TLS_ENABLED=false`, `CLEVER_H2C_ENABLED=true`, `CLEVER_HTTP3_ENABLED=true`, and a certificate/key for HTTP/3. Unless explicitly overridden, `CLEVER_HTTP3_PORT` follows `CLEVER_PORT`. One gateway process then serves cleartext HTTP/1.1 and h2c on TCP and HTTP/3 with TLS on UDP at the same port number. TCP TLS remains enabled by default when a certificate/key is configured. Do not interpret the differences as protocol-only comparisons, because HTTP/3 includes TLS costs while the other two do not.

After registering the demo upstream, the following opt-in smoke checks all three protocols on the same port using a small number of requests. It requires the benchmark dependencies, the test token, and a CA file matching the HTTP/3 certificate:

```sh
export CLEVER_MCP_SAME_PORT_SMOKE=1
export CLEVER_MCP_SAME_PORT_HOST='gateway.example.test'
export CLEVER_MCP_SAME_PORT_PORT=6011
export CLEVER_MCP_SAME_PORT_CA='/path/to/test-ca.pem'
python -m unittest discover -v -s examples/mcp-benchmark-server/benchmark/tests -p test_same_port_e2e.py
```

This is a functional smoke, not a performance acceptance run. The `immediate` Tool is used by default; override it with `CLEVER_MCP_SAME_PORT_TOOL` if needed.

```sh
export CLEVER_MCP_BENCH_TOKEN='YOUR_TEST_TOKEN'
export CLEVER_BENCH_HOST='gateway.example.test'
mkdir -p benchmark-results

for protocol in h1 h2; do
  python examples/mcp-benchmark-server/benchmark/benchmark_mcp_protocols.py \
    --url "http://${CLEVER_BENCH_HOST}:6011/mcp" --approved-host "${CLEVER_BENCH_HOST}" \
    --protocol "$protocol" --method tools/call --tool immediate \
    --warmup 2000 --requests 500000 --concurrency 16 --processes 4 \
    --raw-out "benchmark-results/${protocol}-immediate.samples.gz" \
    > "benchmark-results/${protocol}-immediate.json" || break
done

export CLEVER_BENCH_CA='/path/to/test-ca.pem'
python examples/mcp-benchmark-server/benchmark/benchmark_mcp_protocols.py \
  --url "https://${CLEVER_BENCH_HOST}:6011/mcp" --approved-host "${CLEVER_BENCH_HOST}" \
  --ca-file "${CLEVER_BENCH_CA}" --protocol h3 --method tools/call --tool immediate \
  --warmup 2000 --requests 500000 --concurrency 16 --processes 4 \
  --raw-out benchmark-results/h3-immediate.samples.gz > benchmark-results/h3-immediate.json
```

Choose the actual gateway port; HTTP/3 uses UDP, while HTTP/1.1 and HTTP/2 use TCP. The driver verifies TLS certificates when TLS is used, the negotiated HTTP version or `h3` ALPN, response content and JSON-RPC IDs. It reports successful requests per second, mean, P95/P99/P99.9, error counts and failed-request latency separately. Signed per-request nanoseconds and their SHA-256 are saved when `--raw-out` is used. The driver is closed-loop and permits at most 64 total concurrent workers. `--processes` defaults to 1; when greater than 1, requests, warmups and concurrency are divided across processes, which finish warming before a shared start. Multiprocess samples are ordered by process and then local request ID. The reported client CPU percentage uses 100% for one logical CPU and includes only the measured client processes. Independently verify client CPU quota and throttling and confirm that the generator has spare capacity before interpreting throughput. Failed requests are excluded from successful-request latency percentiles but included in elapsed measurement time.

In multiprocess mode, `client.process_peak_rss_kib` is the lifetime high-water RSS of each client process, including setup and warmup. If `--pid` is supplied, `resources_by_process` contains each worker's separate samples of that PID; these overlapping observations must not be added together.

Before running any sleep scenario, verify that **each** immediate run completed 500,000 requests with zero errors and a gateway-local mean below 2 ms, that neither service was CPU-throttled, and that the load generator had capacity. The per-protocol `clever_transport_duration_seconds` summary with `phase="request_local"` provides a diagnostic mean: divide the measurement-interval `_sum` delta by the corresponding `_count` delta. Its request-local interval excludes that request's observed upstream wait, but starts after request headers have been decoded and therefore does not include all protocol and TLS/QUIC processing. Additional evidence covering that omitted gateway work is required to establish the full gate; the exact definition and limits are in [Gateway metrics](../../docs/GATEWAY_METRICS.md). The example commands above include warmup within the driver process, so an external metric scrape around the whole command also includes warmup. To isolate the measurement, first run a separate 2,000-request warmup, scrape the metrics, then run 500,000 requests with `--warmup 0` and scrape again; record that the driver reconnected between runs. Capture an idle-bounded interval and account for any other requests, including metrics scrapes, on the same protocol. For example, scrape over HTTP/2 while measuring HTTP/1, and over HTTP/1 while measuring HTTP/2 or HTTP/3. The driver's raw samples measure end-to-end client latency and cannot establish this gateway-only gate. Prometheus summary quantiles cover a rolling window rather than the entire benchmark; do not describe them as whole-run percentiles. Only after that gate passes, repeat the same command with `--tool sleep_1ms`, `sleep_5ms`, then `sleep_10ms`, using distinct output names. For `tools/list`, use `--method tools/list` and omit `--tool`.

Record the exact Clever commit and JAR checksum, demo source and image digests, Java/Python dependency versions, client and server limits, placement, TLS/protocol settings, warmup, concurrency, raw sample checksums, timing and error definitions alongside the results. Repeat runs and use a fixed-arrival-rate workload before drawing capacity conclusions. These scripts reproduce a diagnostic workload; they do not establish a GA comparison with a different mixed workload.

Run the driver's fast checks with:

```sh
python -m unittest discover -s examples/mcp-benchmark-server/benchmark/tests
```
