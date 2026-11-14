# Clever 0.3.19-dev checkpoint - 2026-08-28

## Scope

This checkpoint adds the first production-shaped RFC 8693 OAuth 2.0 Token Exchange / On-Behalf-Of data path on top of the OAuth work completed through 0.3.18-dev.

## Implemented

### RFC 8693 token exchange

Gateway OAuth configuration now accepts `grant_type: token-exchange` with:

- `token_url`
- `client_id` / `client_secret`
- `token_endpoint_auth_method` (`client_secret_basic` or `client_secret_post`)
- `target_audience`
- optional `scopes`
- `subject_token_source` (`inbound_user_jwt` by default, or `user_oauth_token`)
- `subject_token_type`
- `requested_token_type`

The token request sends the RFC 8693 token-exchange grant, subject token, token types, audience and scopes through the existing bounded OAuth token endpoint client.

### Credential isolation

For `inbound_user_jwt`, the incoming Bearer credential is accepted only after normal Clever authentication has produced an authenticated principal. The provider additionally requires JWT compact serialization and rejects bootstrap/anonymous or opaque credentials.

The original inbound Authorization value is never copied into upstream MCP headers. It is only supplied to the OAuth provider as token-exchange input; the upstream MCP server receives only the exchanged Bearer access token.

`Authorization` remains a protected upstream header, so static Gateway `add_headers.Authorization` and inbound client headers cannot override the generated OAuth credential.

### Existing user OAuth token source

`subject_token_source=user_oauth_token` can exchange an existing, non-expired, per-user Gateway OAuth access token. This supports migration/chaining scenarios without exposing that credential to the MCP upstream.

### Cache, single-flight and failure control

Added a bounded per-process token-exchange cache:

- positive TTL follows `expires_in` with a 5-second safety skew;
- concurrent misses for the same trust context are single-flighted;
- failures use a short negative cache to prevent token endpoint hammering;
- upstream MCP HTTP 401 invalidates the exchange cache and triggers exactly one fresh exchange/retry;
- a second 401 clears the fresh token and fails instead of looping.

The cache key binds:

- Gateway ID;
- Clever user ID;
- target audience;
- SHA-256 fingerprint of the subject token;
- SHA-256 fingerprint of the exchange configuration.

The configuration fingerprint covers token endpoint, client ID, client secret, client-auth method, subject source, subject/requested token types and scopes. Raw subject tokens and client secrets are not retained in cache keys. A Gateway OAuth configuration or client-secret rotation therefore cannot reuse a token minted under the previous trust boundary.

### Gateway lifecycle

Token-exchange Gateways are caller-scoped like authorization-code Gateways:

- create/update validates the static token endpoint/configuration boundary first;
- create does not perform an anonymous upstream discovery call;
- an explicit refresh with an authenticated inbound request can populate the upstream catalog;
- update/import validation occurs before persistence for token-exchange egress/configuration errors.

### Configuration

New environment controls:

- `CLEVER_OAUTH_TOKEN_EXCHANGE_NEGATIVE_TTL_SECONDS=5`
- `CLEVER_OAUTH_TOKEN_EXCHANGE_MAX_CACHE_ENTRIES=10000`

## Tests added

`GatewayOAuthTokenProviderTest` now covers:

- RFC 8693 form and Basic client authentication;
- same JWT cache reuse;
- rotated JWT cache isolation;
- OAuth configuration/client-secret rotation cache isolation;
- concurrent single-flight;
- negative caching after token endpoint failure;
- rejection of opaque/bootstrap credentials before contacting the IdP;
- `user_oauth_token` subject source;
- rejection of non-Bearer token-exchange responses.

`McpUpstreamOAuthTest` adds an end-to-end boundary test proving:

- raw inbound JWT reaches the token endpoint as `subject_token`;
- raw inbound JWT never reaches the MCP upstream;
- the first exchanged token can be rejected with 401;
- Clever exchanges again and retries once with the fresh token.

## Verification performed in this environment

The current execution environment has JDK 21 but no Maven executable/wrapper dependency cache, so a full reactor cannot be claimed.

Performed instead:

- `CleverConfig.java` direct JDK 21 compilation: PASS.
- OAuth provider/cache main chain compilation with temporary Jackson type stubs: PASS, 0 errors.
- `McpUpstreamClient` + `GatewayRequest` compilation against the OAuth output: PASS, 0 errors.
- `GatewayRegistryService` compilation with temporary Jackson/notification type stubs: PASS, 0 errors.
- standalone executable cache harness: PASS; verifies configuration fingerprint isolation, absence of raw subject/client-secret material from cache keys, and concurrent single-flight.
- all four Maven POM files XML-parse successfully.
- OAuth JDBC ServiceLoader registrations remain present.

Temporary compile stubs and harnesses live only under `/tmp` and are not part of this checkpoint.

## Not yet release-validated

Still required before a release-ready claim:

- full `mvn clean test` / `mvn clean package` reactor;
- real MySQL migration/integration tests;
- interoperability with a real RFC 8693 Authorization Server;
- multi-replica token-exchange cache/single-flight (current cache is process-local);
- token-exchange audit/metrics parity with the broader ContextForge surface;
- native-image build and the existing HTTP/2/HTTP/3 interoperability gates.
