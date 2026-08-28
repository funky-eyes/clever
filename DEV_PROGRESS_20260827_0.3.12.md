# Clever 0.3.12-dev checkpoint - 2026-08-27

This checkpoint freezes the first complete implementation pass of per-user Gateway OAuth Authorization Code support on top of 0.3.11-dev.

## Newly materialized since 0.3.11-dev

- Storage-neutral `GatewayOAuthStore` capability and JDBC implementation/module.
- Durable one-time OAuth state with SHA-256 state lookup, expiry and consumed semantics.
- PKCE S256 authorization flow.
- Per-Gateway + per-user access/refresh token persistence.
- OAuth secrets at rest use the existing AES-GCM `SecretCipher` boundary.
- Authorization Code token exchange, refresh-token rotation support and refresh-skew handling.
- Distributed JDBC refresh lease with opaque owner ids to prevent multi-replica refresh races from overwriting/deleting a successor token.
- Gateway-version binding on authorization state to reject callbacks after Gateway configuration changes.
- Browser/user OAuth endpoints:
  - `GET /oauth/authorize/{id}`
  - `GET /oauth/callback`
  - `GET /oauth/status/{id}`
  - `POST /oauth/fetch-tools/{id}`
  - `DELETE /oauth/authorization/{id}`
- Authorization/revocation requires a real management user session/OIDC identity; API-token/agent identities cannot replace a user's upstream OAuth binding.
- OAuth responses use no-store/no-cache/referrer protections.
- Authorization Code Gateway creation no longer performs an impossible anonymous upstream discovery before user consent.
- `fetch-tools` reuses `gateways.update` authorization because refreshing the federated catalog mutates Gateway-global state.
- Runtime MCP upstream calls resolve the current user's OAuth token; Clever's own inbound Authorization header is not forwarded upstream.
- Added/expanded tests for durable state/token storage, PKCE exchange, version-change rejection, status metadata, refresh behavior, structured authorization-required errors, and deferred Gateway discovery.

## Added configuration

- `CLEVER_OAUTH_STATE_TTL_SECONDS` (default 300)
- `CLEVER_OAUTH_REFRESH_SKEW_SECONDS` (default 60)

Existing 0.3.11 OAuth configuration remains:

- `CLEVER_OAUTH_REQUEST_TIMEOUT_MS` (default 30000)
- `CLEVER_OAUTH_MAX_RESPONSE_BYTES` (default 1048576)
- `CLEVER_OAUTH_MAX_RETRIES` (default 3)

## Verification boundary

- Full Maven reactor remains NOT VERIFIED in the current runtime because Maven is unavailable and external dependency/DNS access is blocked.
- Java source syntax/static checks were used during implementation and identified/fixed an OAuth JDBC record-construction issue.
- This checkpoint is a development recovery point, not a release-ready build claim.
