# Clever 0.3.21-dev checkpoint - 2026-08-28

## Scope

This checkpoint freezes the first OAuth runtime observability pass on top of the RFC 8693 multi-replica token-exchange cache delivered in 0.3.20-dev.

It also restores README/storage/baseline documentation that had accidentally regressed to the 0.3.18 text while the source tree itself remained on the 0.3.20+ code line.

## Implemented in this pass

### Low-cardinality OAuth runtime metrics

Added `OAuthRuntimeMetrics`, using in-process `LongAdder` counters with deliberately no gateway, user, token, audience, endpoint, or other tenant/credential labels.

Current token-exchange counters cover:

- access-token resolution requests;
- L1 cache hits and misses;
- local single-flight waits;
- negative-cache hits;
- durable L2 cache hits;
- distributed lease acquisition and contention;
- successful and failed RFC 8693 exchanges;
- cache-scope invalidation;
- upstream 401 fresh-exchange retries;
- second-401 failures after a fresh exchange.

### Prometheus endpoint

Added `GET /metrics` in `MetricsApi` using Prometheus text exposition format.

The endpoint is protected by the existing `admin.overview` permission for this first pass rather than silently widening the RBAC catalog.

### Shared metrics instance across the runtime

`CleverApplication` now constructs one `OAuthRuntimeMetrics` instance and passes the same instance into `GatewayOAuthTokenProvider` and `McpUpstreamClient`. This ensures cache, exchange, and upstream retry counters belong to one process-wide runtime view rather than separate provider-local metric objects.

`McpUpstreamClient` gained a constructor accepting the already-created `GatewayOAuthTokenProvider`, avoiding a second OAuth runtime instance.

## Security/operational properties

- metrics carry no raw subject JWT, OAuth access token, refresh token, client secret, user ID, gateway ID, audience, or endpoint label;
- the current counters therefore have bounded cardinality independent of tenant count;
- `/metrics` is not anonymous by default in this checkpoint;
- metrics are process-local counters; durable/global aggregation is intentionally delegated to the Prometheus scraper/monitoring layer rather than JDBC.

## Verification performed in this environment

The current environment has JDK 21 but still has no Maven executable/wrapper dependency cache, so a full reactor cannot be claimed.

Performed:

- `OAuthRuntimeMetrics`, `GatewayOAuthTokenExchangeCache`, and `GatewayOAuthTokenProvider` direct JDK 21 compilation against the previously prepared project/stub classpath: PASS, 0 errors.
- `McpUpstreamClient` was compiled in the same direct-validation pass before the missing unrelated management/routing classes prevented `MetricsApi` from being compiled in that minimal classpath.
- the existing 0.3.20 JDBC token-exchange persistence code is unchanged by this pass.
- all Maven POM XML parsing remains a release gate check; full Maven/JUnit integration remains unavailable in this environment.

## Not yet complete

Observability is only at the first OAuth/token-exchange stage. Still missing or incomplete:

- dedicated unit/integration tests for `/metrics` and every counter transition;
- metrics for authorization-code, DCR/CIMD, PRM discovery, MCP request classes, tasks, subscriptions, A2A, REST tools, registry operations, and storage latency/errors;
- histograms/timers and JVM/Netty/storage operational metrics;
- OpenTelemetry traces and richer audit/telemetry parity with ContextForge;
- optional unauthenticated/internal-network scrape policy if desired operationally;
- full Maven reactor, real MySQL, real RFC 8693 IdP interoperability, native-image and HTTP/2/HTTP/3 release gates.
