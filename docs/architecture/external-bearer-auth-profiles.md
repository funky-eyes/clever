# External Bearer authentication profiles (JVM GA proposal)

Status: **external Bearer token-purpose separation: design only / NOT APPROVED / NOT IMPLEMENTED**. This plan targets future changes against the current `main`; #54 is historical and merged. The narrower OIDC `azp` binding fix is already integrated in [#132](https://github.com/funky-eyes/clever/pull/132).
Reference: [IBM ContextForge external M2M API auth and OAuth design](https://github.com/IBM/mcp-context-forge/blob/main/docs/docs/architecture/oauth-design.md). Reference architecture is informative, not proof of Clever parity.

## Problem and current behavior

`AuthService.authenticatePrimary` first attempts local `LocalJwtService.verify`; on *any* local JWT verification failure and when OIDC is configured, it tries `OidcAuthenticator.verify` on the same raw Bearer token. The OIDC verifier validates RS256, JWKS, `iss`, `aud`, expiry and other temporal claims, but does not distinguish OIDC ID Tokens from OAuth JWT Access Tokens. It then resolves a local JDBC user. This is not a standards-defined token-type discriminator. Strict `azp` relying-party checks were merged via [#132](https://github.com/funky-eyes/clever/pull/132); the old [#96](https://github.com/funky-eyes/clever/pull/96) is closed, unmerged and superseded. There is **no published Clever GA release or historical compatibility promise**. Potential token-purpose confusion remains a separate security issue, not a reason to retain ambiguous JWT acceptance.

## ContextForge design to adapt (not blindly copy)

ContextForge separates browser SSO/session tokens, internally issued API JWTs, external IdP API access tokens, and outbound upstream OAuth/token exchange. External API access-token trust requires a global opt-in plus a provider-specific trust flag and dedicated API audience. It verifies signature, issuer, expiry and audience against provider JWKS, rejects ID Tokens on the API access-token path, and maps verified identity to local database authority. Inbound user JWTs are not forwarded upstream as an access token without an explicit exchange. Clever should preserve its own existing session, API token, workload and JDBC RBAC semantics.

## Proposed migration (separate implementation PRs)

1. **Explicit profiles, default off for new external API access-token trust.** Introduce a separate configuration profile (names and format subject to review) with trusted issuer, API resource audience, JWKS endpoint/host policy, accepted signature algorithms, and service-principal policy. Never infer trust from an unsigned `iss` claim: unsigned claims may only select among explicitly configured trust candidates; full verification must precede identity resolution. Fail closed for duplicate issuer ambiguity, missing required configuration and unsupported token types.
2. **Disjoint validation rules.** OIDC ID Token flow: validate ID Token issuer, client audience, and the selected `azp` relying-party policy. External API Access Token flow: validate access-token profile, issuer, *resource* audience, signature, lifetime, and provider-specific token-type evidence. Do not apply ID Token `azp` semantics to access tokens. A `typ: JWT` header alone does not prove token purpose. Avoid heuristic acceptance of ambiguous JWTs. Opaque tokens require a separately approved introspection design; do not treat them as JWTs.
3. **No fallback after a known credential class fails.** Invalid/revoked local session/API/workload tokens must never become external principals. Introduce an explicit dispatch boundary before removing the current fallback. Do not use a failed local signature as evidence that a token is external. Unknown/ambiguous tokens fail closed; a presented Bearer token must not silently switch to another cookie/identity.
4. **JDBC remains authoritative.** External verified identity maps to a locally enabled user/service identity; never trust external admin, roles, team or permissions claims directly. JIT provisioning must be explicitly approved for each profile, especially for client-credentials M2M principals. Local disable/revocation of access must take effect on each authorization decision. Do not cache resolved permissions across a membership change.
5. **Outbound is a separate trust domain.** Gateway-to-upstream OAuth and RFC 8693 token exchange must not reuse inbound bearer verification, forward raw Clever bearer credentials, or use discovery credentials for user invocations.
6. **Pre-GA, fail closed.** There is no released-version compatibility gate. Keep external API Access Token trust disabled unless a dedicated, explicitly tested profile is implemented; choose and verify the supported OIDC/token-purpose configuration before GA. Reject ambiguous tokens instead of introducing a legacy fallback. Only advertise profile types that have explicit product/security scope acceptance and signed-token tests.

## Required tests (signed tokens, local JWKS, and authenticated route)

| Credential/profile | Expected |
| --- | --- |
| Valid Clever session/API token | Existing JDBC authority and revocation; never reinterpreted as external |
| Expired/revoked/tampered local JWT while OIDC configured | Reject; never re-provision as external |
| Valid ID Token with client audience and approved azp | Accept only through approved ID Token profile |
| ID Token offered as API Access Token | Reject |
| Valid external access token with explicitly trusted issuer + API audience | Accept only when opt-in enabled and locally authorized |
| Access token with client audience but wrong resource audience | Reject |
| Access token with valid signature but untrusted issuer/JWKS | Reject |
| Access token with wrong signature, exp, nbf or token-type evidence | Reject |
| Multi-audience access token without ID Token azp | Profile-specific, no automatic ID Token azp requirement |
| Ambiguous JWT or duplicated issuer trust config | Reject |
| External claims asserting admin/team without local authority | No privilege escalation |
| Disabled local user or removed team membership | Reject/lose permissions immediately |
| Concurrent user/service principal and outbound exchange | Preserve principal isolation; no raw token forwarding |

## Release gates

- If external Bearer access-token support is included in initial JVM GA, use independent focused PRs against current `main` for token-purpose dispatch/configuration and signed authenticated end-to-end regressions; require exact-head JVM and real SQL CI. Otherwise explicitly exclude and disable that unverified profile.
- Real IdP-issued ID and API Access Tokens for supported providers, recorded with **redacted** token claims, issuer, audience, typ, client ID and test outcome; no secrets or raw tokens in artifacts.
- Product/security owners decide which external Bearer token purposes are actually in release scope. OIDC `azp` binding is integrated via #132; no prior-version acceptance must be preserved.
- #85 LICENSE/NOTICE redistribution audit is completed and closed. #86 representative independent-host HA/load/soak remains untested and deferred to the release owner. Public GA remains NOT_READY without final scope approval.
