# Gateway and Tool snapshot shadow mode

The experimental shadow mode periodically loads Gateway and Tool records from the configured JDBC data source into a bounded in-memory snapshot. It does not serve MCP requests, change authorization or dispatch checks, or reduce request-time database access. The operator must use an authoritative primary. Other storage backends without this optional capability operate normally when shadow mode is disabled; explicitly enabling it without the capability fails startup.

The settings can be supplied in `clever.properties`:

```properties
clever.snapshot.shadow.enabled=true
clever.snapshot.max.staleness.ms=5000
```

The corresponding environment variables are `CLEVER_SNAPSHOT_SHADOW_ENABLED` and `CLEVER_SNAPSHOT_MAX_STALENESS_MS`; an environment variable takes precedence over its properties value. Shadow mode defaults to `false`. Maximum staleness is an integer of at least 2 milliseconds measured from the beginning of a refresh and defaults to `5000`; the refresh interval is one quarter of that age. Invalid values fail startup. The snapshot becomes unavailable on expiry or refresh failure beyond the age limit; in shadow mode this does not affect request handling.

The bounded age relies on the JVM monotonic clock and must not be treated as a proven wall-clock bound across host suspension. This mode holds decrypted Gateway configuration in process memory, as the current JDBC management reads already do; it does not log the records or credentials.
