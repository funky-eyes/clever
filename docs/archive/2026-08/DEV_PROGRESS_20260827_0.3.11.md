# Clever 0.3.11-dev development state - 2026-08-27

This checkpoint is rebuilt from the complete 0.3.10-dev checkpoint after the active runtime worktree mount disappeared.
The OAuth client-credentials delta described below was re-materialized into source before this checkpoint was created.

## Newly materialized since 0.3.10-dev

### Gateway OAuth client-credentials runtime
- Added `GatewayOAuthTokenProvider` as a runtime abstraction separate from `McpUpstreamClient` and persistence.
- JDBC continues to decrypt `GatewayRecord.oauthConfig` at the store boundary; the OAuth runtime does not depend on JDBC or `SecretCipher`.
- `auth_type=oauth` now acquires a fresh access token for each upstream MCP request and injects `Authorization: Bearer <token>`.
- A stale/static `add_headers.Authorization` cannot override the OAuth-generated Bearer token.
- Caller Clever Authorization headers remain non-forwarded by the existing MCP header policy.
- `authorization_code` remains explicit fail-closed pending the user-scoped durable token/state implementation.

### Client-credentials compatibility/security behavior
- Default token endpoint authentication: `client_secret_basic`.
- Explicit `client_secret_post` is supported.
- Supports scopes as either a string or string array.
- Supports RFC 8707 `resource` as a string or repeated array values.
- If `resource` is absent, Clever derives the Gateway origin as the default resource.
- If `audience` is configured without an explicit resource, no implicit resource is added (ContextForge-compatible behavior).
- `omit_resource=true` always suppresses resource parameters.
- Token endpoints use the same outbound target policy/private-host controls as MCP upstreams.
- Token endpoint redirects are disabled.
- OAuth response bodies are bounded before parsing.
- JSON and `application/x-www-form-urlencoded` token responses are accepted.
- Access tokens are bounded to 64 KiB and are never surfaced in error messages.
- Retry budget applies only to HTTP 429 and 5xx responses.

### New configuration
- `CLEVER_OAUTH_REQUEST_TIMEOUT_MS` (default 30000)
- `CLEVER_OAUTH_MAX_RESPONSE_BYTES` (default 1 MiB)
- `CLEVER_OAUTH_MAX_RETRIES` (default 3)

### New regression-test source
- `GatewayOAuthTokenProviderTest`
  - Basic auth encoding
  - scope/resource origin derivation
  - audience behavior
  - client_secret_post
  - redirect refusal
  - response-size bound
  - transient retry
- `McpUpstreamOAuthTest`
  - verifies a fresh OAuth Bearer reaches the MCP upstream
  - verifies stale static Authorization does not override it

## Previously completed and retained
- StorageBackend / StoreRegistry / ServiceLoader JDBC module abstraction.
- MySQL as the required database target for the current release; PostgreSQL implementation remains non-blocking.
- MySQL-safe stable hash keys and metadata-driven idempotent migrations.
- MCP 2026-07-28 stateless data plane, Tasks, subscriptions/listen.
- HTTP/1.1, HTTP/2/h2c, HTTP/3/QUIC Netty architecture with virtual-thread business dispatch.
- Gateway federation/discovery/stable refresh.
- Provider-neutral Virtual Server associations.
- Local Tool/Resource/Prompt first-class management, MCP runtime, Search, Server association and portable import/export.
- Local REST Tool passthrough execution and fail-closed unsupported plugin-chain behavior.
- OIDC issuer/JWKS trust-boundary hardening.
- A2A durable model, management API, safe outbound proxy, MCP Tool bridge, Virtual Server/Search integration.
- A2A portable Clever extension export/import and symbolic Server rebind completed in 0.3.10-dev.

## Verification performed for this checkpoint
- ZIP source baseline: restored from validated 0.3.10-dev.
- Pure-JDK compile: `CleverConfig` and `UpstreamTargetPolicy` pass `javac` on JDK 21.
- All Maven POM files parse as XML.
- New source/test files were statically inspected after materialization.
- Full Maven reactor test/package is NOT verified because Maven/dependency resolution is unavailable in the current runtime.
- Real MySQL integration is still a release gate and has not been executed in this runtime.

## Highest-value remaining work toward ContextForge v1.0.7 replacement
1. Authorization Code OAuth: PKCE, durable JDBC state, per-user encrypted access/refresh tokens, refresh and invalid_grant semantics, `/oauth/authorize` and callback wire compatibility.
2. OAuth protected-resource/resource-origin/DCR behavior and exact ContextForge error/wire compatibility.
3. Real MySQL reactor/integration validation and fixing any discovered SQL/JDBC incompatibilities.
4. OpenAPI -> local REST Tool import/generation.
5. A2A task persistence/streaming/UAID/metrics/plugin-binding parity.
6. Audit/metrics/telemetry and CPEX/plugin framework.
7. Console coverage for all management surfaces.
8. Native-image build and real HTTP/1.1/2/3 interoperability/load testing.
9. Strict DNS pinning for outbound requests (current Java HttpClient validation still has DNS re-resolution TOCTOU).
