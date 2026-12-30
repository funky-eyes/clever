# Gateway and Tool snapshot shadow mode

The experimental shadow mode periodically loads Gateway and Tool records from the configured JDBC data source into a bounded in-memory snapshot. It does not serve MCP requests, change authorization or dispatch checks, or reduce request-time database access. The operator must use an authoritative primary. Other storage backends without this optional capability operate normally when shadow mode is disabled; explicitly enabling it without the capability fails startup.

The settings can be supplied in `clever.properties`:

```properties
clever.snapshot.shadow.enabled=true
clever.snapshot.max.staleness.ms=5000
# clever.snapshot.refresh.interval.ms=5000
# clever.snapshot.outage.max.age.ms=3600000
```

The corresponding environment variables are `CLEVER_SNAPSHOT_SHADOW_ENABLED`, `CLEVER_SNAPSHOT_MAX_STALENESS_MS`, `CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS`, and `CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS`. Environment variables take precedence over properties. Shadow mode defaults to `false`. The normal maximum age defaults to 5,000 ms and is measured from the beginning of the last successful refresh. The target refresh interval also defaults to 5,000 ms. Explicit intervals must be positive whole milliseconds up to the normal maximum age. For a shorter maximum age the interval defaults to a quarter of that age. The scheduler [reserves time for the next load](CONFIGURATION.md) before expiry. The global outage limit defaults to one hour measured from the same successful refresh. Zero disables the extension.

The bounded age relies on the JVM monotonic clock and must not be treated as a proven wall-clock bound across host suspension. This mode holds decrypted Gateway configuration in process memory, as the current JDBC management reads already do; it does not log the records or credentials.
