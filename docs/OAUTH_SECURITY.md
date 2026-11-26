# OAuth, OIDC and outbound security

This document summarizes the checked-in architecture, **not a security certification**. Source entry points: [AuthService](../core/src/main/java/icu/funkye/clever/auth/AuthService.java), [OIDC authenticator](../core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java), [Gateway OAuth clients](../core/src/main/java/icu/funkye/clever/upstream), [target policy](../core/src/main/java/icu/funkye/clever/upstream/UpstreamTargetPolicy.java).

## Identity and permission boundary

- Local signed JWT / interactive sessions and external OIDC authentication are distinct credential paths. Validate external signature, issuer, audience and configured JWKS trust; do not infer compatibility from parsing a JWT alone.
- API tokens, Users, Teams, Virtual Servers and first-class Workloads are subject to explicit RBAC and audience scope. A delegated Workload can only narrow the effective User permissions, not gain administrator bypass.
- Session revocation, logouts and anonymous 401 assertions require **real runtime** acceptance on the exact artifact.
- OIDC `azp` relying-party binding is integrated in [PR #132](https://github.com/funky-eyes/clever/pull/132); historical PR #96 is closed unmerged. That does **not** implement a distinct OAuth resource-server Access Token verifier. For the initial JVM GA, external IdP-issued API Access Tokens are an optional, unimplemented integration, not a release prerequisite. See [profile boundary](architecture/external-bearer-auth-profiles.md).

## Gateway credential modes

| Mode | Core behavior / boundary |
| --- | --- |
| `client_credentials` | Server-to-server scoped token and bounded endpoint responses; a rejected token is invalidated for future calls, not replayed for the same MCP request |
| `authorization_code` | Per-user PKCE S256, single-use durable state, issuer-bound access/refresh tokens, refresh leases |
| `token-exchange` | RFC 8693 / on-behalf-of; verified inbound user token or stored user OAuth token as subject; only exchanged Bearer token reaches upstream |

The Authorization Code path supports RFC 9728 protected-resource metadata, RFC 8414 and OIDC discovery, RFC 9207 response issuer binding, Client ID Metadata Documents (CIMD) and fallback RFC 7591 Dynamic Client Registration (DCR). Configured `oauth_config.issuer` is a **trust pin**: a 401 challenge cannot silently switch issuers. Dynamic client credentials remain in encrypted durable storage; DCR registration is lease-fenced and non-idempotent POST is not blindly retried.

An example per-user Gateway credential configuration:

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

Exchange uses `grant_type=token-exchange`, an explicitly configured `token_url`, `client_id`, `client_secret` and `target_audience`; never expose user Bearer credentials as a generic upstream passthrough header. Exchange cache keys use credential/configuration fingerprints, not raw secrets; a rejected 401 evicts/fences affected cache state.

Following [AISIX's token cache](https://github.com/api7/aisix/blob/1e5bc7b93f5bf8e58fdc2f119ac8db6bad9415da/crates/aisix-mcp/src/token_cache.rs), access tokens are ordinary strings in process memory, while diagnostic string representations of token-bearing records do not disclose their values. AISIX deliberately omits Rust `Debug` for its cached tokens; Java records generate `toString()` by default, so Clever overrides it for OAuth token and authorization-state records. This is a diagnostic-output safeguard, not encryption of in-memory tokens. AISIX's [shared-store contract](https://github.com/api7/aisix/blob/1e5bc7b93f5bf8e58fdc2f119ac8db6bad9415da/crates/aisix-mcp/src/shared_store.rs) delegates encryption at rest to the backend; Clever's configured JDBC secret encryption remains a separate storage behavior.

## Explicit boolean settings

Do not use `1`, `yes`, or misspelled values for Clever security toggles.
The core configuration rejects values other than `true` or `false`
(case-insensitive, surrounding spaces allowed). In particular,
`CLEVER_AUTH_REQUIRED=treu` must fail startup, never disable
authentication by accident. Missing settings still retain their documented
defaults. This input validation is **not** a substitute for approving
the deployed OAuth, DCR, and OIDC feature scope.

## Configuration guardrails

- Set `CLEVER_OIDC_ISSUER` with `CLEVER_OIDC_AUDIENCE`; optionally use a pinned `CLEVER_OIDC_JWKS_URI`.
- Both extracted JVM and Native `bin/clever` launchers default outbound OAuth discovery, protected-resource metadata, DCR, auto-registration and OIDC JIT provisioning to `false` unless configured explicitly. Direct source JARs and bare Native executables retain their existing defaults; private `conf/clever.env`, properties or environment variables can opt these paths in. Review real IdP compatibility and effective settings before enabling optional integrations.
- Pin trusted DCR issuers via `CLEVER_DCR_ALLOWED_ISSUERS` for production use. `CLEVER_DCR_ENABLED` and `CLEVER_DCR_AUTO_REGISTER_ON_MISSING_CREDENTIALS` need deliberate policy review.
- Review `CLEVER_OAUTH_REQUEST_TIMEOUT_MS`, `CLEVER_OAUTH_MAX_RESPONSE_BYTES` and `CLEVER_OAUTH_MAX_RETRIES` as workload-specific bounds.
- `CLEVER_ENCRYPTION_KEY` protects stored OAuth secrets, Tasks and sensitive journal payloads; use separate dedicated `CLEVER_EXPORT_SECRET` where possible.
- The [outbound target allowlist](CONFIGURATION.md#outbound-target-policy) applies to discovery, token endpoints and gRPC/REST, not only MCP Tools.

## Audit and propagation

Identity propagation builds `io.clever/identity` and optional signed headers **from authenticated Clever principals**, strips caller-supplied reserved identity fields, and does not forward human or Workload tokens. See [Workload propagation](WORKLOAD_IDENTITY_PROPAGATION.md). Logs, metrics, traces, exported configuration and audit must stay redacted, bounded and low-cardinality. See [operations](OPERATIONS.md).
