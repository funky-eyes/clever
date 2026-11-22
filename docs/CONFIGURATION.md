# Runtime configuration and local setup

The implementation, not this illustrative list, is authoritative: [CleverConfig.java](../core/src/main/java/icu/funkye/clever/config/CleverConfig.java) and the relevant subsystem `*Settings` class define accepted variables, validation and defaults. Do not put real credentials in source control.

## Local build

Requires **GraalVM JDK 25**, Maven and the pinned frontend toolchain through Maven. The default `jdbc:h2:file:./data/clever;MODE=MySQL;DATABASE_TO_LOWER=TRUE` is suitable only for development.

Format source with `mvn spotless:apply` and verify it with `mvn spotless:check`.
The Maven `validate` phase also checks formatting. The pinned Palantir Java
formatter and import ordering follow the Seata approach; Native Image metadata
JSON is formatted as well.

```bash
mvn clean test
mvn clean package
java -jar core/target/clever-core-0.3.42.jar
```

For a manually provisioned MySQL database on the JVM, use the [storage runbook](STORAGE.md). Native Image supports PostgreSQL only; configure PostgreSQL explicitly when running the bare executable, or use the distribution launcher, which defaults to PostgreSQL. PostgreSQL acceptance tests are available in the [Storage Matrix](../.github/workflows/storage-matrix.yml); do not treat H2 as a production database.

## Properties and environment

The bundled `core/src/main/resources/clever-defaults.properties` supplies non-secret defaults for both JVM and Native. The legacy source-resource name `clever.properties` is excluded from packaged JARs, including stale incremental build output, because it may contain local secrets. Direct IDE, JAR and Native launches read `conf/clever.properties` when present, otherwise `clever.properties` in the working directory. `CLEVER_CONFIG_FILE` selects one explicit external file instead; a missing or unreadable selected file prevents startup. Environment variables override the selected file; distribution profile defaults follow, then bundled properties and code defaults. Installed distributions run from their installation directory and include `conf/clever.properties.example` as a starting point.

For local IDE runs, select GraalVM JDK 25 and main class `icu.funkye.clever.CleverApplication`, use the repository root as working directory, and copy `distribution/conf/clever.properties.example` to the ignored root `clever.properties`. Set a stable random JWT secret and bootstrap administrator credentials in that private file. Run `mvn package` to build the console resources. Existing `application.properties` users must rename it to `clever.properties`, move it to `conf/clever.properties`, or explicitly set `CLEVER_CONFIG_FILE`; if it is the only automatically discoverable file, startup fails with a migration message instead of silently ignoring it. Never commit credentials to the bundled resource.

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
| Listener | `CLEVER_HOST`, `CLEVER_PORT` (8080), `CLEVER_HTTP3_PORT` (8443), `CLEVER_HTTP3_ENABLED` | Enable HTTP/3 only with configured TLS; validate ALPN `h3` in smoke |
| TLS | `CLEVER_TLS_CERT`, `CLEVER_TLS_KEY` | Provide a matching trusted cert/key for exposed TLS endpoints |
| Storage | `CLEVER_STORAGE_BACKEND`, `CLEVER_DB_DIALECT`, `CLEVER_DB_URL`, `CLEVER_DB_USER`, `CLEVER_DB_PASSWORD`, `CLEVER_DB_MAX_POOL_SIZE` | JDBC is built in; use least-privilege DB credentials |
| Auth | `CLEVER_AUTH_REQUIRED` (true), `CLEVER_JWT_SECRET`, `CLEVER_BOOTSTRAP_ADMIN_USERNAME`, `CLEVER_BOOTSTRAP_ADMIN_PASSWORD` | Keep auth enabled and bootstrap credentials ephemeral/secret |
| Encryption | `CLEVER_ENCRYPTION_KEY`, `CLEVER_EXPORT_SECRET` | AES-GCM secret-at-rest / encrypted export; required for sensitive Task journaling |
| Outbound | `CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS`, `CLEVER_UPSTREAM_ALLOW_PRIVATE_NETWORKS` (false), `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES` | Default deny private targets; allowlist only known services |
| OIDC | `CLEVER_OIDC_ISSUER`, `CLEVER_OIDC_AUDIENCE`, `CLEVER_OIDC_JWKS_URI` | Issuer and audience must be configured together |
| Gateway OAuth | `CLEVER_OAUTH_*`, `CLEVER_DCR_*` | Discovery, protected-resource metadata, DCR and exchange bounds; see [OAuth/security](OAUTH_SECURITY.md) |
| Telemetry | `CLEVER_OTEL_*`, `CLEVER_DATA_PLANE_AUDIT_ENABLED` | Opt-in tracing / synchronous data-plane audit; see [operations](OPERATIONS.md) |

Typical local overrides, **not a production template**:

```text
CLEVER_PORT=8080
CLEVER_DB_URL=jdbc:h2:file:./data/clever;MODE=MySQL;DATABASE_TO_LOWER=TRUE
CLEVER_AUTH_REQUIRED=true
CLEVER_JWT_SECRET=<long random secret>
CLEVER_ENCRYPTION_KEY=<base64 32-byte AES key>
```

## Outbound target policy

For an explicitly trusted private MCP backend, specify e.g. `CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS=mcp.internal.example,*.trusted.example`. The broader `CLEVER_UPSTREAM_ALLOW_PRIVATE_NETWORKS=true` option **does not** automatically allow loopback, link-local or metadata endpoints. Do not disable SSRF checking to make tests or demo Gateways pass.

The Local Tool outbound transport resolves hostnames with the JDK's system resolver outside Netty I/O threads. Its queued and active resolution attempts expire after `CLEVER_UPSTREAM_CONNECT_TIMEOUT_MS` (default 5,000 ms); this is separate from the full request deadline. An operating-system resolver call that does not respond to interruption can continue occupying a worker after its result expires. The resolver limits active calls and queued lookups to prevent unbounded resource use. Upstream target security validation performs a separate hostname lookup before transport and is not covered by this deadline.

## Configuration import/export

`GET /export` and `POST /import` support an encrypted portable secret envelope. `POST /import` supports `dry_run`, `conflict_strategy=skip|update|rename|fail` and `rekey_secret`. Imported owner/team/visibility data must never become authorization without re-binding to the importing principal; the source environment's UUIDs are not an authorization grant. gRPC/A2A extensions live under versioned `clever_extensions`, with gRPC entries under `clever_extensions.grpc_services`.

## Console and release build

The console uses React 19.2.8, Ant Design 6.7.1, Vite 8.2.2, TypeScript 7.0.2 and an npm lockfile; Maven uses `npm ci`. The console's independent package version must **not** be bumped just to match the Maven reactor. Use [JVM GA](jvm-ga.md) and [Native GA](release-candidate.md) for exact-candidate release gates.
