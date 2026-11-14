# Clever

Clever is a Java-native MCP gateway project intended to replace the operational role of IBM ContextForge for deployments that want a Netty/JVM data plane and a stateless MCP `2026-07-28` protocol surface.

This is **checkpoint 0.1**, not the final compatibility release.

## Current architecture

```text
TCP accept
  -> 1 Netty boss event loop
  -> CPU * 2 Netty worker event loops
  -> HTTP/1.1 codec or HTTP/2 multiplex (ALPN)
  -> parse method/path/headers/body and perform route lookup on I/O thread
  -> immutable GatewayRequest copy
  -> Java virtual-thread-per-task business executor
  -> route handler / MCP handler
  -> return response on originating Netty event loop

UDP/QUIC
  -> Netty HTTP/3
  -> same immutable GatewayRequest + Router + virtual-thread business layer
```

Transport selection is runtime-ordered as requested:

1. `io_uring` when Linux and Netty reports it available;
2. `epoll` when Linux and available;
3. NIO fallback.

## Protocol stance

Clever intentionally targets MCP `2026-07-28` for the data plane instead of reproducing ContextForge v1.0.7's older session-oriented MCP transport. The modern revision removes the `initialize`/`notifications/initialized` handshake and `Mcp-Session-Id`; routing is exposed through `Mcp-Method` and `Mcp-Name` headers.

Checkpoint 0.1 already validates:

- `MCP-Protocol-Version: 2026-07-28`;
- `Mcp-Method` equals the JSON-RPC method;
- `Mcp-Name` equals `params.name` for `tools/call`;
- `server/discover`;
- JDBC-backed `tools/list`, `resources/list`, and `prompts/list` aggregation with MCP 2026-07-28 cache hints.
- `tools/call`, `resources/read`, and `prompts/get` route through durable Gateway bindings without Redis.
- MCP Tasks (`tasks/get`, `tasks/update`, `tasks/cancel`) use opaque Clever task IDs, JDBC routing/authorization bindings, and current-principal re-authorization.
- `subscriptions/listen` uses an ordered JDBC notification journal for multi-replica fan-out, including encrypted targeted resource/task events.

## Modules

- `dependencies`: Maven BOM for dependency management.
- `core`: Netty server, routing layer, virtual-thread execution layer, MCP data-plane core.
- `console`: React + Vite + TypeScript frontend built by `frontend-maven-plugin`.

The console's compiled assets are **not committed under `core/src`**. `console` first produces a JAR containing only generated `static/**`; `core` unpacks those assets during `process-resources` into `core/target/classes/static`.

## Frontend toolchain pinned at checkpoint time

- Node `v26.7.0`
- TypeScript `7.0.2`
- Vite `8.2.2`
- React `19.2.8`
- `frontend-maven-plugin` `2.0.2`

## Build

```bash
mvn clean package
java -jar core/target/clever-core-0.1.0-SNAPSHOT.jar
```

TLS + HTTP/2 ALPN:

```bash
export CLEVER_TLS_CERT=/path/server.crt
export CLEVER_TLS_KEY=/path/server.key
export CLEVER_PORT=8443
java -jar core/target/clever-core-0.1.0-SNAPSHOT.jar
```

HTTP/3 uses UDP `8443` by default and is enabled when a certificate/key is configured. It can be controlled with `CLEVER_HTTP3_ENABLED` and `CLEVER_HTTP3_PORT`.

Native image (GraalVM with `native-image` installed):

```bash
mvn -Pnative clean package
```

Native-image verification and native transport behavior are explicitly still pending in checkpoint 0.1; see `CHECKPOINT.md`.
