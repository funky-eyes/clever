# Clever

Clever is a Java-native MCP gateway intended to replace the operational role of IBM ContextForge while using a Netty/JVM data plane and MCP `2026-07-28` natively.

The current source is a **0.3 development line**, not a production compatibility release. JVM GA and Native Image GA are separate deliverables; a passing JVM test suite alone does not promote either artifact.

**Engineering documentation:** [central index](docs/README.md) · [architecture review](docs/architecture/OVERVIEW.md) · [JVM-first mainline plan](docs/development/MAINLINE.md) · [historical archive](docs/archive/README.md). Developer guardrails remain in [AGENTS.md](AGENTS.md).

## Architecture

```text
TCP
  -> 1 Netty boss event loop
  -> CPU * 2 Netty worker event loops
  -> HTTP/1.1 / HTTP/2 codec and route lookup on I/O thread
  -> immutable request copy
  -> Java virtual-thread business execution
  -> response write on the originating Netty event loop

UDP/QUIC
  -> Netty HTTP/3
  -> same immutable request/router/virtual-thread layer
```

Linux transport preference is `io_uring -> epoll -> NIO`; other platforms fall back to NIO. HTTP/3 uses the selected datagram transport as well.

## Modules

- `dependencies`: Maven dependency-management BOM.
- `core`: Netty networking, routing, auth/RBAC, JDBC registry, MCP data plane and management APIs.
- `console`: React/Vite/TypeScript frontend built by `frontend-maven-plugin`.

Generated console assets are never committed into `core/src`; the console JAR is unpacked into `core/target/classes/static` during the Maven build.

## Binary distributions

Following the Apache Seata 2.x `distribution` layout, Clever provides one
operator interface for two future installable packages:

- `clever-<version>-jvm-linux-amd64.tar.gz`: Java 25 shaded JAR, launcher, non-secret configuration template and runtime directories
- `clever-<version>-aot-linux-amd64.tar.gz`: GraalVM Native Image, the same launcher and configuration contract, without a Java runtime

The distribution generator packages **already-tested exact-candidate binaries**
and never rebuilds a JAR or Native Image. Its archive checker rejects inconsistent
SHA/tree/version, wrong runtime payloads, unexpected tar members and changed
permissions. See [distribution/README.md](distribution/README.md).

**License:** Clever is an independent project under the
[Apache License, Version 2.0](LICENSE), with project attribution in
[NOTICE](NOTICE). It is not an Apache Software Foundation project.
The distribution build verifies these committed bytes in JVM/AOT archives.
Third-party licenses and required notices still apply to bundled dependencies;
see the [release integrity and attribution guide](docs/GA_RELEASE_LEGAL_GATE.md).
JVM RC success does not waive the separate Native Image runtime GA gate.

## User guides and languages

The operator guide is available in **five languages**: [简体中文](docs/guide/zh-CN/README.md) · [English](docs/guide/en-US/README.md) · [日本語](docs/guide/ja-JP/README.md) · [한국어](docs/guide/ko-KR/README.md) · [繁體中文](docs/guide/zh-TW/README.md).

The Ant Design **6.6.5** admin console supports **Simplified Chinese and English** with a persistent locale preference and matching Ant Design component locales; credentials are never stored alongside language preferences. The gateway registry, read-only audit trail, and users/teams administration share the same in-memory authorization boundary; audit queries require server-side `audit.read` permission and abort when credentials change. User listing/creation requires platform-admin authorization; teams are scoped by the backend. User passwords are cleared from the form after submission and new users never receive platform-admin privileges by default. All release-critical deployment commands remain consistent across the five guides.

**ContextForge parity:** see [v1.0.11 capability audit](docs/CONTEXTFORGE_V1_0_11_PARITY.md). Full non-protocol functional parity is **not yet established**; missing Tool Preview, advanced SSO/Vault controls and administration UX require separate work. Only downstream MCP 2026-07-28 support is an intentional protocol exclusion.

## MCP stance

The downstream data plane targets `2026-07-28` directly:

- no `initialize` / `notifications/initialized` handshake;
- no `Mcp-Session-Id` session store;
- per-request protocol/client/capability metadata;
- `Mcp-Method`, `Mcp-Name` and annotated `Mcp-Param-*` consistency checks;
- Tasks extension with opaque Clever task IDs and durable JDBC routing state;
- `subscriptions/listen` with JDBC journal fan-out and long-stream reauthorization;
- Virtual Server scoped MCP endpoints at `/servers/{id}/mcp`.
- JDBC-backed gRPC upstreams with bounded server-reflection discovery; fresh unary methods are projected into the same `tools/list` / `tools/call` surface and can be scoped by Virtual Server.

Redis is not required. Durable control-plane and extension state use JDBC.

## Build

The Maven reactor version is `0.3.41`. An exact-SHA, unpublished JVM Release Candidate has passed its candidate runtime checks, but **JVM GA is still NOT_READY**: legal/third-party approval, representative HA/performance sign-off, and the final source-tree candidate remain separate release gates. See [JVM GA issue #72](https://github.com/funky-eyes/clever/issues/72).

```bash
mvn clean test
mvn clean package
java -jar core/target/clever-core-0.3.41.jar
```

Clever requires **GraalVM JDK 25** for development, compilation, JVM tests, and Native Image (CI uses the GraalVM **25.4** innovation release line). Maven compiles with `--release 25`; JDK 21 is no longer supported. Native Image remains mandatory **only for the separate Native binary GA**; standalone JVM GA uses an exact-JAR release gate and does not require Native compilation:

```bash
./scripts/build-native.sh
```

See `docs/NATIVE_IMAGE.md`. A source change that adds reflection, dynamic proxies, ServiceLoader use, runtime class loading, JNI or runtime bytecode generation must update/review the native reachability contract in the same change.

**CI policy:** Normal PR and `main` commits run the GraalVM 25.4 full JVM suite once, focused real-database acceptance, and fast Native metadata checks. They do not compile Native Image. The standalone `JVM Release Candidate` workflow packages the exact GraalVM 25 JAR, runs real MySQL/QUIC/HTTP3/MCP acceptance and independently verifies provenance. The original `Release Candidate` workflow retains the later Native binary GA gate. See `docs/jvm-ga.md`, `docs/release-candidate.md` and `AGENTS.md`.

## Important runtime configuration

Common settings include:

```text
CLEVER_PORT=8080
CLEVER_HTTP3_PORT=8443
CLEVER_TLS_CERT=/path/server.crt
CLEVER_TLS_KEY=/path/server.key
CLEVER_DB_URL=jdbc:h2:file:./data/clever;MODE=MySQL;DATABASE_TO_LOWER=TRUE
CLEVER_ENCRYPTION_KEY=<base64 32-byte AES key>
CLEVER_JWT_SECRET=<session/api JWT signing secret>
CLEVER_UPSTREAM_MAX_RESPONSE_BYTES=16777216
```

Outbound private-network access is secure-by-default. For an enterprise-internal MCP backend, either allow specific hosts:

```text
CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS=10.101.19.151,kb.tongdun.cn,*.mcp.internal.example
```

or explicitly allow RFC1918/ULA networks:

```text
CLEVER_UPSTREAM_ALLOW_PRIVATE_NETWORKS=true
```

The broad private-network switch still does not implicitly allow loopback or link-local/metadata addresses; those require an explicit host allowlist entry.

`CLEVER_ENCRYPTION_KEY` is required before Clever advertises the Tasks extension because upstream task handles and sensitive journal data must not fall back to plaintext persistence.

## Gateway mode and ContextForge Direct Proxy preparation

Gateway registrations now persist `gateway_mode` as `catalog` (default) or
`direct_proxy`. Core JDBC migration 22 upgrades existing installations and
defaults existing records to `catalog`; the prior Java Gateway constructor
remains compatible. Management API reads/writes the mode on creation, while portable configuration
export/import preserves the same field (missing legacy exports default to
`catalog`). REST, import dry-run/apply and JDBC reject mode changes afterward
to prevent stale catalog entities or Virtual Server associations. New direct-proxy registrations do not perform automatic
catalog discovery, and manual refresh does not populate a snapshot.

**Direct Proxy execution is disabled by default.** Set
`CLEVER_DIRECT_PROXY_ENABLED=true` to explicitly enable Gateway-ID selected
root-MCP `tools/list` and synchronous `tools/call` on `/mcp`.
The selected registration must have `gateway_mode=direct_proxy` and current
Gateway-level permission/visibility; scoped Virtual Server and AppBridge
endpoints remain excluded. Tool definitions come from bounded, paginated live
upstream `tools/list` discovery (at most 8 pages / 1,024 Tools per request,
8 MiB serialized JSON bytes, 100,000 JSON nodes and 96 levels across pages;
cursors are limited to 2,048 UTF-8 bytes).
Each call validates the current inputSchema and SEP-2243 parameter headers
before dispatch; this adds upstream discovery latency versus the ContextForge
bypass mode. A fresh Gateway metadata fence runs before credential hydration,
before every network attempt, again before any OAuth 401 retry, and after
upstream responses before exposing Tool definitions or synchronous results.
Direct Proxy continues to operate synchronously by default. To opt in to
durable asynchronous Tasks, configure both `CLEVER_DIRECT_PROXY_ENABLED=true`
and `CLEVER_DIRECT_PROXY_TASKS_ENABLED=true` with an available encrypted
TaskStore (`CLEVER_ENCRYPTION_KEY`). Remote task IDs are replaced by locally
persisted opaque handles. `tasks/get`, `tasks/update` and `tasks/cancel`
require the exact original Gateway selector, creator subject/workload, current
Gateway RBAC and the bound Gateway version. If a workload is later restricted
to specific Virtual Servers, root Direct Proxy Task access is revoked even
when its workload ID remains unchanged. Each outbound attempt rechecks
those constraints; a revocation after the reply blocks disclosure. Failed
binding attempts best-effort cancel the unbound remote task without exposing
its ID. Gateway-scoped Task subscriptions are still unavailable.

Non-Task Direct Proxy `input_required` requires a separate explicit opt-in:
`CLEVER_DIRECT_PROXY_MRTR_ENABLED=true`, together with
`CLEVER_DIRECT_PROXY_ENABLED=true` and a configured `CLEVER_ENCRYPTION_KEY`
on durable JDBC storage. This feature is **disabled by default**, independent
of asynchronous Tasks, and is exposed only on root `/mcp` Direct Proxy;
Virtual Server and AppBridge routes remain excluded. The upstream's private
`requestState` and outstanding `inputRequests` are encrypted at rest,
while the client receives only a fresh, locally generated opaque UUIDv4.
Each continuation is bound to the original Tool arguments, Gateway ID/version,
subject, credential type, Workload identity, and issued input-request methods.
It expires after two minutes and can be claimed only once across replicas.
Clever currently accepts only a nonempty upstream `requestState` together
with nonempty `inputRequests`; requestState-only responses fail closed.
The store enforces an 8 KiB upstream state limit and a 32 KiB input-request
limit, with at most 32 outstanding requests. Retries must match the client's
current declared capabilities; unknown response IDs, wrong response methods,
changed Tool arguments, expired handles and revoked access are rejected.
A claimed continuation is **never automatically resent** after an ambiguous
upstream failure or OAuth 401; restart the interaction instead. Successfully
completed rounds may issue another fresh `input_required` handle.

An explicit invalid/unauthorized selector never falls back to cached Tools.
Preview remains read-only and does not perform upstream discovery.
Federated catalog Tools now
recheck current Tool, Gateway and Virtual Server scope at the post-plugin
pre-credential boundary and at each HTTP send attempt, including a token
exchange 401 retry; revoked registrations fail closed before network I/O.
The same checked-dispatch contract is available to future direct-proxy code.

## OpenAPI / REST Tools

Remote OpenAPI specifications used by schema generation and bulk import share a full-response-body deadline and byte-limited HTTP subscriber. The response size is bounded both on the wire and after gzip/deflate decompression, and a server that sends only headers or a partial body cannot hold the request beyond the configured spec timeout.

Opt-in local REST Tool Preview: set `CLEVER_TOOL_PREVIEW_ENABLED=true` (or
`MCPGATEWAY_TOOL_PREVIEW_ENABLED=true`) to register `POST /tools/preview/{name}`
and `POST /v1/tools/preview/{name}`. Like ContextForge v1.0.11, the Tool
name may contain slash-separated path segments. Both mounts return the same
camelCase HTTP envelope (`resolvedArguments`, `target.gatewayName`,
`preHooksRun`) and use a `detail` field for fixed-error bodies; this
does not change live `tools/call`. These endpoints require the independent
`tools.preview` permission, respect resource visibility, and validate
`{"arguments":{...}}` against the same bounded input-Schema validator as live
local Tools. Empty bodies and explicit `{"arguments":null}` default to empty arguments; invalid arguments return
`validated:false` with redacted schema diagnostics. Preview never executes an HTTP Tool, fetches OAuth credentials, runs Tool
invocation plugins, or exposes registered URLs and secrets. Federated tools
resolve only from existing registry snapshots: the Tool and Gateway must both
be enabled, `tools.preview`-authorized and model-visible under MCP Apps.
Federated resolution looks up only matching Tool names and their eligible
Gateway IDs, never enumerates all Gateways: Tool/Server/RBAC and MCP Apps
visibility are checked before reading any Gateway authorization projection.
JDBC selects only ID, name, enabled, visibility, owner, team and version:
upstream URLs, headers, OAuth config and credentials are never selected or
decrypted. Gateway state is rechecked per request, with same-ID lookups
deduplicated for that request.
Ambiguous names across providers fail with HTTP 400 instead of selecting a
backend. Authorized Gateway names (not URLs or credentials) may be returned.
Clever does not implement ContextForge's direct-proxy `X-Context-Forge-Gateway-Id`
resolution. Such a selector is rejected with HTTP 400 rather than silently
resolving an unrelated Tool. Trusted preview-only Java plugins can opt into
a new callback that receives only bounded, single-valued caller metadata:
`x-request-id`, `x-correlation-id`, `traceparent` and `x-custom-tenant`.
Credentials (Authorization, Cookie, API key, upstream tokens), unknown
fields, duplicate header values, CR/LF and malformed/oversized values are
never forwarded. These values are untrusted information, **not** proof of
authenticated identity, team scope or virtual Server association. Existing
preview plugin callbacks and all live `tools/call` hooks are unchanged.
When a Server store is available, `POST /servers/{id}/tools/preview/{name}`
and `POST /v1/servers/{id}/tools/preview/{name}` scope preview candidates
to the Server's current `toolIds`. These routes enforce Server visibility,
`servers.use`, and delegated Workload Server grants before looking up Tools.
Unassociated and disabled Tool/Server registrations return 404; only Tool
names ambiguous **within that Server** return 400. Unscoped preview retains
global ambiguity checks. Every request reads current Server scope so an
association removal cannot silently fall back to the global catalog.
When plugins are enabled, preview can apply only explicitly opted-in,
trusted in-process Java plugins implementing `ToolPreviewSafePlugin` **and**
declaring the dedicated `tool_preview` Hook. The preview Hook is independent
from the live `tool_pre_invoke` Hook, and runs through the same bounded
executor, concurrency controls, stage deadlines, runtime modes and per-team
Tool bindings as ordinary plugin policy. Its transformed arguments are
revalidated against the registered Tool input Schema. Successfully visited
preview plugins appear in `preHooksRun`. The preview also resolves the
effective global and per-team `tool_pre_invoke` policies without executing
them. Each skipped live pre-invoke Hook is reported under `warnings` using
`{"code":"unsafe_hook_skipped","hook":"tool_pre_invoke","plugin":"..."}`.
Disabled bindings are excluded; an active preview-safe Hook does not make
the plugin's separate live pre-invoke Hook run during preview. These
warnings are descriptive only, not evidence that the real Tool was executed
or that its full runtime policy would allow the call. A separate Preview
output budget rejects JSON with more than 20,000 nodes, nesting deeper than
96, or a final UTF-8 response larger than 8 MiB. These limits apply to
trusted preview-plugin transformations before downstream Schema validation
and to the serialized full response (including metadata, escaping, and
warnings). Budget failures return HTTP 413 with a fixed no-store JSON error,
never partial user arguments or plugin data. Live `tools/call` is unchanged.
A socket-backed HTTP/1 Netty acceptance test exercises the actual request
codec, security guard and dispatcher across preview authentication, RBAC,
virtual-Server scope, redaction, plugin failure, output limits and zero
upstream calls. TLS, HTTP/2, HTTP/3 and an external ContextForge deployment
remain separate conformance checks. An enforcing preview-policy denial
returns HTTP 403; enforcing failures return HTTP 503 without leaking plugin
exception details. Ordinary Tool hooks and external MCP plugin adapters never
run in preview. The `preview_safe` interface is an authoring **trust contract**,
not a sandbox for arbitrary Java code; operators must review trusted plugins.
A2A Agent projections (`a2a_{name}`) and unary gRPC method projections
(`grpc_*`) can now be previewed from the existing catalog, using the
same A2A MCP input schema and version-fenced gRPC Reflection snapshots
as live MCP Tool discovery. Both require `tools.preview` plus
`a2a.read` or `grpc.read` respectively, including resource-level
visibility and authorization. Virtual Server previews additionally
require the exact `a2aAgentIds` or `grpcServiceIds` association; generic
`toolIds` never confer access to A2A/gRPC Tools. Disabled A2A registrations,
stale/unreachable gRPC snapshots and streaming RPC methods are excluded.
There are no upstream Agent Card, gRPC Reflection or RPC calls during
preview. gRPC Tool Preview uses a targeted name-prefix lookup, avoiding
Reflection Snapshot reads for unrelated services; Virtual Server scoped
previews use only explicitly associated gRPC Service IDs rather than scanning
the global Service catalog. The lookup retains exact-match collision detection
and version fencing. Sensitive endpoint/credential/metadata fields are not returned.
Preview validates against the live Tool schema and still rejects ambiguous
names across every provider. Responses are `no-store`. This remains
partial v1.0.11 compatibility: preview-safe plugin purity is an operator
trust contract, and full ContextForge API/UX conformance remains unverified.
The preview route is absent (404) by default.

OpenAPI JSON/YAML imports, remote specs, and schema previews use strict single-document parsing:
duplicate keys (including nested security rules) and trailing JSON values or additional YAML
documents are rejected before import planning. Valid single-document YAML remains supported.

OpenAPI imports produce executable Local REST Tools rather than catalog-only placeholders. Imported operations retain bounded parameter serialization, request-body/media metadata, security requirements, per-operation schema closure, SSRF/redirect/response limits, OAuth client-credentials metadata, and optional atomic JDBC batch import. Re-import updates specification-derived fields while preserving operator-owned runtime overrides where safe. REST Tool responses share the OAuth/A2A bounded full-body HTTP transport: a response that sends headers but stalls while sending its body is cancelled at the Tool timeout (capped by the gateway default), and compressed wire bytes as well as decompressed output are independently limited by `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES`. OAuth client-credentials 401 retries remain single-retry and use a fresh bounded request.

Successful REST Tool responses with an `outputSchema` are validated before they are returned as MCP structured content. The validator is reflection-free and Native Image friendly, supports the JSON Schema assertions emitted by Clever's OpenAPI importer, resolves only local `$ref` values, bounds schema/value traversal, and rejects unsupported assertion keywords or high-risk backtracking regex constructs. A schema violation becomes a Tool result with `isError=true`; an upstream non-2xx error is never replaced by output-schema validation. Prometheus exposes only the low-cardinality `clever_rest_tool_output_schema_failures_total` counter for these rejections.

## Frontend toolchain

The management console uses **Ant Design 6.6.5** for its existing interactive UI components (forms, inputs, selection, tables, confirmations, alerts, layout and theme). Node `v26.7.0`, TypeScript `7.0.2`, Vite `8.2.2`, React `19.2.8`, and `frontend-maven-plugin` `2.0.2` remain pinned. All direct npm dependencies are exact-version pinned. The committed npm lockfile resolves the complete dependency tree and Maven uses `npm ci` for reproducible JVM GA console builds.


## Configuration export/import

Clever exposes ContextForge-shaped `GET /export` and `POST /import` management endpoints. Portable secret fields are AES-256-GCM encrypted; set `CLEVER_EXPORT_SECRET` for a dedicated migration passphrase (otherwise the configured `CLEVER_ENCRYPTION_KEY` text is used as the fallback). Secret-bearing exports fail closed when neither is available.

`POST /import` supports `dry_run`, `conflict_strategy` (`skip|update|rename|fail`) and ContextForge-compatible `rekey_secret` input. Imported `visibility`, `team_id` and `owner_*` fields are never trusted as authorization policy; until personal-team semantics are implemented, imported Gateways, Virtual Servers and gRPC services default to private ownership by the authenticated importer. Federated Tool/Resource/Prompt snapshots are rediscovered from imported Gateways and are not imported as standalone configuration. Clever-native A2A and gRPC configuration is carried under the versioned `clever_extensions` envelope, with gRPC service definitions in `clever_extensions.grpc_services`. gRPC metadata is never exported in plaintext: when configured it is carried only inside the same AES-256-GCM portable secret envelope used by other secret-bearing migration fields. Virtual Server gRPC associations are exported symbolically and rebound by service name on import so source-environment UUIDs cannot silently bind the wrong target object.

## gRPC upstreams

Clever treats gRPC as a first-class JDBC-backed upstream provider without adding Redis or a parallel data plane. Management endpoints are exposed at `GET/POST /grpc`, `GET/PUT/DELETE /grpc/{id}`, `POST /grpc/{id}/reflect`, and `GET /grpc/{id}/methods`, protected by the dedicated `grpc.read`, `grpc.create`, `grpc.update`, `grpc.delete` and invocation permissions. Targets use a strict `host:port` form and are validated by the same outbound `UpstreamTargetPolicy` used elsewhere, so configuration import cannot bypass private-network/allowlist SSRF policy.

Reflection snapshots are durable and version-bound. Only an enabled service with a reachable snapshot whose `configVersion` still matches the current service record contributes methods to MCP. Client-streaming or server-streaming methods are intentionally excluded from the Tool catalog; `0.3.33-dev` exposes unary RPCs only. The projected catalog is bounded to 4096 methods and uses deterministic `grpc_<service>_<method>_<sha256-prefix>` names; collisions fail closed rather than shadowing another Tool.

The MCP surface preserves two authorization layers. Normal `tools/list` / `tools/call` authorization still applies, and the gRPC provider independently requires `grpc.read` for discovery and `grpc.invoke` for execution against the service visibility/owner/team scope. gRPC status failures are converted to Tool errors without copying upstream status descriptions, credentials, metadata values or arbitrary exception text into the downstream result.

Virtual Servers persist gRPC membership through the existing server-entity association table using provider type `grpc`; no provider-specific Server table is introduced. `associated_grpc_services` is therefore resolved and validated with the same audience-containment rule used for Tools and A2A agents: a public/team Server cannot broaden a narrower gRPC service audience. Portable import/export preserves this association, encrypted metadata, bounded runtime settings and target policy; successful apply performs best-effort reflection refresh so a restored service can repopulate its unary Tool snapshot without a separate activation step.

## A2A agent method dialects

Registered A2A agents are available through both the direct A2A JSON-RPC
adapter and MCP Tool projections named `a2a_<agent-name>`. Both execution
paths use the configured agent `protocol_version` for JSON-RPC method naming:
A2A 1.x uses `SendMessage` and `GetTask`, whereas A2A 0.x uses
`message/send` and `tasks/get`. An omitted MCP Tool `method` defaults to
the appropriate send-message operation for that agent's version. Explicit
aliases from the other dialect are normalized before the outbound request;
the `A2A-Version` header follows the registered agent version. These
translation rules concern upstream A2A only; they do not enable legacy
downstream MCP protocol versions.

MCP-projected A2A Tool `params` accept both JSON-RPC 2.0 by-name objects
and positional arrays. The advertised `inputSchema`, bounded schema checks,
and Agent Plugin pre-invoke pipeline preserve the original structured type:
plugins can inspect, transform or deny positional parameters before upstream
dispatch without silently converting them to `{}`. Scalars and explicit
null `params` fail with MCP `-32602` before sending a network request.
The existing by-name object plugin contract remains supported.

For an `a2a_<agent>` Tool invocation, an upstream **HTTP 2xx** body must be
a valid JSON-RPC 2.0 response with an `id` equal to the generated request
`id`, and **exactly one** of `result` or `error`. A JSON-RPC `error`
with a numeric `code` and string `message` becomes a Tool `isError`
result, while missing/mismatched IDs, invalid bodies and ambiguous outcomes
fail closed with MCP `-32603`. A successful Tool response also requires a
textual `"jsonrpc": "2.0"`, an explicitly supplied JSON media type
(`application/json` with optional parameters), and exactly one complete JSON
document with no trailing tokens or duplicate object members. Successful
MCP-projected replies must also be strictly valid UTF-8: malformed byte sequences
are rejected with MCP `-32603` instead of silently being converted to Unicode
replacement characters. Valid multibyte text remains intact. Direct A2A proxy
responses preserve original upstream bytes, and non-2xx MCP responses remain
Tool errors. A missing upstream `Content-Type` is not
silently rewritten to JSON by the A2A transport adapter.
HTTP non-2xx responses (including redirects) remain Tool errors.
Direct A2A management/invoke endpoints retain their raw upstream proxy
behavior and are not reinterpreted as MCP Tool results. All authenticated
A2A management and direct invocation routes return HTTP
\`Cache-Control: no-store\` and \`Pragma: no-cache\`, including 401/403
denials, validation failures and successful upstream proxies. This prevents
caching of identity-scoped Agent registrations and task results without
changing upstream status codes, JSON bytes or single Content-Type forwarding.
Global HTTP pre-request Plugins cannot repair, invent or replace the wire
Content-Type for A2A JSON management and invoke routes; strict ingress
validation observes the original request. Global HTTP post-response Plugins
also cannot downgrade an existing no-store policy (including errors).
Other permitted Plugin Header transformations are unaffected. For the simplified
A2A invocation envelope, `method` may be absent/null/blank to select the
registered agent version's default; if present with a value, it must be a
string, never a number, boolean or JSON container. For the direct JSON-RPC
endpoint, malformed request IDs (boolean/object/array) are normalized to
`id: null` in JSON-RPC error envelopes, while legal string/number/null
IDs retain their original values. Before dispatch, the
direct A2A JSON-RPC adapter requires textual `"jsonrpc": "2.0"`, a
non-empty string `method`, and (if supplied) a string, number or `null`
request `id`. Arrays, objects and booleans are invalid request IDs; an
omitted `id` remains a legal JSON-RPC notification. When supplied, `params`
must be a JSON object or array; explicit `null` or a primitive is rejected
before network dispatch, while omitting `params` remains valid. A2A JSON mutation and invocation routes require exactly one `Content-Type: application/json`
header (optional parameters such as `charset=utf-8` are accepted). The shared
strict UTF-8 Reader parser rejects UTF-16/UTF-32 auto-detection and malformed
multibyte input before DB writes or outbound dispatch, in line with RFC 8259,
while preserving duplicate-key/trailing-token rejection and valid multilingual
UTF-8. Missing,
duplicate or unsupported media types return HTTP 415 before mutation or dispatch.
Create/update JSON is parsed with the same duplicate-field and trailing-token
guards as invocation requests, so ambiguous `endpoint_url`, `auth_config`,
visibility or other management fields fail with HTTP 400 before persistence.
A2A `protocol_version` must be a numeric protocol version (for example,
`0.3`, `v0.3.0`, `1.0` or `1.0.0`), and `passthrough_headers`
must contain syntactically valid HTTP field names. Create/update reject
malformed versions, CR/LF header injection and invalid field names before
database writes, instead of persisting a configuration that fails on use.
String fields must be JSON strings; `timeout_ms` and a supplied optimistic
concurrency `version` must be integral JSON numbers. Fractional values and
string-to-number/number-to-string coercions are rejected rather than truncated.
The A2A `enabled` field and its ContextForge-compatible `is_active` alias
share the same create/update semantics: either can disable or re-enable an
Agent, including through `PUT /a2a/{id}`. If both fields are present they
must agree; null, numeric and textual substitutes are rejected before writing.
Omitting both on update preserves the current enabled state. Malformed
JSON sent to the simplified `/a2a/{name}/invoke` endpoint returns HTTP 400
(client input error) rather than HTTP 502. Both A2A invocation routes reject
duplicate JSON member names (including nested fields), trailing tokens and
empty documents before contacting the agent. The direct
`/a2a/{name}/jsonrpc` route uses JSON-RPC parse error `-32700` with
`id: null` for these syntactically ambiguous bodies, but preserves
`-32600` for a well-formed JSON document with an invalid request shape.
Invalid requests do not reach the upstream agent.

Clever owns the outbound A2A protocol headers `A2A-Version`, `Content-Type`
and `Accept`. They cannot be overridden by configured passthrough headers,
Agent plugin header transformations or an `api_key` authentication header.
MCP-projected A2A Tools preserve **all** values of each allowlisted
passthrough Header through Agent pre-invoke Plugins. A single value remains
a JSON string in the Plugin headers payload for compatibility; repeated
values are a JSON array of strings, which Plugins may filter or transform.
Non-string array members fail with MCP `-32603` before dispatch, and values
for Header names outside the Agent allowlist remain blocked. Direct A2A calls
continue forwarding repeated allowlisted Header values unchanged.
An API key configured under any of these reserved names, tracing headers
(`traceparent`/`tracestate`) or `X-Vault-Tokens` is rejected before
the A2A HTTP request. API-key headers must also be distinct (case-insensitively)
from every configured passthrough header, preventing caller/plugin values
from sharing the credential field. Bearer, Basic and API-key credential values
must be JSON strings; numeric/boolean credentials are never coerced into
secrets. Per RFC 7617, Basic user-ids cannot contain colons; neither the
user-id nor the password may contain HTTP control characters. Passwords
may contain colons. Invalid Basic credentials are rejected before storage
or outbound HTTP without exposing their values.
A2A create/update validate the final configured authentication and
passthrough-header policy **before** storage or notifications, including for
disabled agents. On update, omitting `auth_config` retains a credential only
when the effective `auth_type` is unchanged (`api_key` / `apikey` are aliases).
Switching to another active scheme requires new credentials. Setting
`auth_type: "none"` (or null) clears persisted credentials, including in
legacy no-auth records when updated; a non-null config with no authentication
is rejected. `auth_config` and legacy `auth_value` may not appear together.
Explicit `auth_config: null` does not silently disable active authentication.
The A2A outbound transport uses the same `BoundedHttpClient` full-body
deadline and bounded subscriber as MCP upstream requests. A response that
sends headers but stalls before finishing its body is cancelled at the
configured Agent timeout (capped by the global upstream timeout), rather than
blocking indefinitely after headers; oversized responses still fail with
`CLEVER_UPSTREAM_MAX_RESPONSE_BYTES`, without unbounded buffering.
A2A ingress and MCP-projected outbound responses share one strict HTTP JSON
media-type validator. The media-type token uses ASCII-only case folding and
allows only HTTP SP/HTAB optional whitespace, never String.trim() semantics
that can conceal CR/LF or NUL around the token. Create/update and direct
invoke/JSON-RPC reject single comma-coalesced Content-Type values, malformed
parameters and CR/LF-injected values with HTTP 415 before mutation or upstream
dispatch; correctly
quoted parameter commas remain legal. A2A upstream responses must have exactly one `Content-Type` to be accepted
as a successful MCP Tool JSON-RPC response. Duplicate fields are rejected
even if their media types agree. The MCP success path rejects comma-coalesced
media-type lists and malformed parameter grammar while accepting commas in
valid quoted-string parameters (for example `profile="urn:example,alpha"`). Because the direct proxy models only one
response header value, it never silently selects the first value from an
ambiguous pair: the upstream status and body are retained, but the
ambiguous `Content-Type` is omitted. Missing and malformed media types
continue to fail the MCP Tool success check.
Both MCP-projected A2A Tools and direct `/a2a/{name}/invoke` /
`/a2a/{name}/jsonrpc` routes use the same uncached, durable registration
fence before dispatch. Direct routes recheck after parsing and outbound
request preparation; stale direct calls return HTTP 409 (JSON-RPC code
`-32003` with a preserved valid request ID on the JSON-RPC route).
MCP-projected A2A Tool invocations re-read the registered Agent by ID after
pre-invoke Plugin hooks and before each network attempt. The final Agent and
Virtual Server fence runs inside the outbound A2A transport, after endpoint
validation and HTTP authentication/header preparation but before network
dispatch; a credential or authorization rotation during request preparation
cannot send a stale prepared bearer token. For Virtual Server
endpoints they also reload the authoritative Server before dispatch, checking
its enabled state, version, A2A association, current `servers.use` scope and
workload allowlist. If a plugin/retry races a Server disable, deletion, scope
change or Agent dissociation, the attempt fails with MCP `-32003` without
sending a stale upstream request; an unavailable scoped Server Store fails
closed rather than trusting the initial snapshot. If the registration
was deleted, disabled, renamed, version-rotated or no longer authorized,
dispatch fails closed with MCP `-32003` and no stale upstream credential is
sent; a fresh invocation can use the newly registered credential. The shared
fence also checks the endpoint, agent type, protocol version, passthrough
allowlist, authentication scheme and configuration, and per-agent timeout.
It rejects outdated calls even if a legacy writer or manual DB change fails
to increment the version; it does not make the read/send operation atomic. This
pre-dispatch fence does not retroactively cancel already-sent HTTP requests.
Durable A2A mutations publish Tool catalog invalidations through the
transactional notification outbox and ordered journal, so other JVM replicas
can observe credential rotation and disable/clear without an independent
in-memory Agent cache. A Tool retry also rechecks the registration after
the retry policy runs, never replaying an old bearer credential after rotation.
Missing/invalid credentials, reserved/overlapping or malformed
A2A runtime header construction now sanitizes invalid passthrough and
authentication header values (including Plugin-generated and legacy credentials)
into constant HTTP 400-safe errors without echoing token text or JDK exception
causes; already valid headers are forwarded unchanged.
API-key header names and invalid header values fail with HTTP 400 rather than
persisting an agent that only fails on invocation. Other explicitly allowlisted passthrough fields remain supported.
Configured passthrough field names are case-insensitive:
duplicate allowlist spellings such as `X-Tenant` and `x-tenant` forward
only once. Agent plugins that supply conflicting case-variant header keys
are rejected before network dispatch instead of allowing nondeterministic
tenant-routing values. This prevents client-controlled headers from
contradicting the registered agent version and the JSON-RPC media contract.

## Gateway OAuth

Gateway OAuth supports both service and per-user credentials:

- `client_credentials`: token acquisition at runtime, including `client_secret_basic` / `client_secret_post`, scopes, RFC 8707 `resource`, audience and bounded retry behavior.
- `authorization_code`: per-Clever-user access/refresh tokens, PKCE S256, durable single-use state, encrypted secrets at rest and distributed refresh leases.
- `token-exchange`: RFC 8693 On-Behalf-Of exchange. The authenticated request's verified Bearer JWT is sent only to the configured token endpoint as `subject_token`; only the exchanged Bearer token is sent to the upstream MCP server. `subject_token_source=user_oauth_token` can instead exchange a previously stored per-user OAuth access token during migration.
- Token-exchange results use a bounded process-local L1 cache and, when the durable OAuth store is available, an encrypted JDBC L2 cache with a distributed lease/fencing protocol. Keys bind Gateway + Clever user + target audience + SHA-256 subject-token fingerprint + SHA-256 exchange-configuration fingerprint. `expires_in` controls TTL; local misses are single-flighted, cross-replica misses are lease-coordinated, and short negative caching remains process-local. Client/token-endpoint/scope/secret rotation therefore crosses a cache boundary. A downstream 401 fences in-flight durable writers, evicts the user/audience cache scope, and permits exactly one fresh exchange/retry. Raw subject tokens and client secrets are never persisted as cache keys.
- Token-exchange Gateways are validated on create/update but are not anonymously probed at creation time. An authenticated `POST /gateways/{id}/refresh` supplies the caller JWT for discovery; `target_audience`, `token_url`, `client_id` and `client_secret` are required.
- RFC 8414 authorization-server metadata discovery with OpenID Connect discovery fallback.
- RFC 9728 Protected Resource Metadata (PRM) discovery for Authorization Code Gateways that do not pin an issuer/endpoints: Clever probes the path-specific `/.well-known/oauth-protected-resource{mcp-path}` location first and then the root well-known location, validates the returned `resource` by exact equality, and feeds the selected authorization-server issuer into the existing RFC 8414/OIDC + CIMD/DCR pipeline.
- `WWW-Authenticate: Bearer ... resource_metadata="..."` on an upstream 401 is processed before JSON-RPC body parsing. Challenge-selected metadata is fetched fresh, validated against the exact MCP resource URL and invalidates the rejected per-user credential. An explicit `oauth_config.issuer` remains an operator trust pin and a challenge advertising a different issuer fails closed instead of silently switching authorization servers.
- Per-user Authorization Code tokens are issuer-bound in durable storage. A token whose stored issuer differs from the currently resolved/pinned issuer is never reused, including refresh-lease peer/takeover paths. Legacy endpoint-only Authorization Code configurations remain compatible with nullable issuer bindings.
- MCP 2026-07-28 Client ID Metadata Documents (CIMD) are preferred when authorization-server metadata advertises `client_id_metadata_document_supported=true`; RFC 7591 Dynamic Client Registration (DCR) remains the fallback.
- Self-hosted CIMD is published at `/oauth/client-metadata/{gateway_id}` when `CLEVER_OAUTH_CLIENT_METADATA_BASE_URL` is configured. A Gateway may instead provide an external `client_metadata_url`. CIMD always uses `token_endpoint_auth_method=none`; no shared client secret is created.
- RFC 9207 authorization-response `iss` is recorded with the PKCE state and validated by exact string comparison before Clever acts on success or provider error responses.
- Authorization-server discovery requires explicit `code_challenge_methods_supported` containing `S256`, and follows the MCP 2026-07-28 RFC 8414/OIDC well-known endpoint ordering for issuer paths.
- RFC 7591 Dynamic Client Registration (DCR) is used when an Authorization Code Gateway has an `issuer` but no pre-registered/CIMD `client_id`.
- DCR credentials are stored in the OAuth storage capability, not written back into Gateway JSON. JDBC encrypts `client_secret` and `registration_access_token` through `SecretCipher`.
- DCR registration uses a distributed lease so multiple Clever replicas do not intentionally register duplicate clients. Registration POST itself is not automatically retried because it is not guaranteed to be idempotent. DCR includes `application_type`, deriving `native` for loopback callbacks and `web` otherwise unless explicitly configured.
- Registration persistence is lease-fenced: an expired/slow replica cannot overwrite credentials published by a newer lease owner.
- DCR management is exposed at `GET /oauth/registered-clients`, `GET /oauth/registered-clients/{gateway_id}` and `DELETE /oauth/registered-clients/{client_id}` behind un-narrowed global admin permissions `admin.oauth_clients:read` / `admin.oauth_clients:delete`.
- DCR management queries use a non-secret metadata projection. JDBC does not select or decrypt `client_secret` / `registration_access_token` merely to list clients.
- `refresh_token` is requested during DCR only when the authorization-server metadata advertises it. `CLEVER_DCR_REQUEST_REFRESH_TOKEN_WHEN_UNSUPPORTED=true` opts into the compatibility behavior for servers that omit `grant_types_supported`.

A token-exchange Gateway can be configured as:

```json
{
  "auth_type": "oauth",
  "oauth_config": {
    "grant_type": "token-exchange",
    "token_url": "https://idp.example.com/oauth/token",
    "client_id": "clever",
    "client_secret": "replace-me",
    "target_audience": "https://mcp.example.com",
    "subject_token_source": "inbound_user_jwt",
    "subject_token_type": "urn:ietf:params:oauth:token-type:jwt",
    "requested_token_type": "urn:ietf:params:oauth:token-type:access_token",
    "scopes": ["mcp.invoke"]
  }
}
```

A minimal discovery/DCR Gateway configuration can therefore be:

```json
{
  "auth_type": "oauth",
  "oauth_config": {
    "grant_type": "authorization_code",
    "issuer": "https://idp.example.com",
    "redirect_uri": "https://clever.example.com/oauth/callback",
    "scopes": ["mcp:read"]
  }
}
```

Relevant runtime settings:

```text
CLEVER_OAUTH_REQUEST_TIMEOUT_MS=30000
CLEVER_OAUTH_MAX_RESPONSE_BYTES=1048576
CLEVER_OAUTH_MAX_RETRIES=3
CLEVER_OAUTH_STATE_TTL_SECONDS=300
CLEVER_OAUTH_REFRESH_SKEW_SECONDS=60
CLEVER_OAUTH_DISCOVERY_ENABLED=true
CLEVER_OAUTH_PROTECTED_RESOURCE_METADATA_ENABLED=true
CLEVER_OAUTH_PROTECTED_RESOURCE_METADATA_CACHE_TTL_SECONDS=300
CLEVER_OAUTH_TOKEN_EXCHANGE_NEGATIVE_TTL_SECONDS=5
CLEVER_OAUTH_TOKEN_EXCHANGE_MAX_CACHE_ENTRIES=10000
CLEVER_OAUTH_CLIENT_METADATA_BASE_URL=https://clever.example.com
CLEVER_DCR_ENABLED=true
CLEVER_DCR_AUTO_REGISTER_ON_MISSING_CREDENTIALS=true
CLEVER_DCR_DEFAULT_SCOPES=mcp:read
CLEVER_DCR_ALLOWED_ISSUERS=
CLEVER_DCR_TOKEN_ENDPOINT_AUTH_METHOD=client_secret_basic
CLEVER_DCR_REQUEST_REFRESH_TOKEN_WHEN_UNSUPPORTED=false
CLEVER_DCR_METADATA_CACHE_TTL_SECONDS=3600
CLEVER_DCR_CLIENT_NAME_TEMPLATE=Clever ({gateway_name})
```

For production deployments that use DCR, `CLEVER_DCR_ALLOWED_ISSUERS` should normally contain the explicitly trusted authorization-server issuers. A non-empty allowlist is checked before discovery when Clever needs to dynamically register a client.

For a pre-registered `client_id` / `client_secret`, configure `oauth_config.issuer` as the authorization-server trust pin. For a Gateway whose authorization server is intentionally selected dynamically from PRM, prefer CIMD or DCR so client registration state remains issuer-scoped rather than assuming a static client identifier is portable across authorization servers.

## Runtime metrics and audit

Clever exposes an RBAC-protected Prometheus text endpoint at `GET /metrics`. Platform runtime metrics now cover HTTP route-template traffic and latency, logical MCP requests, actual upstream MCP HTTP attempts, A2A calls, task operations, subscription lifecycle, the virtual-thread business executor, audit-write health, JDBC connection acquisition/statement latency, Hikari pool state, Netty TCP/HTTP2/QUIC/HTTP3-stream channel lifecycle, Netty boss/worker pending tasks, and JVM/process gauges. The earlier RFC 8693 token-exchange cache/lease/exchange/401 counters are emitted in the same scrape.

Metric dimensions are intentionally bounded. Concrete user/gateway/server/task/token/audience/target-URI values are not labels; Router metrics use the registered template (for example `/servers/{id}/mcp`), arbitrary MCP/A2A methods collapse to `other`, JDBC statements are classified only into fixed SQL operation families, and Netty labels are fixed channel/event-loop kinds. SQL text, table names and bind values are never exported. Logical MCP requests are counted separately from real upstream attempts so OAuth retries remain visible.

Compliance audit records are durable in JDBC and readable through `GET /audit` and `GET /audit/{id}`. The audit control plane is global rather than team-addressable: reads require global `audit.read`, export requires global `audit.export`, and archive acknowledgement requires global `audit.archive.ack`. A team-scoped role never satisfies these gates, and an API token with any explicit scope (`teams != null`, including a public-only empty set) is not treated as globally authorized merely because it carries the same permission string. Wildcard platform administrators and deliberately unrestricted global API tokens retain access. Search supports user/action/resource/success/time filters plus bounded pagination. Management mutation audit coverage includes Gateways, Virtual Servers, Local Tools/Resources/Prompts, A2A Agents, users/roles, Teams/members, API Tokens, Roots, OAuth catalog refresh/revoke/DCR-client deletion, and configuration import/export. Audit context is recursively secret-redacted and bounded; management request bodies and one-time token values are never copied into audit context.

A read-only compliance export API is available at `GET /audit/export`. Export is oldest-first and uses a bounded `(timestamp,id)` keyset cursor rather than offset pagination. The first request fixes a `snapshot_to` time boundary before the export request itself is audited; continuation requests must reuse the returned `to` together with `after_timestamp` and `after_id`. Continuations accept that server-returned boundary even when the next replica's wall clock is temporarily behind, while a new export still rejects a caller-supplied future `to`. Pages default to 250 records and are capped at 500. The response schema is `clever.audit.export.v1`, includes `has_more` plus a `next_cursor`, and every exported item includes a server-computed `content_sha256`. That digest is the versioned `clever.audit.record.fingerprint.v1` SHA-256 over a fixed-order, length-prefixed encoding of the immutable `AuditRecord` fields; it is deliberately independent of JSON formatting or field order.

A trusted archiver can acknowledge durable external storage with bounded `POST /audit/archive/receipts` batches of 1..500 items. Each item carries `audit_id`, the exported `content_sha256`, and an optional opaque `archive_ref`. Clever batch-reads the source records and verifies every submitted fingerprint before any receipt is written. The JDBC write is atomic for the validated batch, same `(destination,audit_id,content_sha256,archive_ref)` retries are idempotent, and conflicting immutable metadata is rejected rather than overwritten. The fingerprint proves which Clever audit record was acknowledged; it is not by itself proof that an external object store is durable, so the `audit.archive.ack` credential remains part of the trust boundary.

Archive receipts live in the independent `clever_audit_archive_receipt` sidecar and intentionally have no foreign key to `clever_audit_trail`. Normal audit rows remain append-only, while receipts survive later deletion of the source audit row as durable evidence of the acknowledged destination, fingerprint, archive reference, acknowledgement time, and the authenticated principal that performed the first acknowledgement. Idempotent retries never overwrite that original provenance.

Audit retention is disabled by default and never deletes records unless an operator explicitly configures a retention window. Cleanup is bounded per run and uses portable select-then-delete batches rather than database-specific `DELETE ... LIMIT` syntax. Operators that require archive-before-delete semantics can additionally set `CLEVER_AUDIT_RETENTION_REQUIRED_ARCHIVE_DESTINATION`; in that mode each retention batch selects only expired audit rows that have a durable receipt for exactly that destination. Receipts for another destination never authorize deletion, records exactly at the cutoff remain, and receipt rows themselves are preserved. Leaving the required destination unset retains the earlier bounded retention behavior. For example:

```text
CLEVER_AUDIT_RETENTION_DAYS=90
CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS=300
CLEVER_AUDIT_RETENTION_BATCH_SIZE=500
CLEVER_AUDIT_RETENTION_MAX_BATCHES=20
CLEVER_AUDIT_RETENTION_REQUIRED_ARCHIVE_DESTINATION=compliance-primary
```

The defaults above cap one scheduled run at 10,000 expired rows. Cleanup begins only after the server has started; failures are logged and retried on the next interval without affecting request serving. No timestamp-only archive watermark is used, so multi-replica clock skew or a late-arriving record with an older timestamp cannot be mistaken for per-record archive acknowledgement.

Optional distributed tracing is available without an OpenTelemetry SDK dependency. When enabled, Clever accepts W3C `traceparent`/`tracestate`, creates route-template SERVER spans, creates one CLIENT span per actual MCP/A2A HTTP attempt, and exports bounded batches using OTLP/HTTP JSON. Invalid remote context starts a new trace; an upstream caller's sampled bit cannot override Clever's local sample-ratio cap. User IDs, Gateway IDs, task IDs, credentials, request/response bodies and target URLs are excluded from default span attributes.

Span payloads now support bounded OTLP events and links without adding an SDK dependency. A span retains at most 16 events and 8 links; event/link attributes pass through the same secret/high-cardinality filtering used for span attributes. Event timestamps are derived from the span's monotonic elapsed clock and clamped into the span lifecycle rather than sampling wall clock again. Links accept only valid W3C trace context, preserve the sampled trace flag, and ignore invalid context. Unsampled/disabled spans keep propagation behavior but do not allocate event/link collections. MCP OAuth token-exchange recovery records a `retry` event only on the fresh second HTTP attempt (`retry.reason=oauth_token_exchange_401`, `retry.attempt=2`); failed HTTP attempts record only `exception.type`, never exception messages, stack traces, URLs, credentials or request/response bodies.

Tracing is disabled by default. A minimal configuration is:

```text
CLEVER_OTEL_ENABLED=true
CLEVER_OTEL_TRACES_ENDPOINT=http://otel-collector:4318/v1/traces
CLEVER_OTEL_SERVICE_NAME=clever
CLEVER_OTEL_TRACE_SAMPLE_RATIO=0.10
```

The dependency-free exporter supports `http/json` and optional `gzip`. It also honors `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` / `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_SERVICE_NAME`, signal/common OTLP timeout, header and compression variables, with Clever-specific settings taking precedence. Useful bounds are:

```text
CLEVER_OTEL_QUEUE_CAPACITY=8192
CLEVER_OTEL_BATCH_SIZE=256
CLEVER_OTEL_FLUSH_INTERVAL_MS=1000
CLEVER_OTEL_EXPORT_TIMEOUT_MS=5000
CLEVER_OTEL_MAX_REQUEST_BYTES=16777216
CLEVER_OTEL_MAX_RESPONSE_BYTES=65536
CLEVER_OTEL_COMPRESSION=gzip
CLEVER_OTEL_HEADERS=authorization=Bearer%20collector-token
```

Exporter queues, request/response bodies, retries and span attributes are bounded. OTLP failures are best-effort and never fail a Clever business request. Retry is limited to transient OTLP/HTTP statuses/connection failures and honors `Retry-After`; graceful shutdown drains queued spans without interrupting an already in-flight collector request.

Richer database/Netty saturation diagnostics and optional deeper OpenTelemetry parity remain follow-up work.

