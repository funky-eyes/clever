# Clever benchmark

See the [MCP and LLM benchmark report](../docs/benchmarks/README.md) for throughput and latency comparisons, test conditions and data sources.

Use this Java module for new Clever MCP performance measurements. It runs on GraalVM JDK 25 and uses Apache HttpClient Async for cleartext HTTP/1.1 and h2c prior knowledge, and Netty QUIC for certificate-verified HTTP/3. The [Spring AI fixture](../examples/mcp-benchmark-server/README.md) provides the synthetic tools and upstream counters.

## Gateway JVM configuration

For new Clever Gateway JVM benchmarks, default to G1 on GraalVM JDK 25. Use `-Xmx1300m` and omit `-Xms`, as in the [G1 and ZGC retest](../docs/benchmarks/README.md#clever-g1-zgc-xmx). Start the Gateway process with these flags.

```sh
java --enable-native-access=ALL-UNNAMED -XX:+UseG1GC -Xmx1300m \
  -jar /path/to/clever-core.jar
```

Record the effective Gateway collector and heap settings with the results. Use the recorded settings when reproducing a published run.

## Build and run

```sh
mvn -pl benchmark -am package
java -jar benchmark/target/clever-benchmark.jar --help
```

Keep the JAR and its sibling `lib/` directory together when copying the build to a load-generator host. For HTTP/3, grant JVM native access to the bundled Quiche binding with `--enable-native-access=ALL-UNNAMED`.

Set `CLEVER_MCP_BENCH_TOKEN` in the load-generator environment. Use a test credential and an isolated test endpoint. For k3s, run from a separate load pod and point HTTP/3 at a UDP listener. The certificate must cover the host in the URL. The k3s Service DNS name is suitable for internal runs.

```bash
export BENCH_HOST='gateway.example.test'
export BENCH_PORT=6011
export BENCH_CA='/path/to/test-ca.pem'
RESULTS=$(mktemp -d benchmark-results.XXXXXX)

for protocol in h1 h2 h3; do
  scheme=http
  tls_args=()
  if [ "$protocol" = h3 ]; then
    scheme=https
    tls_args=(--ca-file "$BENCH_CA")
  fi
  for method in list call; do
    java --enable-native-access=ALL-UNNAMED -jar benchmark/target/clever-benchmark.jar \
      --url "$scheme://$BENCH_HOST:$BENCH_PORT/mcp" --approved-host "$BENCH_HOST" \
      --protocol "$protocol" --scenario mcp --method "tools/$method" --tool immediate \
      --concurrency 4 --warmup-per-method 15000 --settle-seconds 5 --requests 500000 \
      "${tls_args[@]}" --raw-out "$RESULTS/$protocol-$method.samples.gz" \
      > "$RESULTS/$protocol-$method.json" || exit
  done
done
```

Each invocation warms up `tools/list` and `tools/call`, waits five seconds, then measures one method. Each closed-loop worker allows one request in flight and owns one connection. Warmup and measurement reuse the same client. Use the same benchmark artifact, concurrency, warmup, topology, and JVM settings in A/B runs. Historical Python and Java runs used different client implementations.

The client checks the response HTTP version, content type, JSON-RPC ID, and result. The JSON summary includes successful QPS, failures by category, mean/P50/P95/P99/P99.9 for successful responses, failed-request latency, mean load-generator CPU cores, and the client and Java versions. Use gateway and upstream cgroup or Prometheus data alongside the client summary for CPU, memory and throttling. The optional gzip file records signed little-endian 64-bit nanoseconds in request ID order. Its SHA-256 is in the summary. Warmup errors stop the run before measurement. Failed requests or warmups return exit code 2.

## Interpreting a run

Record the gateway, upstream, and benchmark artifact checksums, JVM versions and settings, node placement, CPU and memory limits, and the corresponding upstream invocation deltas. Confirm spare load-generator capacity, zero request errors, and the gateway and upstream CFS counters before treating a 500,000-request immediate scenario as capacity evidence.

The gateway's `request_local` mean is the change in the transport phase sum divided by the change in its count. The existing immediate-scenario target is below 2 ms. The interval starts after decoded request headers and excludes observed upstream wait, so collect evidence for protocol decoding and TLS/QUIC work separately. Keep timed requests isolated from unrelated traffic and account for metrics scrapes in same-protocol counters. HTTP/3 includes TLS, whereas the H1 and h2c profiles use cleartext. See [Gateway metrics](../docs/GATEWAY_METRICS.md) for phase definitions.

## Adding a scenario

`BenchmarkRunner.Operation` accepts the worker index and request ID and returns either success or an error category. `BenchmarkRunner` handles worker scheduling, timing, CPU measurements, and sample export. `McpScenario` owns MCP request construction and response checks. Future scenarios can register their own method selection and supply their own transport while reusing the runner.
