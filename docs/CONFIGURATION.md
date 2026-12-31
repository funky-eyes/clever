# Runtime configuration and local setup

The implementation, not this illustrative list, is authoritative: [CleverConfig.java](../core/src/main/java/icu/funkye/clever/config/CleverConfig.java) and the relevant subsystem `*Settings` class define accepted variables, validation and defaults. Do not put real credentials in source control.

## Local build

Requires **GraalVM JDK 25**, Maven and the pinned frontend toolchain through Maven. The default `jdbc:h2:file:./data/clever;MODE=MySQL;DATABASE_TO_LOWER=TRUE` is suitable only for development.

Format source with `mvn spotless:apply` and verify it with `mvn spotless:check`.
The Maven `validate` phase also checks formatting. The pinned Palantir Java
formatter and import ordering follow the Seata approach; Native Image metadata
JSON is formatted as well.

The [routine CI workflow](../.github/workflows/graalvm-jvm.yml) runs Spotless
once before starting the JVM and Storage Matrix jobs in parallel. It runs on
pushes to `main` and pull requests targeting `main` or
`feat/dual-jvm-aot-distribution`. Other pull requests run the standalone
[Spotless Check workflow](../.github/workflows/spotless-check.yml). To run only
one suite after Spotless, dispatch the routine CI workflow with `suite` set to
`jvm` or `storage`. Release candidate and diagnostic workflows also require
Spotless to pass on their checkout before starting their build or test job.

JVM CI uploads its JaCoCo report to Codecov for `codecov/patch` (changed lines)
and `codecov/project` (overall JVM coverage).
The Codecov GitHub App needs repository access, and Codecov needs a report from
`main` as the baseline for pull requests targeting that branch.

```bash
mvn clean test
mvn clean package
java -jar core/target/clever-core-0.4.0-SNAPSHOT.jar
```

The Maven build runs the pinned npm toolchain and packages the generated React console at `/console/`.

For a manually provisioned MySQL database on the JVM, use the [storage runbook](STORAGE.md). Native Image supports PostgreSQL only; configure PostgreSQL explicitly when running the bare executable, or use the distribution launcher, which defaults to PostgreSQL. PostgreSQL acceptance tests are available in the [Storage Matrix](../.github/workflows/storage-matrix.yml); do not treat H2 as a production database.

## Properties and environment

`core/src/main/resources/clever-defaults.properties` is an annotated example only; it is never loaded as configuration. The equivalent `conf/clever.properties.example` ships with installed distributions. Copy an example to an actual `clever.properties` file and change the settings you need; commented entries do not set values. Defaults are defined by the implementation and distribution profile, and environment variables override file values.

Direct IDE, JAR and Native launches select exactly one file: `CLEVER_CONFIG_FILE` when set; otherwise `conf/clever.properties`, then `clever.properties` in the working directory. For IDE runs from a source checkout, `core/src/main/resources/clever.properties` is a final fallback. A missing or unreadable explicitly selected file prevents startup. The source-tree `clever.properties` is ignored by Git and excluded from packaged JARs, including stale incremental output, because it can contain local secrets. It is read from the source tree for local development, never bundled into a release.

For installed distributions, copy `conf/clever.properties.example` to `conf/clever.properties`. The installed profile defaults to PostgreSQL. Set the database connection, stable signing and encryption keys, bootstrap administrator credentials and TLS. See the [local H2 quick start](../README.md#configure-and-run-locally) for a runnable loopback example. Existing `application.properties` users must rename it to `clever.properties`, move it to `conf/clever.properties`, or explicitly set `CLEVER_CONFIG_FILE`. If it is the only automatically discoverable file, startup fails with a migration message. Never commit credentials to the example.

### Start an installed distribution

After saving `conf/clever.properties`, start Clever in the foreground from the
extracted installation directory.

```sh
./bin/clever run
```

For the loopback example with TLS disabled, open the
[management console](http://127.0.0.1:6011/console/) after
`curl -fsS http://127.0.0.1:6011/health` succeeds. If you enabled TLS, use the
configured HTTPS address for both endpoints.

## IDE run with local properties

From the repository root, create a private settings file if it does not already exist.

```sh
(
  umask 077
  test ! -e core/src/main/resources/clever.properties &&
    test ! -L core/src/main/resources/clever.properties &&
    cp core/src/main/resources/clever-defaults.properties core/src/main/resources/clever.properties &&
    chmod 600 core/src/main/resources/clever.properties
)
```

Set `clever.auth.required=true`, generate `clever.jwt.secret`, and set `clever.bootstrap.admin.username=admin` and a generated `clever.bootstrap.admin.password`. This source-tree file is a fallback when `CLEVER_CONFIG_FILE` and the working-directory settings are absent. Git ignores it and Maven excludes it from the JAR.

Import the root Maven project in IntelliJ IDEA or VS Code and run `mvn install` with GraalVM JDK 25. Launch `icu.funkye.clever.CleverApplication` using the `core` module classpath and the repository root as the working directory. Core's Maven dependency on `clever-console` supplies the built assets for `/console/`. Reload the Maven project after POM changes. The backend can start before the first frontend build, in which case `/console/` returns HTTP 404.

## JVM and Native distributions

| | JVM | Native/AOT |
| --- | --- | --- |
| Runtime | Requires Java 25; no JDK is bundled. | Linux amd64 executable; no Java runtime, but compatible system libraries are required. |
| Databases | PostgreSQL is bundled; MySQL requires an independently obtained Connector/J in `libs/`; H2 is for development. | PostgreSQL only. MySQL Connector/J is excluded because its separate redistribution terms have not been established for this executable; H2 is excluded because this distribution is scoped to PostgreSQL. This is a distribution decision, not a GraalVM limitation. |
| Configuration | Both installed launchers default to PostgreSQL and use the same properties/environment precedence and core-only security defaults. Explicit operator settings take precedence. | The same installed-launcher contract applies. A bare Native executable needs an explicit PostgreSQL URL; a direct JAR retains its H2 development fallback. |

Both packages expose the same `bin/clever` interface. Native does not load
additional JDBC JARs from `libs/`. Packaged optional OAuth discovery, DCR and
OIDC JIT provisioning default off on both runtimes; set them explicitly after
review when needed. Bare executables retain source defaults and should be
configured explicitly.

Use UTF-8 Java properties syntax. For example, `clever.jwt.secret`, `clever.bootstrap.admin.username`, and `clever.bootstrap.admin.password` correspond to `CLEVER_JWT_SECRET`, `CLEVER_BOOTSTRAP_ADMIN_USERNAME`, and `CLEVER_BOOTSTRAP_ADMIN_PASSWORD`. Uppercase environment-style keys are also accepted in the file. Environment variables override file values; defaults apply last. Legacy environment aliases retain their existing precedence. In installed distributions, `conf/clever.env` is still sourced as shell code, so assignments in that file become part of the effective environment and can override inherited environment variables. Launcher-only settings such as `CLEVER_JAVA` and `CLEVER_MYSQL_DRIVER_JAR` remain environment or `clever.env` settings.

Use your own stable JWT signing secret and initial administrator password, and protect any properties file that contains credentials. The committed example contains no real secrets. Bootstrap credentials create the administrator only if the username does not already exist; changing them later does not reset the stored password. To change a known password, use an interactive session and `POST /users/me/change-password`; this revokes existing sessions. If the password is lost, use your organization’s verified account-recovery procedure rather than deleting persistent data. Restart after changing startup configuration.

## Core settings

| Group | Key(s) | Guidance |
| --- | --- | --- |
| Listener | `CLEVER_HOST`, `CLEVER_PORT` (6011), `CLEVER_HTTP3_PORT` (defaults to `CLEVER_PORT`), `CLEVER_HTTP3_ENABLED` | HTTP/1.1 and HTTP/2 use TCP; HTTP/3 uses UDP. Enable HTTP/3 only with configured TLS and expose both transports. Port 0 requests independent ephemeral TCP/UDP ports; choose a fixed port for same-number operation. Validate ALPN `h3` in smoke. |
| TLS | `CLEVER_TLS_CERT`, `CLEVER_TLS_KEY`, `CLEVER_TCP_TLS_ENABLED` | TCP TLS defaults to enabled when a cert and key are configured. Explicitly set TCP TLS to false only for a cleartext TCP listener; HTTP/3 still requires the cert and key. |
| Storage | `CLEVER_STORAGE_BACKEND`, `CLEVER_DB_DIALECT`, `CLEVER_DB_URL`, `CLEVER_DB_USER`, `CLEVER_DB_PASSWORD`, `CLEVER_DB_MAX_POOL_SIZE` | HikariCP sets `READ COMMITTED` when the pool creates connections on PostgreSQL, MySQL and H2. Use least-privilege DB credentials. |
| Auth | `CLEVER_AUTH_REQUIRED` (true), `CLEVER_JWT_SECRET`, `CLEVER_BOOTSTRAP_ADMIN_USERNAME`, `CLEVER_BOOTSTRAP_ADMIN_PASSWORD` | Keep auth enabled and bootstrap credentials ephemeral/secret |
| Encryption | `CLEVER_ENCRYPTION_KEY`, `CLEVER_EXPORT_SECRET` | AES-GCM secret-at-rest / encrypted export; required for sensitive Task journaling |
| Outbound | `CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS`, `CLEVER_UPSTREAM_ALLOW_PRIVATE_NETWORKS` (false), `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES` | Default deny private targets; allowlist only known services |
| LLM budget webhook | `CLEVER_LLM_BUDGET_WEBHOOK_URL`, `CLEVER_LLM_BUDGET_WEBHOOK_BEARER` | Opt-in threshold delivery to an operator-controlled HTTPS endpoint, with an optional bearer credential. See [scoped budgets](llm-registry.md#caller-and-provider-spend-budgets). |
| OIDC | `CLEVER_OIDC_ISSUER`, `CLEVER_OIDC_AUDIENCE`, `CLEVER_OIDC_JWKS_URI` | Issuer and audience must be configured together |
| Gateway OAuth | `CLEVER_OAUTH_*`, `CLEVER_DCR_*` | Discovery, protected-resource metadata, DCR and exchange bounds; see [OAuth/security](OAUTH_SECURITY.md) |
| Telemetry | `CLEVER_OTEL_*`, `CLEVER_DATA_PLANE_AUDIT_*` | Opt-in tracing / asynchronous best-effort data-plane audit and configurable queue/retries; see [operations](OPERATIONS.md) |
| JDBC snapshots | `CLEVER_SNAPSHOT_ENABLED`, `CLEVER_SNAPSHOT_MAX_STALENESS_MS` (5000), `CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS` (5000), `CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS` (3600000) | Configure refresh cadence, normal maximum age and outage age |
| Plugin concurrency | `CLEVER_PLUGIN_MAX_CONCURRENT` (0) | Zero or an omitted value imposes no plugin concurrency limit; set 1–4096 to enforce a shared semaphore limit |
| jq filter workers | `CLEVER_JQ_FILTER_WORKERS` (0) | Zero or an omitted value imposes no concurrent worker limit; set 1–32 to enforce a semaphore limit. Input/output size and timeout limits remain active. |

The Netty listener shares one worker group across TCP and QUIC with twice the CPU count visible to the runtime.
Apache HttpClient Async uses twice the visible CPU count in one application-wide I/O reactor. It serves MCP,
Local Tool, LLM, A2A, OAuth and OIDC, Vault, OpenAPI, OTLP, connectivity checks, and both sides of MCP warmup.
Connection pools preserve the applicable TLS, proxy, and connection timeout policies.
On the JVM, both counts follow `Runtime.availableProcessors()`. Existing `CLEVER_WORKER_THREADS` and
`clever.worker.threads` settings have no effect.

Typical local overrides, **not a production template**:

```text
CLEVER_PORT=6011
CLEVER_DB_URL=jdbc:h2:file:./data/clever;MODE=MySQL;DATABASE_TO_LOWER=TRUE
CLEVER_AUTH_REQUIRED=true
CLEVER_JWT_SECRET=<long random secret>
CLEVER_ENCRYPTION_KEY=<base64 32-byte AES key>
```

### MCP request snapshots

The production snapshot path defaults to enabled for a verified JDBC store domain. Set
`CLEVER_SNAPSHOT_ENABLED=false` to disable it, or explicitly set it to `true` to require support at
startup. With the implicit default, unsupported storage uses the established routes. The normal maximum age and target refresh interval both
default to five seconds for MCP, LLM, file, job, video, governance and shadow snapshots.
An explicit `CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS` must be a positive integer no greater than
the maximum age. If you set a maximum age below five seconds and omit the interval, the
interval stays at one quarter of that age.

The JDBC pool sets `READ COMMITTED` when creating connections. Business transactions inherit it.
A background refresh compares two consecutive reads of authorization and routing data.
Both reads and any retry use one expiry cutoff. Each request still checks credentials at
request time. New logins do not block a refresh. Only sessions present and unchanged in both reads are
published. A revoked or modified session, a permission change or a routing change requires
another read. If the last two reads still disagree, the refresh fails and the previous
snapshot keeps its original expiry. This adds background reads. A change reverted between
reads can go undetected.

Live LLM balances, counters and cooldowns come from the latest observation. A video job
may advance to a newer revision while its owner and routing stay unchanged. A terminal
job must remain unchanged. File bindings and event cursors must also match across reads.

**MCP authorization upgrade.** With supported snapshots enabled, eligible MCP requests now
default to `CLEVER_MCP_AUTHORIZATION_MODE=memory` (property `clever.mcp.authorization.mode`).
For the previous synchronous owner and grant checks, set `database` before upgrading.
Set the same value on all replicas. With snapshots disabled, the default is `database`.
Explicit `memory` requires enabled snapshots and a verified store domain at startup.
Unknown modes fail startup.

In `memory`, a human-delegated API token alone no longer forces a JDBC route. On eligible
root, Virtual Server and Direct Proxy paths the gateway verifies the credential and checks
token state, owner, membership and grants against the selected generation. The gateway
rechecks lifetime and the current generation at authorization boundaries. Each replica
observes revocations on its next successful refresh that includes the change. During a
database outage, that delay can extend to the outage limit below. Use `database` if
revocation must be visible before the next refresh. This setting is independent of LLM
accounting and does not change management or direct A2A authorization.

The first load starts immediately. The scheduler caps the delay after each load to leave
room for the next read before expiry. With the defaults it reserves twice the last load
time, at least 100 ms and at most 2.5 seconds. A slow read leaves a minimum retry delay
of 100 ms. The normal age still starts at the beginning of the successful read.
Explicitly shorter intervals continue to apply when they fit within this budget.
Allow for this cadence when checking whether a permission change has become visible.

JDBC-backed LLM routes always use their own verified
snapshot, including when MCP snapshots are disabled. Startup fails if that LLM transaction domain
cannot be verified. A missing or expired generation fails closed in every LLM accounting mode.

When a refresh is waiting on JDBC, fails to connect, or cannot finish its database
read within the normal age limit, the last successful snapshot remains usable for up to
`CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS` (property `clever.snapshot.outage.max.age.ms`, default one
hour). The age is measured from the start of the last successful load. Repeated failures never
renew it. Set the outage age to zero to disable the extension. A value at or below the normal
limit also leaves the normal bound in effect. This setting also covers resource/prompt lists,
replica governance and the optional shadow snapshot. Other refresh failures keep the normal bound.
Retries keep their normal cadence and a successful fresh generation supersedes the previous one.
Revocations can remain unseen during the outage window. A missing or fully expired snapshot
rejects requests. Each replica measures age independently, and database proxy or replication lag
can affect when changes arrive.

Supported MCP Tools and eligible direct A2A calls share a combined authentication and catalog
generation. Resource and prompt list requests use a separate generation. Snapshot-backed gRPC
and A2A calls recheck the current generation before each dispatch attempt. Revocations take
effect when the refreshed generation is observed and cannot recall an already-sent request.
Direct Proxy, external OIDC authentication, plugin bindings, and Gateway governance can affect
whether a request qualifies for snapshot routing. Task persistence and OAuth leases have their own
storage requirements. Best-effort data-plane audit and asynchronous LLM usage writes use separate queues.

#### LLM accounting and caller authorization

Set `clever.llm.accounting.mode` in `clever.properties` or set `CLEVER_LLM_ACCOUNTING_MODE` in the
environment. The environment takes precedence at startup. Use the same mode on every replica.

**Upgrading to 0.4.0.** If you previously omitted the mode, the default now uses snapshot
authorization for LLM delegation. An effective value of `local` prevents startup. Replace it
with `memory` for asynchronous billing and delayed revocation, or choose `database` for live
delegation checks and shared reservations. Follow the [switching procedure](llm-replica-contract.md#switching-modes)
before moving to `database`, including draining usage and removing journal settings.

| Mode | Human-delegated API Tokens on the LLM data plane | Token and budget reservations |
| --- | --- | --- |
| `memory` (default) | Check the token, owner, team membership and roles in the current verified LLM snapshot. | Per process, with asynchronous billing delivery. Route traffic to one active gateway and fence any standby externally. |
| `database` | Recheck the token, owner, team membership and roles against JDBC on each request. | Reserve direct TPM, daily tokens and money on a shared writable primary. |

Use the default `memory` mode only if delayed revocation is acceptable. For model
discovery and inference, this applies to local API-token JWTs and OIDC callers mapped to those
tokens. The gateway still verifies credentials and rechecks access before dispatch. The snapshot
combines caller, policy and routing state. Changes take effect when a replica observes a fresh
generation. Until then, revoked access may still work within the normal age limit (default 5 seconds)
or the outage limit (default 1 hour from the start of the last successful load).
`CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS=0` disables the extension and keeps the normal limit.
The LLM setting has no effect on management, MCP or A2A authorization.

JDBC is still required at startup, for refresh and for billing delivery. An optional usage journal
synchronizes records to local disk. Shared caches, OIDC discovery and JWKS refresh, integrations
and upstream calls can still perform I/O. See [deployment and recovery](llm-replica-contract.md#choose-a-billing-topology).

#### Database outage behavior by route

Management, direct A2A, legacy MCP routes and each data plane in `database` mode require
live checks of human-delegated tokens, owners, team membership and roles. This includes
OIDC LLM calls bound to a human-owned token in `database` mode. If a required live check
cannot reach the database, the gateway returns HTTP 503 before dispatch. Already-sent requests cannot
be recalled. Bootstrap-subject tokens still require the configured bootstrap trust anchor.
The outage continuation described below applies only when the caller and route are eligible.

| Route | Where the gateway reads state | During a database outage |
| --- | --- | --- |
| Snapshot-backed MCP gRPC Tools | A background transaction loads enabled registrations and the persisted Reflection results together. The gateway exposes unary methods with a reachable discovery result that matches the registration version. | The last successful generation is available within the configured outage window. An actual call still needs a reachable gRPC upstream. |
| gRPC management, Tool Preview, and legacy MCP gRPC Tools | These paths read the registry or saved discovery results synchronously. `POST /grpc/{id}/reflect` probes the upstream and persists a new result. | These paths depend on the database and receive no outage extension from the production snapshot. |
| Snapshot-backed direct A2A `POST /a2a/{name}/invoke` and `POST /a2a/{name}/jsonrpc` | A single generation supplies the caller and Agent. After request preparation, the gateway reauthenticates against the current generation and compares its Agent registration before outbound HTTP. | A running instance can use its last successful generation within the configured outage window while the upstream remains reachable. A missing or expired snapshot returns HTTP 503. If the dispatch check observes a loss of access or a changed registration, it returns HTTP 409. |
| Legacy direct and MCP A2A, and A2A management | Legacy invocation rereads the authoritative Agent before dispatch. Management continues to use the database. | These paths depend on the database. A failed registration read stops legacy invocation. |
| MCP Apps / AppBridge sessions | Creation, lookup and lifecycle transitions use the session store, including database-backed coordination of initialization. | Session operations can fail when the database is unavailable; the audit queue does not make session state available offline. |
| LLM inference and Realtime, `memory` | Use the verified snapshot for routing and human delegation. Queue billing records for delivery. | Eligible requests can continue within the outage window if other dependencies are available. A full in-memory queue or exhausted retries can lose billing records. See [billing delivery and replay](llm-registry.md#billing-delivery-and-local-replay). |
| LLM inference and Realtime, `database` | Use the verified snapshot for routing and the primary for shared reservations and settlement. | An attempt requiring admission returns HTTP 503 without dispatch if the gateway cannot verify the reservation. See [settlement recovery](llm-replica-contract.md#database-accounting). |

Optional MCP data-plane audit and direct A2A invocation audit also enqueue writes off the request
path. Full queues and exhausted retries discard records; management audit keeps its existing
database path. For OAuth, executing a storage operation on a background thread does not by itself
mean the request can proceed without its result: some credential and lease operations still wait
for database-backed state. See [operations](OPERATIONS.md) and [OAuth security](OAUTH_SECURITY.md).

Reflection results can be replaced at the same registration version, including when a new probe
marks the service unreachable. Any additional gRPC cache needs to track both the registration and
the discovery result.

Direct A2A uses the legacy route when production snapshots are disabled or the deployment uses its
established routes. If initial snapshot authentication reports a verified OIDC identity that needs
provisioning or invitation processing, the gateway uses the existing database-backed flow. A denied,
missing or expired snapshot cannot trigger that fallback. If the snapshot-backed dispatch check
observes a change on `/jsonrpc`, it returns JSON-RPC error `-32003` with the valid request ID
when one was supplied. Direct A2A responses carry `Cache-Control: no-store`.

When production snapshots are enabled, global HTTP hooks for the two direct A2A invocation routes
read the plugin runtime state from the snapshot. If that state is unavailable, the hooks preserve
the original headers. The invocation still has to pass its snapshot authentication and dispatch
checks. A2A management routes continue to use the current plugin runtime store.

The outage window applies to a process that has already loaded a valid generation. Clever requires
a live database connection for JDBC initialization and schema verification before opening its
listeners. The snapshots are kept in memory and a restarted process must load its own generation.

AISIX serves direct A2A from applied in-memory configuration. Authentication reads the caller key
from a snapshot, and dispatch reads the Agent from the current snapshot and checks the authenticated
key's Agent grant. A running gateway keeps the accepted configuration during a configuration-source
outage and picks up changes after reconnecting. Recovery from disk across restart is optional.
[AISIX caller authentication](https://github.com/api7/aisix/blob/6bc9f6d4d8f2f908b44a1a2042b6fc1ad845ab73/crates/aisix-proxy/src/auth.rs#L414-L449) · [AISIX A2A dispatch](https://github.com/api7/aisix/blob/6bc9f6d4d8f2f908b44a1a2042b6fc1ad845ab73/crates/aisix-proxy/src/a2a.rs#L294-L321) · [AISIX offline resilience](https://docs.api7.ai/ai-gateway/cloud/offline-resilience)

ContextForge persists gRPC Reflection metadata and reuses stored descriptors, with a database
lookup when invoking the service. Its Python A2A service caches some registry listings and still
reads the Agent under a short row lock for invocation. The list cache and stored Agent Cards serve
metadata reads separately from dispatch authorization. [ContextForge gRPC invocation source](https://github.com/IBM/mcp-context-forge/blob/ac9a7d039b13677741839570679e70e1f85e5b65/mcpgateway/services/grpc_service.py#L842-L919) · [ContextForge A2A list cache](https://github.com/IBM/mcp-context-forge/blob/ac9a7d039b13677741839570679e70e1f85e5b65/mcpgateway/services/a2a_service.py#L1739-L1753) · [ContextForge A2A invocation source](https://github.com/IBM/mcp-context-forge/blob/ac9a7d039b13677741839570679e70e1f85e5b65/mcpgateway/services/a2a_service.py#L3088-L3136) · [ContextForge Agent Cards](https://ibm.github.io/mcp-context-forge/latest/using/agents/a2a/#stored-agent-cards)

## Outbound target policy

For an explicitly trusted private MCP backend, specify e.g. `CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS=mcp.internal.example,*.trusted.example`. The broader `CLEVER_UPSTREAM_ALLOW_PRIVATE_NETWORKS=true` option **does not** automatically allow loopback, link-local or metadata endpoints. Do not disable SSRF checking to make tests or demo Gateways pass.

Outbound HTTP requests use Apache HttpClient Async.
The client preserves TLS certificate and hostname verification, negotiates
HTTPS protocols through ALPN, and uses HTTP/1.1 for cleartext by default.
For MCP and Local Tool dispatch, set `CLEVER_UPSTREAM_H2C_HOSTS` (properties key
`clever.upstream.h2c.hosts`) to a comma-separated list of exact hostnames for direct
cleartext HTTP/2 prior knowledge. Leave proxied upstreams out of this list so their HTTP forward proxy
uses HTTP/1.1. Existing MCP deployments with
`CLEVER_MCP_TOOL_CALL_TRANSPORT=apache-h2c` retain prior-knowledge mode for
direct cleartext MCP upstreams. Migrate that setting to the hostname list
when mixing HTTP/1.1 and h2c upstreams.

Use the separate `CLEVER_AUXILIARY_H2C_HOSTS` setting (properties key
`clever.auxiliary.h2c.hosts`) for direct cleartext HTTP/2 prior knowledge from
A2A, OAuth and OIDC, Vault, OpenAPI, OTLP, and Gateway connectivity checks.
It accepts comma-separated exact hostnames. A cleartext upstream that requires
HTTP/1.1 Upgrade needs to offer prior knowledge, HTTP/1.1, or HTTPS with ALPN.

The transport resolves hostnames outside its I/O threads. Each resolution
expires after the smaller of the request deadline and
`CLEVER_UPSTREAM_CONNECT_TIMEOUT_MS` (default 5,000 ms). Cancellation interrupts
the resolver task, although an operating-system resolver can finish later.
Upstream target security validation does a separate DNS lookup.
Clever retains its route-specific authorization checks before dispatch and its explicit OAuth
and OTLP retry policies. The client bounds responses by deadline and size and disables automatic replay.

`CLEVER_LLM_URL_REWRITES` (`clever.llm.url.rewrites`) accepts an ordered JSON array of host-scoped LLM path rules. It defaults to `[]`. Invalid rules stop registration. Set the same value on all replicas and restart each one. See [LLM URL rewrites](llm-registry.md#llm-url-rewrites) for the target allowlist, query handling and a configuration example.

### Video asset delivery

Video generation uses `CLEVER_LLM_VIDEO_JOB_TTL_SECONDS` for public job handles
(default 86,400 seconds). Set `CLEVER_LLM_VIDEO_ASSET_ORIGINS` to extend the exact
HTTPS origins trusted for video downloads. Separate entries with commas.
The built-in origins are `https://sfile.chatglm.cn` for Zhipu,
`https://dnznrvs05pmza.cloudfront.net` for Runway and
`https://dashscope-result-sh.oss-accelerate.aliyuncs.com` and
`https://dashscope-result-bj.oss-accelerate.aliyuncs.com` for Wan. Seedance needs
explicit asset origins. Clever proxies downloads by default and applies the
outbound target policy and TLS verification.
`CLEVER_LLM_VIDEO_MAX_DOWNLOAD_BYTES` limits the streamed MP4 independently of JSON responses. It defaults to 33,554,432 bytes and accepts 1 through 268,435,456 bytes.

Leave `CLEVER_LLM_VIDEO_REDIRECT_ORIGINS` empty to keep signed URLs private.
To let authorized clients download directly, list exact HTTPS origins separated
by commas. An origin must also pass the adapter's asset trust list and outbound
target policy. The port must match, with 443 implied. Wildcards, paths other
than `/`, credentials, queries and fragments are invalid. A matching
`GET /v1/videos/{id}/content` returns an empty HTTP 302 after a fresh job,
grant and provider check, with `Cache-Control: no-store` and
`Referrer-Policy: no-referrer`. Clients cannot opt in via a query parameter.
Other trusted origins continue to use the proxy.

The Location URL can grant access until the asset issuer expires or revokes it.
Protect it like a credential and redact it from logs. Clients must remove
gateway credentials and private headers before following it, verify TLS and
enforce their own redirect, content type and size limits. After handoff,
Clever cannot enforce download limits or revoke a URL already issued.

## Configuration import/export

`GET /export` and `POST /import` support an encrypted portable secret envelope. `POST /import` supports `dry_run`, `conflict_strategy=skip|update|rename|fail` and `rekey_secret`. Imported owner/team/visibility data must never become authorization without re-binding to the importing principal; the source environment's UUIDs are not an authorization grant. gRPC/A2A extensions live under versioned `clever_extensions`, with gRPC entries under `clever_extensions.grpc_services`.

## Console and release build

The console uses React 19.2.8, Ant Design 6.6.5, Vite 8.2.2, TypeScript 7.0.2 and an npm lockfile; Maven uses `npm ci`. The console's independent package version must **not** be bumped just to match the Maven reactor. Use [JVM GA](jvm-ga.md) and [Native GA](release-candidate.md) for exact-candidate release gates.
