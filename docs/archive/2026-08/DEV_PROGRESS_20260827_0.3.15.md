# Clever 0.3.15-dev checkpoint - 2026-08-27

This checkpoint hardens the Gateway Authorization Code client for the MCP 2026-07-28 authorization profile, building on 0.3.14-dev.

## Newly materialized since 0.3.14-dev

- Added Client ID Metadata Document (CIMD) negotiation. When validated AS metadata advertises `client_id_metadata_document_supported=true`, Clever prefers an HTTPS metadata-document URL as `client_id` and uses public-client token authentication (`token_endpoint_auth_method=none`).
- Preserved durable DCR registrations as the highest-priority existing credential so an upgrade does not silently replace an already-consented client identity.
- Added self-hosted CIMD documents at `GET /oauth/client-metadata/{gateway_id}` behind `CLEVER_OAUTH_CLIENT_METADATA_BASE_URL`. The document publishes the exact URL as `client_id`, redirect URI, authorization/refresh grants, code response type and no shared secret.
- Added per-Gateway external `client_metadata_url` support for deployments that host client metadata outside Clever.
- Added Client Identifier URL validation: HTTPS, non-root path, no userinfo/fragment/dot path segments.
- Added RFC 9207 authorization-response issuer binding. The exact validated AS metadata issuer and the `authorization_response_iss_parameter_supported` capability are persisted in the same durable single-use state as PKCE.
- Callback issuer validation runs before processing provider `error` fields and before token redemption. A present `iss` is always compared by simple string equality; a missing `iss` is rejected when AS metadata advertised it as supported.
- Added OAuth JDBC migration v3 for `expected_issuer` and `authorization_response_iss_required`. Existing short-lived states are invalidated instead of being grandfathered without a trustworthy issuer binding.
- Tightened AS metadata validation to require explicit PKCE `S256` advertisement.
- Tightened AS metadata issuer validation to exact equality with the issuer used for the well-known request; no scheme/host/default-port normalization is applied to that comparison.
- Completed MCP 2026-07-28 OIDC fallback ordering for path-bearing issuers: RFC 8414 path insertion, OIDC path insertion, then OIDC path append.
- Added DCR `application_type`; loopback redirect URIs become `native`, other HTTP(S) redirect URIs become `web`, with explicit `native|web` override support.
- Fixed a latent pre-0.3.15 compile defect in `GatewayOAuthClientResolver`: its DCR path referenced `requireStore()` without a method definition. The storage-availability guard is now concrete.

## Verification boundary

- `CleverConfig` and `GatewayOAuthState` compile with JDK 21 using `javac --release 21`.
- `GatewayOAuthClientResolver` + `GatewayOAuthTokenProvider` and their project dependencies compile with JDK 21 against temporary minimal Jackson type stubs kept outside the project tree.
- `JdbcGatewayOAuthStore` + `OAuthJdbcModule` compile with JDK 21 against temporary minimal Jackson stubs.
- `GatewayOAuthApi` compiles against temporary routing/auth/Jackson/provider stubs.
- Updated test sources have no Java parse/syntax diagnostics in a dependency-free `javac -proc:none` pass.
- All Maven POM files parse as XML.
- Added/updated JUnit coverage for CIMD-over-DCR priority, public-client token exchange, RFC 9207 issuer validation, strict PKCE discovery metadata, self-hosted CIMD shape, DCR `application_type`, and JDBC issuer-bound state persistence.

## Still not verified in this runtime

- Full `mvn clean test` / `mvn clean package`: Maven and external dependency resolution are unavailable in this execution environment.
- Real MySQL migration and reactor integration.
- Real IdP CIMD/DCR/RFC 9207 interoperability.
- Native-image build and HTTP/2/HTTP/3 interoperability remain separate release gates.

## Next protocol gap

MCP 2026-07-28 requires clients to discover authorization servers through RFC 9728 Protected Resource Metadata (including `WWW-Authenticate: Bearer resource_metadata=...` handling and well-known fallback). Clever still accepts an explicit Gateway `issuer`; that is the next authorization-conformance block.
