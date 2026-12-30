# OIDC claim-mapping verification

This comparison covers the inference identity-selection and attribution scope of [#366](https://github.com/funky-eyes/clever/issues/366). The inspected Clever baseline is `936da45d01d660fc9de14e9411f355b85fdce5b4`. The AISIX OSS baseline is `11bf123f094da132ba17c600839583dfdffa925d`, selected by [#354](https://github.com/funky-eyes/clever/issues/354). AISIX `claim_mapping.rs` and `jwt.rs` are byte-identical at the additionally inspected main revision `7c2880d443856c38b00aa6d035ef779cc14c9576` on December 9, 2026.

## Verified behavior

The existing Clever implementation supports the checked mapping and authorization contracts. The added assertions run against that implementation. They extend acceptance evidence for unusable targets, issuer scoping, revocation and opaque identity ownership. Production behavior and database schemas retain their existing contracts.

| Contract | AISIX OSS behavior | Clever behavior and executable evidence |
| --- | --- | --- |
| Verified claims | Signature and provider claim checks run before identity resolution. | `OidcAuthenticator.verifyInference` verifies RS256, issuer, audience and token times before `LlmOidcCallers.verify` evaluates rules. Real HTTP tests reject a wrong signature, audience, issuer and expired JWT with zero upstream requests. |
| Rule scope | Each mapping belongs to its configured JWT provider. | Each profile owns its mappings. A second trusted issuer with the same subject, claims and mapping name selects its own caller and model grants. |
| Rule order | Lower priority wins, then name and resource ID. | Lower priority wins, then name. Duplicate names within an issuer are rejected at configuration load. Tests place the later name first and verify the earlier name wins at equal priority. |
| Conditions | Every condition must match. Accepted values within a condition are alternatives. `exact` requires a string, while `contains` matches string members in an array. | Matching follows the same rules. Tests cover nested arrays with non-string members, alternative values, wrong types, case differences and unmatched claims. |
| Claim lookup | A literal claim name is checked before traversing a dotted path. | A literal dotted string overrides the otherwise matching nested array and prevents the `contains` rule from matching. |
| Direct binding | A direct subject binding takes precedence, including its disabled or expired lifecycle. An ambiguous binding rejects the request. | Direct bindings take precedence over matching rules. Disabled bindings and wrong-team bindings return 401. Duplicate subjects within an issuer reject configuration before discovery. |
| First-match target failure | A missing, disabled or expired selected API key rejects the request. | Missing and expired first-match targets return 401 even when a later rule would admit the same claims. Suspended and revoked mapped callers also return 401. |
| Caller permissions | The selected API key supplies model access and limits. | The selected caller supplies exact-team authorization, model grants and quotas. A mismatched team returns 401, a missing model grant returns 403, and the shared quota returns 429. |
| Revocation during a request | The upstream identity resolver checks the selected key's lifecycle in its snapshot. | In the JDBC fixture, removing the model grant during the first attempt prevents dispatch to the backup. A separate check holds the original authentication snapshot and verifies that the human-delegated caller fails revalidation after suspension or revocation. |
| Identity ownership | AISIX emits JWT subject, provider and mapping attribution in usage telemetry. | Clever persists an opaque identity digest for request-explanation ownership. Two subjects sharing one caller have different digests and isolated explanations/cache entries. Token renewal preserves identity. Issuer and caller changes alter the digest. |

AISIX selection and matching sources are [`ClaimMapping`](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-core/src/models/claim_mapping.rs), [`matching_claim_mapping`, `claim_match_holds` and `resolve_identity`](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/jwt.rs#L394), and the [claim-mapping end-to-end cases](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/tests/e2e/src/cases/claim-mapping-e2e.test.ts).

Clever sources are [`LlmOidcCallers`](../core/src/main/java/icu/funkye/clever/auth/LlmOidcCallers.java), [`OidcAuthenticator`](../core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java), [`AuthService.ApiCaller`](../core/src/main/java/icu/funkye/clever/auth/AuthService.java), [`LlmCallerAccess`](../core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) and [`LlmRequestExplanation`](../core/src/main/java/icu/funkye/clever/llm/LlmRequestExplanation.java).

The real HTTP/H2 assertions are in [`LlmOidcCallerContractTest.bindsSignedDiscoveredIdentityToLiveCallerGrantsQuotasAndUsage`](../core/src/test/java/icu/funkye/clever/auth/LlmOidcCallerContractTest.java). The configuration tests in that class check that each issuer appears once, has at least one binding or mapping and uses an optional unsigned 32-bit priority for each mapping. A mapping requires 1–16 conditions, each with 1–64 accepted values. The parser rejects excess entries. [`LlmSnapshotCallerTest`](../core/src/test/java/icu/funkye/clever/llm/LlmSnapshotCallerTest.java) and [`LlmCallerAccessContractTest`](../core/src/test/java/icu/funkye/clever/llm/LlmCallerAccessContractTest.java) cover the existing caller and grant boundaries.

## Attribution and configuration differences

The existing usage endpoint still aggregates by managed caller. The JDBC explanation owner contains the team, caller, opaque identity digest and local-token flag. Tests inspect those persisted values and exercise exact-team and exact-identity lookup. Attempt diagnostics and explanation decisions exclude the test bearer, raw subject, email, issuer and mapping name. Subjects sharing a caller continue to share its quotas and aggregate usage.

AISIX provides subject/provider/mapping fields in usage telemetry. Clever can attach team-scoped HMAC identifiers to metered attempts. A direct binding records the verified user and issuer without a rule. A claim match also records the selected rule. Two OIDC subjects sharing a caller can be reported separately. The [team report and export](llm-attribution-export.md) keep these fields separate from [request diagnostics](llm-correlation-export.md) and deployment-wide usage delivery.

Clever loads operator-managed issuer profiles at replica startup. [`AuthService.oidcBoundLlmCaller`](../core/src/main/java/icu/funkye/clever/auth/AuthService.java) checks the token and human delegation in the current verified LLM snapshot in the default `memory` mode. In `database` mode, it also rechecks delegation against JDBC. A bootstrap caller uses the snapshot's own check. These fixtures establish neither a deployment-wide revocation deadline nor the ability to recall requests already sent.

AISIX uses resource snapshots for mappings. Clever currently selects the `sub` claim and supports its documented RS256 inference profile. AISIX additionally has provider options such as `identity_claim`, `required_scopes` and `bound_claims`. Those broader provider options require their own scoped comparison before any compatibility claim.

## Verified cost tags

This section compares the current issuer option with [AISIX OSS 3061a56](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jwt.rs#L1042-L1077). It supplements the earlier identity-selection baseline.

- [Issuer selection](../core/src/main/java/icu/funkye/clever/auth/LlmOidcCallers.java) verifies the JWT and resolves a live caller before releasing the selected tags. The optional [selector](../core/src/main/java/icu/funkye/clever/auth/LlmOidcTagClaims.java) prefers literal claim names to dotted paths. Missing, malformed or oversized claims leave the corresponding administrative assignment intact. Array normalization follows the [AISIX tag value rules](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/tags.rs#L11-L94). Clever also restricts configuration names and value shapes to reduce accidental disclosure.
- [Effective labels](../core/src/main/java/icu/funkye/clever/llm/LlmBudgetTags.java) apply to one bound team and caller. Local API tokens keep their existing member layer. An OIDC request can combine up to 32 issuer values, 32 caller assignments and 32 team assignments. The existing V2 journal retains the effective labels and omits the issuer binding object. Review [privacy and storage](llm-registry.md#apply-verified-cost-tags) before enabling this option.
- [LlmOidcTagClaimsTest](../core/src/test/java/icu/funkye/clever/auth/LlmOidcTagClaimsTest.java) (unit) · [LlmOidcTagBudgetTest](../core/src/test/java/icu/funkye/clever/llm/LlmOidcTagBudgetTest.java) (loopback HTTP and JDBC) cover two discovery issuers sharing a caller, direct and mapped subjects, revocation, spoofed headers, both accounting modes, budget denials, charged tag rows and journal replay. [Storage Matrix](../core/src/test/java/icu/funkye/clever/llm/LlmCooldownHttpCrossDatabaseTest.java) also runs the cost-tag scenario in both modes on its PostgreSQL and MySQL databases.

## Reproduce

Use GraalVM JDK 25 and run the focused cases from the repository root.

```sh
mvn -pl core -am -Dskip.installnodenpm=true -Dskip.npm=true \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest='LlmOidcTagClaimsTest,LlmOidcTagBudgetTest,LlmAttributionHttpTest,LlmUsageIdentityTest,LlmUsageAttributionTest,LlmUsageContractTest#h2,LlmOidcCallerContractTest,LlmCallerAccessContractTest#h2,LlmSnapshotCallerTest,OidcAudienceShapeTest,OidcAuthorizedPartyBindingTest' test
```

The contract fixture starts a loopback OIDC discovery/JWKS service, signs synthetic JWTs, serves a loopback model endpoint, uses the production HTTP routes and persists records in H2. This command uses no external identity provider or production account. The PostgreSQL and MySQL scenarios run separately. The comparison is source-based for AISIX, whose Rust runtime was not executed in this verification.
