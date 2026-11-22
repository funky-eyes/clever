# Clever MCP benchmark example

This directory contains the Spring AI upstream and the three-protocol load driver used for Clever's MCP diagnostics. It is a test fixture, not a production MCP server. The upstream uses Spring AI 2.1.0, MCP `2026-07-28` modern Streamable HTTP and Java 25 virtual threads. Its four no-argument tools return `ok`:

| Tool | Work |
| --- | --- |
| `immediate` | CPU/memory work without a simulated wait |
| `sleep_1ms` | `Thread.sleep(1)` on a virtual thread |
| `sleep_5ms` | `Thread.sleep(5)` on a virtual thread |
| `sleep_10ms` | `Thread.sleep(10)` on a virtual thread |

The wait is a minimum rather than an exact service time. Each tool fails if it runs on a platform thread. `GET /benchmark/invocations` counts entries into each tool, including failed calls; counters reset at restart and their overhead is part of the measured work. Spring AI's MCP endpoint and the diagnostic endpoint are unauthenticated: isolate this fixture in a test network and do not expose it publicly.

## Build and start the upstream

From the repository root, with JDK 25 and Maven installed:

```sh
mvn -f examples/mcp-benchmark-server/pom.xml verify
java -jar examples/mcp-benchmark-server/target/mcp-benchmark-server-1.0.0.jar
```

The default listener is `127.0.0.1:18081`; the MCP endpoint is `/mcp`. For containers, build the JAR first, then build and push an image reachable by the test cluster:

```sh
docker build -t YOUR_REGISTRY/clever-mcp-benchmark:YOUR_TAG examples/mcp-benchmark-server
docker push YOUR_REGISTRY/clever-mcp-benchmark:YOUR_TAG
```

Set that image in `k8s-upstream.yaml` and apply the file in a **dedicated test namespace**. It creates one upstream replica and an internal ClusterIP service, with requests and limits of 2 CPU / 2 GiB. `SERVER_ADDRESS=0.0.0.0` makes the service reachable inside that network. Run the Clever gateway separately with the same 2 CPU / 2 GiB requests and limits, using a Zulu JDK 25 JVM image. Use a separate load-generator environment with enough capacity; capture pod placement and actual CPU, throttling, memory and node utilization for all three components.

Configure the gateway's private-upstream allowlist for the exact service name, for example `CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS=clever-mcp-benchmark-upstream.YOUR_NAMESPACE.svc.cluster.local`. Configure trusted TLS on the gateway for the hostname used by the client. Register `http://clever-mcp-benchmark-upstream.YOUR_NAMESPACE.svc.cluster.local:18081/mcp` as a Streamable HTTP gateway through Clever's management API or console. Wait until its four tools appear in Clever's `tools/list`. The upstream and gateway must use the same protocol revision; the gateway authentication token below is an explicitly provisioned **test** credential.

For a local run, both processes can share loopback; allowlist `127.0.0.1` and register `http://127.0.0.1:18081/mcp`. A local run is useful for functional checks but is not equivalent to the separately resourced k3s measurement.

## Run the load driver

The `benchmark/` directory contains the diagnostic driver's source and its dependencies so this example remains runnable even on branches with older benchmark scripts. Install the Python dependencies on the load generator:

```sh
python3 -m venv .venv
. .venv/bin/activate
python -m pip install -r examples/mcp-benchmark-server/benchmark/requirements.txt
```

Use a certificate whose name matches the gateway URL and a CA file that verifies it. Put the test token in `CLEVER_MCP_BENCH_TOKEN`; the driver does not write the token into its output. The following runs **only the immediate scenario**, one protocol at a time. The exact approved host must match the URL; omit `--approved-host` for loopback.

```sh
export CLEVER_MCP_BENCH_TOKEN='YOUR_TEST_TOKEN'
export CLEVER_BENCH_HOST='gateway.example.test'
export CLEVER_BENCH_CA='/path/to/test-ca.pem'
mkdir -p benchmark-results

for protocol in h1 h2 h3; do
  python examples/mcp-benchmark-server/benchmark/benchmark_mcp_protocols.py \
    --url "https://${CLEVER_BENCH_HOST}:8443/mcp" \
    --approved-host "${CLEVER_BENCH_HOST}" --ca-file "${CLEVER_BENCH_CA}" \
    --protocol "$protocol" --method tools/call --tool immediate \
    --warmup 2000 --requests 500000 --concurrency 16 \
    --raw-out "benchmark-results/${protocol}-immediate.samples.gz" \
    > "benchmark-results/${protocol}-immediate.json" || break
done
```

Choose the actual gateway port; HTTP/3 uses UDP, while HTTP/1.1 and HTTP/2 use TCP. The driver verifies certificates, HTTP version or `h3` ALPN, response content and JSON-RPC IDs. It reports successful requests per second, mean, P95/P99/P99.9, error counts and failed-request latency separately. Signed per-request nanoseconds and their SHA-256 are saved when `--raw-out` is used. The driver is closed-loop, single-process, and permits at most 64 concurrent workers; verify that the load generator is not saturated before interpreting throughput. Failed requests are excluded from successful-request latency percentiles but included in elapsed measurement time.

Before running any sleep scenario, verify that **each** immediate run completed 500,000 requests with zero errors and an end-to-end mean RT below 2 ms, that neither service was CPU-throttled, and that the load generator had capacity. For a mean near 2 ms, recompute from the raw nanosecond samples rather than relying on the rounded JSON value. Only after that gate passes, repeat the same command with `--tool sleep_1ms`, `sleep_5ms`, then `sleep_10ms`, using distinct output names. For `tools/list`, use `--method tools/list` and omit `--tool`.

Record the exact Clever commit and JAR checksum, demo source and image digests, Java/Python dependency versions, client and server limits, placement, TLS/protocol settings, warmup, concurrency, raw sample checksums, timing and error definitions alongside the results. Repeat runs and use a fixed-arrival-rate workload before drawing capacity conclusions. These scripts reproduce a diagnostic workload; they do not establish a GA comparison with a different mixed workload.

Run the driver's fast checks with:

```sh
python -m unittest discover -s examples/mcp-benchmark-server/benchmark/tests
```
