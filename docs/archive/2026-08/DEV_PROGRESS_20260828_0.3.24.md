# Clever 0.3.24-dev checkpoint - 2026-08-28

## Scope

This checkpoint extends the 0.3.22/0.3.23 observability foundation into the JDBC storage and Netty network layers without introducing Micrometer or an OpenTelemetry SDK dependency.

## JDBC/Hikari runtime metrics

Added `JdbcMetricsDataSource`, a provider-side `DataSource` instrumentation boundary used by runtime JDBC Store modules.

- connection acquisition success/error counters and latency histogram;
- statement success/error counters and latency histograms;
- SQL is classified only into fixed families: `select`, `insert`, `update`, `delete`, `merge`, `call`, `ddl`, `other`;
- SQL text, table names and bind values are never used as metric labels or retained by the instrumentation layer;
- `Connection`/`Statement` standard `unwrap` semantics remain available for provider-specific access;
- `Statement.getConnection()` returns the instrumented connection rather than accidentally escaping to the raw pool;
- bootstrap dialect detection and schema migration deliberately keep using the raw Hikari pool so startup DDL does not distort runtime query metrics.

The built-in Hikari backend registers scrape-time gauges for active, idle, total and waiting connections through `HikariPoolMXBean`. Gauge failures are best-effort and cannot fail `/metrics`.

`StorageBackendProvider` now has an observability-aware default `open(...)` overload. Existing third-party providers can continue implementing the original two-argument method; the built-in JDBC provider opts into the metrics-aware overload.

## Netty metrics

Added a per-channel lifecycle probe and event-loop snapshot metrics.

Fixed channel kinds:

- `tcp` for accepted TCP/TLS/h2c connections;
- `http2_stream` for multiplexed HTTP/2 child channels;
- `quic` for QUIC connections;
- `http3_stream` for HTTP/3 request streams.

For each kind Clever exposes opened/closed/active/exception metrics. Boss and worker event-loop snapshots export executor counts and pending task counts. Labels are fixed internal values and never contain remote addresses, connection IDs, stream IDs or request paths.

The pending-task probe uses Netty 4.2.17's public `EventExecutorGroup` iteration and `SingleThreadEventExecutor.pendingTasks()` API.

## Prometheus families added

- `clever_jdbc_connection_acquires_total{outcome}`;
- `clever_jdbc_connection_acquire_duration_seconds`;
- `clever_jdbc_statements_total{operation,outcome}`;
- `clever_jdbc_statement_duration_seconds{operation}`;
- `clever_jdbc_pool_active_connections`;
- `clever_jdbc_pool_idle_connections`;
- `clever_jdbc_pool_total_connections`;
- `clever_jdbc_pool_pending_threads`;
- `clever_netty_channels_opened_total{kind}`;
- `clever_netty_channels_closed_total{kind}`;
- `clever_netty_channel_exceptions_total{kind}`;
- `clever_netty_channels_active{kind}`;
- `clever_netty_event_loop_threads{group}`;
- `clever_netty_event_loop_pending_tasks{group}`.

## Tests/source checks added

- `JdbcMetricsDataSourceTest` validates low-cardinality SQL classification, standard connection retention and absence of SQL/bind values in exposition;
- `PlatformRuntimeMetricsTest` now covers JDBC/Hikari/Netty exposition;
- `NettyChannelMetricsHandlerTest` covers open/active/close channel lifecycle using Netty `EmbeddedChannel`.

## Verification performed in this environment

The environment still has JDK 21 but no Maven executable or complete Maven dependency cache, so a full reactor/JUnit run cannot be claimed.

Performed instead:

- pure-JDK compilation of `PlatformRuntimeMetrics` + `JdbcMetricsDataSource`: PASS, 0 errors;
- executable fake-DataSource/JDBC + Prometheus smoke harness: PASS;
- storage provider/backend compilation against project sources plus temporary Hikari/Jackson type stubs: PASS, 0 errors;
- Netty 4.2.17 public API contract for iterable event-loop executors and `pendingTasks()` checked against current official API documentation;
- full POM/source/archive checks are performed before publication.

Temporary stubs/harnesses remain under `/tmp` and are not part of the checkpoint.

## Still incomplete

- full Maven reactor/JUnit execution;
- real Hikari/MySQL load and pool-exhaustion validation;
- event-loop utilization/busy-time metrics beyond queue depth;
- socket/transport byte counters and TLS/QUIC handshake metrics;
- audit retention/archival and authentication/security-event audit policy;
- real MySQL/native-image/HTTP2/HTTP3 release gates.
