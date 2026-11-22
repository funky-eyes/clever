# MCP benchmark upstream

This test-only Spring AI 2.1.0 server implements MCP `2026-07-28` using the modern WebMVC transport. It exposes four no-argument tools: `immediate`, `sleep_1ms`, `sleep_5ms`, and `sleep_10ms`. Every tool checks that it is executing on a virtual thread; an incorrect threading setup produces a tool error instead of a misleading successful measurement.

Build and run with GraalVM JDK 25:

```sh
mvn -f examples/mcp-benchmark-server/pom.xml verify
java -jar examples/mcp-benchmark-server/target/mcp-benchmark-server-1.0.0.jar
```

The listener defaults to `127.0.0.1:18081` and does not implement authentication. Run it only in an isolated test environment, such as a private k3s Pod shared with the benchmark gateway. Do not expose it publicly or use it as a production MCP server. Sleep values model a minimum wait, not a precise service time; scheduler delays and the server's resource limits must be recorded with benchmark results. `GET /benchmark/invocations` returns per-tool invocation counters, incremented at tool entry, including calls which later fail; counters are in-memory and reset on restart. Counter updates are part of the measured server work.
