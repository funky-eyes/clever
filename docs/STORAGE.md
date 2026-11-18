# Clever storage backends

Clever core depends on store interfaces and opens persistence through `StorageBackendProvider`.
The built-in backend is JDBC; additional backends can be supplied with Java `ServiceLoader` without
changing MCP, authentication, management, or Virtual Server services.

## PostgreSQL (preferred JVM GA production backend)

For the initial JVM GA deployment, use a real PostgreSQL server, not the
zero-configuration development H2 file. The distributed `bin/clever` launcher also defaults to PostgreSQL
(`localhost:5432/clever`) even before a private `conf/clever.env` is
installed. The example selects the same PostgreSQL profile; copy it
to a private `conf/clever.env` and provide a real database URL and
operator-managed password or secrets provider.

```sh
export CLEVER_STORAGE_BACKEND=jdbc
export CLEVER_DB_DIALECT=postgresql
export CLEVER_DB_URL='jdbc:postgresql://127.0.0.1:5432/clever'
export CLEVER_DB_USER=clever
export CLEVER_DB_PASSWORD='set-via-secret-manager'
```

PostgreSQL JDBC is already inside the Clever shaded JVM JAR; `libs/`
may stay empty, and the JVM launcher then keeps `java -jar`. Actual
PostgreSQL readiness, TLS/database permissions, migrations, backup/restore
and load/soak must still be verified against a frozen release candidate.

## MySQL (optional compatible backend)

```bash
export CLEVER_STORAGE_BACKEND=jdbc
export CLEVER_DB_DIALECT=mysql
export CLEVER_DB_URL='jdbc:mysql://127.0.0.1:3306/clever?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC'
export CLEVER_DB_USER=clever
export CLEVER_DB_PASSWORD='replace-me'
```

The schema avoids database-specific upsert syntax and long `utf8mb4` unique indexes. Protocol keys
that can exceed InnoDB index limits use SHA-256 stable-key columns plus application-level original-value
verification. Virtual Server associations are stored in the provider-neutral `clever_server_entity` table
and are not foreign-keyed to the federated Gateway snapshot tables.

A real MySQL smoke test can be enabled with:

```bash
export CLEVER_TEST_MYSQL_URL='jdbc:mysql://127.0.0.1:3306/clever_test?serverTimezone=UTC'
export CLEVER_TEST_MYSQL_USER=clever
export CLEVER_TEST_MYSQL_PASSWORD='replace-me'
mvn -pl core -Dtest=JdbcCrossDatabaseIntegrationTest#mysqlSchemaAndGeneratedKeysWhenConfigured test
```

The test database must be disposable because schema migrations are applied to it.


## OAuth token-exchange cache

The OAuth JDBC module optionally acts as a multi-replica RFC 8693 cache backend. `clever_oauth_exchange_token`
stores only SHA-256 lookup keys plus AES-GCM-encrypted exchanged access tokens; raw subject JWTs and OAuth client
secrets are not persisted as cache keys. `clever_oauth_exchange_lease` provides distributed single-flight ownership.
Fenced writes require the same unexpired lease owner, and scope invalidation deletes leases before tokens so a slow
replica cannot republish a credential after an upstream 401. Expired rows are cleaned opportunistically by the OAuth
runtime. If an OAuth backend does not implement this optional capability, token exchange remains functional with the
bounded process-local cache and does not require Redis.

## Concurrent startup and schema migrations

Clever instances using PostgreSQL or MySQL coordinate schema bootstrap with a
session-level database lock. The lock covers migration history initialization,
downgrade checks and every pending migration; startup fails if it cannot acquire
the lock within the bounded wait. PostgreSQL uses one lock key per database,
so Clever installations in different schemas of that database may wait for one
another. MySQL uses one lock name per database server, so different Clever
databases on that server may also wait for one another.
H2 coordination is limited to callers within the same JVM and does not provide
multi-node HA. These locks coordinate only Clever versions that implement this
protocol. Before a mixed-version rollout, complete any schema migrations with
one upgraded instance before starting other instances; do not assume an older
binary will participate in the lock or can safely read a newer schema.

## PostgreSQL

PostgreSQL 16 is exercised by the current [Storage Matrix](../.github/workflows/storage-matrix.yml) together with MySQL 8.4. This is **automated acceptance coverage**, not certification of every PostgreSQL deployment or workload; verify the exact candidate and upgrade path before declaring production readiness.

## Development H2

The zero-configuration **development** URL still uses H2 in MySQL
compatibility mode for existing test coverage. This does **not** select
MySQL as a recommended production database. The packaged GA environment
template explicitly selects PostgreSQL. H2 is not supported for multi-node
production deployments; both real PostgreSQL and optional MySQL have
separate integration tests.

## Observability and audit note

Runtime metrics are process-local and exported through the RBAC-protected `/metrics` Prometheus endpoint. They intentionally do not persist tenant/token dimensions into JDBC; durable token-exchange cache state remains separate from observability aggregation. Platform metrics include bounded HTTP/MCP/upstream/A2A/task/subscription/executor/JVM families in addition to OAuth token-exchange counters. Runtime JDBC stores receive a provider-neutral instrumented `DataSource` that measures connection acquisition and statement execution while classifying SQL only into fixed operation families; SQL text, table names and bind values are never retained. The built-in Hikari backend additionally exposes active/idle/total/pending pool gauges. Bootstrap dialect detection and schema migration use the raw pool so startup DDL does not pollute runtime query metrics.

Distributed traces are also process-local until exported and do not add a JDBC tracing table. The optional OTLP/HTTP JSON exporter uses a bounded in-memory queue; collector headers are configuration-only secrets and are never written to the audit store or metric labels. Trace/span IDs and low-cardinality protocol/route/status attributes are exported, while user/gateway/task identifiers, request bodies, response bodies, credentials and target URLs are excluded by the core span sanitizer. Export failure never changes database or business-request semantics.

Compliance audit records are durable in `clever_audit_trail`. JDBC provides bounded prepared-statement search by actor/action/resource/result/time and uses indexes on timestamp, actor+timestamp, resource+timestamp and action+timestamp. Audit context is recursively secret-redacted before append. Optional scheduled bounded audit retention and per-destination archive-receipt fencing are implemented; see [operations](OPERATIONS.md). Do not enable deletion without reviewing the target archive policy.


## Federated Task runtime ordering

Federated MCP Task routing state stores the upstream Task `lastUpdatedAt` as the full-precision
`(upstream_updated_at_seconds, upstream_updated_at_nanos)` tuple. The older `upstream_updated_at` epoch-millisecond
column remains for migration compatibility, backfill, and rolling-upgrade fencing. Runtime comparison requires both
the compatibility millisecond clock and the full-precision tuple not to move backward; tuple-missing rows fall back to
the millisecond fence. The version is a provider-version fence, not a Clever wall-clock timestamp. Runtime `ttlMs` and
`pollIntervalMs` are allowed to change over a Task lifetime, so they are applied when the upstream version is equal
or newer and rejected when a strictly older Task snapshot arrives later.

Subscription polling owns a durable poll lease. While that lease is active, only its owner may advance shared Task
runtime state; an explicit `tasks/get` can still return its upstream response to the caller but cannot race the
subscription's notification/fingerprint transaction boundary. The poll owner does not pre-seed `next_poll_at`;
`completePoll` schedules from the final observed hint or the configured fallback interval. An explicit GET outside a
lease may only tighten an already-pending deadline, never push it later.

Rejected shared-state refreshes are exported as
`clever_task_runtime_observations_rejected_total{source="explicit|poll",reason="stale_version|active_lease|lease_lost"}`.
`stale_version` means the upstream snapshot is older than durable provider state; `active_lease` is an explicit GET
that arrived while a background poll owned the Task; `lease_lost` means a poll response arrived after its owner fence
was no longer valid. These reasons separate upstream ordering faults from expected contention and insufficient lease
duration.

Durable `TASK_UPDATED` delivery also re-checks the payload's upstream `lastUpdatedAt` against the persisted
`upstream_updated_at`. This is the final fence for a lease-steal race where an old poll owner entered journal
publication before noticing that a new owner had advanced the Task. A journal event is suppressed only when its
upstream version is strictly older; equal versions remain idempotently deliverable.

Suppressed stale Task journal events are counted by
`clever_subscription_stale_task_events_suppressed_total`. This is distinct from malformed-event drops: it is direct
evidence that concurrent poll owners produced durable observations in an order different from upstream
`lastUpdatedAt` ordering.

After a non-stale terminal `TASK_UPDATED` notification is successfully written to a listen stream, that Task ID is
removed from the stream's active polling set. Terminal Tasks therefore stop incurring authorization/lease lookups for
the rest of the subscription lifetime; stale or malformed terminal events do not retire polling.

Authorized request expiry uses the same TTL/lease fence as scheduled cleanup. An expired Task may be reported as
expired while a poll lease is active, but its routing row is not deleted until that lease is released or expires. This
prevents an explicit `tasks/get` (or the poll owner's second authorization check) from deleting state underneath an
in-flight notification publication.

Poll-owner mutations require both owner equality and an unexpired `poll_lease_until`. An owner whose lease deadline has
already elapsed cannot update runtime versions, fingerprints, retry deadlines, or completion state even if no other
replica has stolen the lease yet; only a subsequent lease acquisition may resume mutation.
