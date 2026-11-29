# Clever MCP benchmark example

This directory contains the Spring AI upstream and the three-protocol load driver used for Clever's MCP diagnostics. It is a test fixture, not a production MCP server. The upstream uses Spring AI 2.1.0, MCP `2026-07-28` modern Streamable HTTP and Java 25 virtual threads. Its four no-argument tools return `ok`:

| Tool | Work |
| --- | --- |
| `immediate` | CPU/memory work without a simulated wait |
| `sleep_1ms` | `Thread.sleep(1)` on a virtual thread |
| `sleep_5ms` | `Thread.sleep(5)` on a virtual thread |
| `sleep_10ms` | `Thread.sleep(10)` on a virtual thread |

The wait is a minimum rather than an exact service time. Each tool fails if it runs on a platform thread. `GET /benchmark/invocations` counts entries into each tool, including failed calls. `GET /benchmark/tool-duration-nanos` returns cumulative execution time inside each tool, including failed calls and simulated sleep. Divide the difference in duration by the difference in invocation count over an idle-bounded measurement interval to estimate mean tool execution time. It does not include Spring AI protocol processing, network transit, or socket writes. `GET /benchmark/http-dispatch` reports a fixed count and duration for the servlet filter chain handling `POST /mcp`, plus the number that started asynchronous processing; this interval is not a final socket-write time, and an asynchronous dispatch can continue after the filter returns. `/actuator/prometheus` exposes Micrometer JVM heap, non-heap, buffer-pool, GC, thread, and process metrics. The endpoints use only fixed fields and tool names, reset on restart, and their instrumentation overhead is part of the measured work. Spring AI's MCP endpoint and the diagnostic endpoints are unauthenticated: isolate this fixture in a test network and do not expose it publicly.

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

Set that image in `k8s-upstream.yaml` and apply the file in a **dedicated test namespace**. It creates two upstream replicas behind an internal ClusterIP service, each with requests and limits of 2 CPU / 2 GiB. Both the example image and the Clever JVM gateway use GraalVM JDK 25 and ZGC with `-Xms1300m -Xmx1300m`; the gateway launcher settings are `CLEVER_JVM_GC=ZGC`, `CLEVER_JVM_XMS=1300m`, and `CLEVER_JVM_XMX=1300m`. The manifest overrides the local-only default with `SERVER_ADDRESS=0.0.0.0` so the service is reachable inside that network. Run two Clever gateway replicas separately with the same 2 CPU / 2 GiB limits and a GraalVM JDK 25 JVM image. Use a separate load-generator environment with enough capacity; capture pod placement and actual CPU, throttling, heap, off-heap memory and node utilization for all four service pods. Scrape each upstream's `/actuator/prometheus` endpoint and each Clever pod's `/metrics` endpoint once per minute.

Configure the gateway's private-upstream allowlist for the exact service name, for example `CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS=clever-mcp-benchmark-upstream.YOUR_NAMESPACE.svc.cluster.local`. Configure trusted TLS on the gateway for the hostname used by the client. Register `http://clever-mcp-benchmark-upstream.YOUR_NAMESPACE.svc.cluster.local:18081/mcp` as a Streamable HTTP gateway through Clever's management API or console. Wait until its four tools appear in Clever's `tools/list`. The upstream and gateway must use the same protocol revision; the gateway authentication token below is an explicitly provisioned **test** credential.

For a local run, both processes can share loopback. Allowlist `127.0.0.1` and register `http://127.0.0.1:18081/mcp`. A local run is useful for functional checks but is not equivalent to the separately resourced k3s measurement.

## Run the load driver

Use the [Java benchmark module](../../benchmark/README.md) for new HTTP/1.1, h2c, and HTTP/3 measurements. It uses a shared workload runner for `tools/list` and `tools/call` and defaults to 15,000 warmup requests per method, a 5-second pause, and 500,000 measured requests. Keep gateway and upstream measurements alongside its client summary.

Configure `CLEVER_TCP_TLS_ENABLED=false`, `CLEVER_H2C_ENABLED=true`, `CLEVER_HTTP3_ENABLED=true`, and a TLS certificate/key for HTTP/3. By default the HTTP/3 UDP port follows `CLEVER_PORT`. HTTP/1.1 and h2c use TCP; HTTP/3 uses UDP and includes TLS costs.

The older Python driver in `benchmark/` remains available for reproducing historical runs and using its existing smoke tests. Use that same version and driver when comparing to its historical numbers. The Go driver below implements the separate fixed-rate soak workload.

### Fixed-rate HTTP/2 preflight

The separate Go driver sends concurrent `tools/list` and `tools/call` traffic through an h2c ClusterIP. Build it from `benchmark/h2-soak` with `go build -o /tmp/clever-mcp-h2-soak .` and run it from the isolated test network with the test token in `CLEVER_MCP_BENCH_TOKEN`.

```sh
/tmp/clever-mcp-h2-soak \
  --url "http://${CLEVER_BENCH_HOST}:6011/mcp" --approved-host "${CLEVER_BENCH_HOST}" \
  --connections 32 --warmup-per-method 15000 --duration-seconds 60 --list-qps 2000 --call-qps 2000
```

The driver warms `tools/list` and then `tools/call`, with four concurrent workers and 15,000 successful requests per method. It waits five seconds after both methods drain before starting the measurement clock. Warmup results are excluded from the measured windows. On fresh pods, Kubernetes readiness means the health route is serving. JIT compilation can still compete with request handling for the CPU quota. In the two-replica 4,000 QPS test, start with a 4-core load generator on a node separate from the gateways. Verify the actual client CPU and CFS throttling, Gateway readiness and restart counts, and the request rate at each replica. ClusterIP assigns each TCP connection to one backend, so the configured number of HTTP/2 transports and the observed split both matter. Compare JAR checksums, launch mode, JVM settings, and placement when comparing runs.

For a test of a code fix, build the packaged version from an empty build directory at the intended source revision. Pass that build's shaded JAR explicitly to the packaging tool, then check the installed JAR SHA-256 on each replica. If the build directory holds both a release JAR and a `-SNAPSHOT.jar`, their names and the archive's Git SHA cannot establish which includes the fix.

The first request of each warmup checks the endpoint and credential. A failed warmup prevents the measured run. Check that each JSONL window has matching scheduled, submitted, completed, and valid counts, and review scheduler lag separately from request latency. The driver distinguishes HTTP failures, correlated MCP errors, and transport errors without logging response bodies or credentials. Collect CPU throttling and liveness evidence during the run, and stop the preflight if a gateway loses readiness or restarts. Run `go test ./...` from `benchmark/h2-soak` to check the Go driver's warmup and error reporting.

Run the driver's fast checks with:

```sh
python -m unittest discover -s examples/mcp-benchmark-server/benchmark/tests
```
