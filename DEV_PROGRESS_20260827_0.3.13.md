# Clever 0.3.13-dev checkpoint - 2026-08-27

This checkpoint freezes the OAuth Discovery + Dynamic Client Registration implementation pass built on 0.3.12-dev.

## Newly materialized since 0.3.12-dev

- RFC 8414 Authorization Server metadata discovery.
- OpenID Connect `/.well-known/openid-configuration` fallback.
- Exact discovered-issuer validation and existing upstream SSRF/redirect policy reuse.
- Bounded metadata responses, 429/5xx retry and in-process metadata TTL cache.
- RFC 7591 Dynamic Client Registration for Authorization Code Gateways configured with `issuer` but no `client_id`.
- Configurable DCR issuer allowlist checked before discovery when dynamic registration is required.
- DCR registration validates advertised token endpoint auth methods, PKCE S256 support, grant/response types, redirect URI and requested scopes.
- Durable `RegisteredOAuthClient` capability in `GatewayOAuthStore`; runtime remains storage-neutral.
- JDBC persistence for registered clients with SHA-256 issuer keying and exact issuer collision check.
- `client_secret` and `registration_access_token` are AES-GCM encrypted through `SecretCipher`; they are not copied into Gateway JSON.
- Distributed JDBC registration lease prevents normal multi-replica duplicate registrations.
- DCR registration POST is deliberately not automatically retried because RFC 7591 registration is not guaranteed idempotent and a lost success response can otherwise create duplicate clients.
- Authorization transaction state now binds the concrete `client_id`; a client replacement during the browser flow forces a fresh authorization instead of exchanging the code under a different client.
- OAuth JDBC migration v2 invalidates the old short-lived unbound state rows and adds the DCR client/lease tables.
- Added tests for discovery+DCR reuse, multi-provider registration single-flight, allowlist-before-network enforcement, DCR client replacement rejection, encrypted JDBC DCR secrets and lease ownership.

## Added configuration

- `CLEVER_OAUTH_DISCOVERY_ENABLED` (default `true`)
- `CLEVER_DCR_ENABLED` (default `true`)
- `CLEVER_DCR_AUTO_REGISTER_ON_MISSING_CREDENTIALS` (default `true`)
- `CLEVER_DCR_DEFAULT_SCOPES` (default `mcp:read`)
- `CLEVER_DCR_ALLOWED_ISSUERS` (default empty/unrestricted)
- `CLEVER_DCR_TOKEN_ENDPOINT_AUTH_METHOD` (default `client_secret_basic`; supports `client_secret_basic`, `client_secret_post`, `none`)
- `CLEVER_DCR_METADATA_CACHE_TTL_SECONDS` (default `3600`)
- `CLEVER_DCR_CLIENT_NAME_TEMPLATE` (default `Clever ({gateway_name})`)

## Verification boundary

- Pure-JDK changed configuration/value classes compile under JDK 21 with `javac --release 21`.
- Dependency-heavy changed sources were passed through `javac` source parsing/type resolution; unresolved third-party/internal dependency diagnostics remain expected in this environment, with no Java syntax diagnostics observed.
- All Maven POM files parse as XML and OAuth ServiceLoader registrations are checked in this checkpoint pass.
- Full Maven reactor remains **NOT VERIFIED** because this runtime has no Maven and external dependency/DNS access is unavailable.
- Real MySQL migration/integration, IdP interoperability and multi-process DCR concurrency remain release gates.

This is a development recovery checkpoint, not a release-ready build claim.
