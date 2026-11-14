# Clever 0.3.18-dev checkpoint - 2026-08-28

This checkpoint freezes the RFC 9728 Protected Resource Metadata and OAuth authorization-server binding pass built on the 0.3.17-dev safety checkpoint.

## Newly materialized since 0.3.17-dev

- Added RFC 9728 Protected Resource Metadata (PRM) discovery for upstream MCP Authorization Code Gateways.
- Discovery probes the path-specific `/.well-known/oauth-protected-resource{resource-path}` URI first and then the root well-known URI when discovery of the first candidate fails.
- PRM responses require an exact `resource` match with the configured Gateway MCP resource identifier and at least one `authorization_servers` issuer, as required by the MCP authorization profile.
- A single advertised Authorization Server is selected automatically; multiple independent Authorization Servers fail closed and require an explicit `oauth_config.issuer` rather than guessing.
- The validated PRM resource becomes the default RFC 8707 `resource` parameter for authorization and token requests. Explicit `resource`, `audience`, and `omit_resource` compatibility settings retain priority.
- Added `WWW-Authenticate: Bearer ... resource_metadata="..."` handling for upstream OAuth 401 responses. Challenge-selected metadata bypasses normal stale-cache reuse, is SSRF-validated, response-bounded, fetched without redirects, and must match the exact MCP resource URL.
- OAuth challenges are handled before JSON-RPC response parsing so a standards-compliant non-JSON OAuth 401 body cannot mask the authorization condition.
- `client_credentials` 401 challenges never become an interactive per-user authorization flow.
- Explicit `oauth_config.issuer` remains an operator trust pin. If fresh challenge metadata advertises a different issuer, Clever deletes the rejected per-user token and fails with a trust/configuration mismatch rather than silently switching Authorization Servers.
- Added issuer binding to `GatewayOAuthToken`. Authorization Code tokens from code exchange and refresh are associated with the selected/pinned issuer.
- Authorization Code token reuse compares the current PRM/config issuer with the stored token issuer before returning the token. A mismatch is never reused and forces reauthorization.
- Refresh single-flight peer/takeover fallback paths also re-check issuer binding, closing a cross-replica race where a valid token written for another AS could otherwise be accepted after ownership changes.
- Added OAuth JDBC migration v4 and nullable `clever_oauth_token.issuer`. The column is nullable only for legacy endpoint-only Authorization Code Gateways that historically had no issuer; once Clever resolves or pins an issuer, null/different issuer tokens are rejected.
- JDBC save/update/refresh paths persist issuer metadata while access/refresh token material remains AES-GCM encrypted through `SecretCipher`.
- RFC 9728 well-known URI construction preserves existing percent-encoded resource paths and queries instead of double-encoding `%` octets. Issuer canonicalization received the same raw-path preservation fix.
- Added tests for path-specific/root PRM discovery, exact resource validation, multiple-AS rejection, quoted `resource_metadata` challenge parsing, percent-encoding preservation, PRM-to-RFC8414-to-PKCE end-to-end flow, exact MCP resource propagation, issuer-bound token reuse rejection, explicit issuer trust-pin mismatch, client-credentials challenge isolation, and JDBC issuer persistence.

## Added configuration

- `CLEVER_OAUTH_PROTECTED_RESOURCE_METADATA_ENABLED` (default `true`)
- `CLEVER_OAUTH_PROTECTED_RESOURCE_METADATA_CACHE_TTL_SECONDS` (default `300`)

## Compatibility/security notes

- Explicit endpoint-only legacy Authorization Code Gateways (`authorization_url` + `token_url`, no issuer) continue to work and may retain null token issuer metadata.
- For pre-registered static client credentials, production operators should configure `oauth_config.issuer` as the AS trust pin. Dynamically selected PRM Authorization Servers should normally use issuer-scoped DCR or portable Client ID Metadata Documents rather than assuming one static client identifier is valid at unrelated Authorization Servers.
- `WWW-Authenticate` insufficient-scope / automatic scope-escalation handling is not part of this checkpoint; the current challenge path is focused on RFC 9728 resource metadata and invalid/rejected credential recovery.

## Verification performed in this runtime

- `CleverConfig` and `GatewayOAuthToken` compile directly under JDK 21 with `javac`.
- `GatewayOAuthClientResolver`, `GatewayOAuthProtectedResourceResolver`, `GatewayOAuthTokenProvider`, their domain dependencies, and `McpUpstreamClient` compile under JDK 21 against temporary minimal Jackson/MCP type stubs kept outside the source tree: zero compile errors.
- `JdbcGatewayOAuthStore` and `OAuthJdbcModule` compile under JDK 21 against temporary minimal Jackson stubs: zero compile errors.
- Dependency-heavy main/test sources were passed through `javac -proc:none`; unresolved external dependencies are expected in this runtime and no Java syntax diagnostics were observed.
- All Maven POM files parse as XML.
- OAuth JDBC module ServiceLoader registrations are verified to remain present.

## Still not verified

- Full `mvn clean test` / `mvn clean package`: Maven and a usable external dependency cache are unavailable in this runtime.
- Real MySQL migration/integration and multi-process refresh/DCR concurrency.
- Real IdP RFC 9728/RFC 8414/CIMD/DCR/RFC 9207 interoperability.
- Native-image build and HTTP/2/HTTP/3 interoperability remain separate release gates.

This is a development checkpoint, not a release-ready build claim.
