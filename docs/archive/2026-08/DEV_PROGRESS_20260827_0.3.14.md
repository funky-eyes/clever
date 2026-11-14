# Clever 0.3.14-dev checkpoint - 2026-08-27

This checkpoint freezes the DCR operational-hardening and management-plane pass built on 0.3.13-dev.

## Newly materialized since 0.3.13-dev

- Added ContextForge-shaped DCR administration routes:
  - `GET /oauth/registered-clients`
  - `GET /oauth/registered-clients/{gateway_id}`
  - `DELETE /oauth/registered-clients/{client_id}`
- Added explicit `admin.oauth_clients:read` / `admin.oauth_clients:delete` checks and reject team/public-narrowed API tokens for the global DCR credential catalog.
- Management responses expose only `client_secret_set` and `registration_access_token_set`; secret values are never serialized.
- Added `RegisteredOAuthClientMetadata`, a non-secret management projection. JDBC management queries no longer select or decrypt DCR ciphertext merely to list registrations.
- Added secret-redacted `RegisteredOAuthClient.toString()` to reduce accidental credential leakage in diagnostics.
- Added fenced DCR persistence: a registration result is saved only while the caller still owns the distributed registration lease.
- Admin deletion invalidates the matching registration lease first, preventing an old in-flight registration from recreating a just-deleted local record.
- Added deterministic ambiguity handling for destructive lookup by `client_id`: if the same issuer-local client id appears under multiple registrations, Clever returns `409` instead of guessing which registration to delete.
- Added `CLEVER_DCR_REQUEST_REFRESH_TOKEN_WHEN_UNSUPPORTED` (default `false`). By default `refresh_token` is requested only when metadata advertises it; the compatibility flag opts in when `grant_types_supported` is absent.
- Added an explicit OIDC discovery fallback test after RFC 8414 discovery failure.
- Added a DCR non-idempotency regression test proving registration POST is not retried after an HTTP 5xx even when the general OAuth retry budget is non-zero.
- Added JDBC regression coverage proving metadata listing succeeds even when stored DCR ciphertext is deliberately invalid, demonstrating that the management projection does not decrypt secrets.
- Added stale-owner lease takeover coverage for DCR credential writes.

## Compatibility notes

- The three registered-client route shapes and permission names match ContextForge v1.0.7.
- OAuth `client_id` is issuer-local by specification. Clever intentionally returns `409` for an ambiguous DELETE-by-client-id rather than deleting an arbitrary registration.
- Clever's current identity model injects `*` for a database `is_admin` principal. ContextForge v1.0.7 can distinguish `is_admin` from role-granted OAuth-client permissions more finely; exact parity there would require a broader Clever identity/RBAC model change rather than an OAuth-local special case.
- Provider-side RFC 7592 de-registration is not part of these three ContextForge-compatible registered-client management routes; this checkpoint deletes/fences the local durable registration record only.

## Verification boundary

- Pure-JDK OAuth/configuration/store value classes compile under JDK 21 with `javac --release 21`.
- `JdbcGatewayOAuthStore` compiles under JDK 21 against temporary minimal Jackson type stubs, validating the Java/JDBC/interface shape without modifying project sources.
- All Maven POM files parse as XML and OAuth ServiceLoader registrations remain present.
- Added/updated JUnit sources cover DCR refresh-grant negotiation, OIDC fallback, non-retried registration, secret-redacted management metadata, and registration lease fencing.
- Full Maven reactor remains **NOT VERIFIED** because this runtime has no Maven and no usable external dependency/DNS path.
- Real MySQL migration/integration, real IdP DCR interoperability and true multi-process concurrency remain release gates.

This is a development recovery checkpoint, not a release-ready build claim.
