# JVM GA Release Runbook

This document governs **GraalVM 25 JVM / shaded JAR GA only**. It does not claim Native Image GA.
The independent `JVM Release Candidate` and original `Release Candidate` workflows guard different deliverables.

**UI scope:** The current console exposes interactive login, bearer credentials and Gateway management. Migrating all of these widgets to Ant Design does not imply that every backend MCP/OAuth/A2A/Plugin API has a corresponding graphical page. Other management capabilities remain API-first until explicitly implemented and accepted.

## Proposed first JVM GA feature boundary (review required)

This is a **release-scope proposal**, not an approved compatibility guarantee or
proof that every branch is secure. Product and security owners must approve the
final enabled/disabled list and verify the shipped **effective** configuration
before making a public GA claim. The authoritative changing acceptance state is
[GA ledger #72](https://github.com/funky-eyes/clever/issues/72).

| Category | Proposed first JVM GA commitment / action |
| --- | --- |
| Core runtime | Java 25 shaded JVM distribution; authenticated Netty/MCP 2026-07-28 Tool discovery and calls, documented Local/Federated/OpenAPI examples, current RBAC/Workload checks, and JDBC on PostgreSQL/MySQL (**PostgreSQL** is the installed JVM default; MySQL requires an **independently supplied Connector/J 9.7.0** placed in operator-only `libs/`, with no extra driver path setting). The Clever JVM bundle must not include the GPLv2 MySQL driver. Evidence must be tied to the **final** release SHA, not this provisional statement. |
| Operations | Exact-candidate startup, package/provenance, real SQL migration, JWT revocation, bounded two-JVM failure recovery and **documented** backup/upgrade limits. Multi-host load/soak and release-owner SLO acceptance remain blocked by [#86](https://github.com/funky-eyes/clever/issues/86). |
| Console | Login and Gateway administration that is actually implemented/tested. Unimplemented backend-feature pages remain API-first; complete ContextForge UI parity is **not** promised. |
| Explicit optional features | `CLEVER_DIRECT_PROXY_ENABLED`, `CLEVER_DIRECT_PROXY_TASKS_ENABLED`, `CLEVER_DIRECT_PROXY_MRTR_ENABLED` and `CLEVER_MCP_APPS_ENABLED` default **false** in code. MRTR does not activate merely because its SQL table exists. Rate limiting also defaults off; external MCP plugins require explicit JSON configuration. Do not silently expand the GA promise by enabling these. |
| OAuth/DCR feature decision | `CleverConfig.fromSystem()` **still** defaults OAuth discovery, protected-resource metadata, DCR, and DCR auto-registration to `true` for direct source/JAR compatibility. The **packaged JVM `bin/clever` launcher** instead defaults those four switches (and OIDC JIT) to `false` unless explicitly configured. Native/AOT remains unchanged. This is a proposed core-only deployment profile, **not product/security approval**: owners must accept the effective release configuration or explicitly opt into and validate optional flows, including compatibility impacts. |
| External IdP Bearer and OIDC integration | **External IdP-issued API Access Token acceptance is NOT a first JVM GA prerequisite.** ContextForge itself keeps this integration default-off (and requires per-provider opt-in); our packaged JVM must not advertise such support. `CLEVER_OIDC_ISSUER`/`CLEVER_OIDC_AUDIENCE` are absent by default; packaged-JVM OIDC JIT defaults off. The current optional generic RS256 Bearer fallback does **not** implement a standards-compliant, purpose-separated OAuth resource-server profile, so enabling it requires separate scope and security testing. Without such tests, leave this profile unconfigured in the GA deployment. |
| Out of scope for initial JVM GA | AOT/Native Image binaries, blanket ContextForge parity, guaranteed cross-semver upgrade or downgrade/automatic rollback, and unmeasured production capacity/availability. |

**Fail-closed configuration invariant:** Java 25 startup now rejects malformed
boolean environment values (for example `CLEVER_AUTH_REQUIRED=treu`)
instead of silently parsing them as `false`. This applies to the core
authentication, OAuth/DCR, OIDC, network and Root switches and to MCP
rate-limit, durable data-plane audit, and Vault credential enable flags.
Operators must explicitly use `true` or `false`. An absent or blank
setting retains its prior default; this fix does **not** silently change
the supported GA feature set. The ordinary JVM CI additionally exercises
malformed auth and DCR values against the *packaged* application entrypoint.

**OIDC relying-party binding (integrated in #132; distinct from OAuth API authentication):** A JWT with multiple `aud` entries
must carry `azp` equal to Clever's configured OIDC audience; a present `azp`
must always match. Malformed, absent-for-multiple-audiences, or mismatched `azp`
values are rejected. This is a deliberate strict policy and does not claim
that OIDC Core makes `azp` universally mandatory. The repository has no
published GA backward-compatibility requirement: do not add legacy fallback
switches to accept ambiguous tokens. **Scope caveat:** the current external
Bearer JWT authentication path does not establish ID Token versus resource
Access Token purpose; the merged check fixes relying-party binding, not that separate
security boundary. Do not claim general external OAuth Access Token support
until a dedicated purpose/audience verification design and tests exist.

**Standards and release boundary:** Outbound OAuth client/DCR features, Clever-issued
local API tokens, optional external IdP API Access Tokens and OIDC browser
ID Tokens are different credential roles. Neither OAuth nor OIDC Core requires
a gateway to accept external IdP Access Tokens to publish its core JVM GA.
If we later add JWT access-token support, use the **RFC 9068 profile** (which
applies to JWT access tokens, not every possible opaque OAuth token): pin
trusted issuer and JWKS, require `typ=at+jwt`/`application/at+jwt` and the
**resource-server** audience, validate signature/algorithm and required time
and identity claims, and enforce local JDBC authority. Per **RFC 8725 §3.12**,
ID Tokens and Access Tokens require mutually exclusive validators: do not
accept an OIDC ID Token with client-ID `aud` as a resource API bearer, and do
not apply the ID Token `azp` rule to Access Tokens. OIDC browser sign-in, if
implemented, must independently validate client audience, ID Token, state,
nonce and callback-bound authorization code/PKCE. No compatibility shim or
mandatory Keycloak E2E gate is justified for a profile excluded from first GA.

### Release-scope sign-off, before public promotion

1. Product/security owners confirm the exact supported APIs, protocols,
   opt-in paths and exceptions; write down the **actual active environment
   values**, not only the defaults of individual settings classes.
2. Re-run authenticated positive and negative-path tests for every
   **enabled** externally exposed OAuth/DCR/SSO/mTLS/Plugin/Direct Proxy path;
   if excluded, verify its explicit off-configuration and absence from the
   advertised user-facing scope. Never claim exclusion solely from this table.
3. Keep durable MySQL/PostgreSQL and JVM first. Approve [#86](https://github.com/funky-eyes/clever/issues/86)
   load/soak evidence and [#85](https://github.com/funky-eyes/clever/issues/85)
   LICENSE/NOTICE/third-party attributions separately.
4. After any code, example or document changes, validate a new exact tree,
   both automatic workflows and the **new** independent JVM RC before GA;
   the older Draft RC cannot be promoted on behalf of a different source tree.

## Prerequisites

1. Migrate the existing management console fully to Ant Design **6.6.5**.
2. Commit the npm-generated `console/src/main/frontend/package-lock.json` and switch Maven's frontend install to `npm ci`. Verify a clean install with the exact Node/npm toolchain.
3. Require both automatic jobs green on one exact SHA: `GraalVM 25 JVM and Native Static Checks` and `Storage Matrix`.
4. Inspect **real runtime logs**, not just green workflow headings: MySQL 8.4/PostgreSQL, packaged GraalVM 25 `bin/clever` (empty-`libs/` PostgreSQL via `java -jar`, user-supplied MySQL driver via validated classpath), Netty QUIC/JNI, TLS + ALPN `h3`, HTTP/3 authenticated/anonymous behavior, JWT revocation, Local/Federated MCP and OpenAPI Tool calls.
5. Finish and document release-grade upgrade, restart/recovery, failure-mode and configuration compatibility checks.

## Freeze the version

After these prerequisites, freeze the four Maven reactor POMs (root, dependencies, console and core) at `0.3.41`. Update README development version examples. No reactor POM may retain `-SNAPSHOT`.
Create a canonical single-parent commit from the final validated tree as specified in `docs/release-candidate.md`. Re-run both automatic JVM workflows on the canonical SHA.

Start the independent JVM RC gate **only after both automatic checks are green on the canonical SHA**. Prefer an annotated `jvm-rc-0.3.41-<SHA>` tag on that exact canonical commit. Do not tag an unverified development SHA or attempt RC with a SNAPSHOT Maven version.

If the GitHub integration cannot create annotated tags, the JVM RC workflow also supports a **one-shot candidate branch** named `jvm-rc-0.3.41-<CANONICAL_SHA>`, created at the exact canonical commit. It verifies both the frozen Maven version and the exact checked-out commit against the ref name. A branch repointed to any other SHA fails the identity check. Use **either** the tag **or** the branch for a candidate, never both, to avoid duplicate full JVM acceptance. The branch is an RC execution ref, **not** a release tag; an annotated `v0.3.41` tag is still required for GA publication.

The RC identity preflight reads checked-out POM XML and Git ref metadata using Python's standard library, avoiding network-dependent Maven Help Plugin resolution before acceptance. The later full Maven test and package steps still validate the real GraalVM 25 reactor.

## Exact JVM candidate gate

`.github/workflows/jvm-release-candidate.yml` performs:

- Exact SHA, tag identity, frozen Maven version and Netty dependency-policy validation
- Full GraalVM 25 Maven tests against real PostgreSQL and MySQL services
- Reuse of packaged shaded JVM JAR built from the exact candidate
- A fresh MySQL database and ephemeral JWT/QUIC/bootstrap credentials
- `scripts/smoke-native.sh` with `CLEVER_SMOKE_RUNTIME=jvm`, exercising HTTPS, QUIC/JNI, HTTP/3 ALPN h3, JWT revocation, authenticated and anonymous MCP, Local/Federated MCP Tool execution and OpenAPI
- Real HTTPS 200 /console/ plus independently fetched Vite JS/CSS assets with correct MIME types
- **Release-only recovery** of the same installed JVM archive against the same populated MySQL schema: first verify persisted Gateway, Local Tool and OpenAPI Tool records and HTTP 401 for anonymous management, then force-kill the verified JVM with `SIGKILL`, restart the exact same launcher, and repeat persistence/RBAC checks. This proves recovery after abrupt process loss, **not** full upgrade/downgrade or in-flight transaction recovery.
- **Release-only MySQL backup/restore:** after JVM crash recovery, dump the already-smoked disposable MySQL schema into a private Runner temp file, restore into a **different** disposable schema, and start the **same tested JVM package** once. Require persisted Gateway/Local/OpenAPI Tool listings and anonymous HTTP 401. Never upload the secret-containing dump or rebuild the JAR; the command prints its SHA-256 and immediately removes the dump. This proves **same-version MySQL logical backup recovery only**. Older-version-to-newer-version upgrades and cross-version rollback remain separate release evidence gaps.
- **PostgreSQL-first backup/restore gate (new; evidence required):** regular Storage Matrix and the JVM-only exact-candidate RC now exercise the PostgreSQL-backed installed JVM using the same authenticated HTTP/3/MCP smoke, then capture a bounded `pg_dump --format=custom` to an ephemeral private Runner file, restore into a distinct fixed PostgreSQL database with `pg_restore --single-transaction --exit-on-error`, and launch the **identical JAR/package once** against the restored data. Require durable Gateway/Local/OpenAPI Tools and anonymous HTTP 401; the source database is never dropped or overwritten. Neither workflow uploads the secret-containing dump. This proves **same-version, single-instance logical backup restoration only when the exact run succeeds**, not PITR, recovery under load, failover, cross-version upgrades, or independent-host availability. The combined Native RC deliberately stops PostgreSQL and cannot be substituted for this JVM-only gate.
- **SHA-pinned previous-to-current JVM binary gate (release-only):** Fetch the independently verified **Draft 0.3.41 JVM candidate** built from commit `b7cf117c3c0acce0b1a5c8b4fbd146a993b41321` (JAR SHA-256 `2a2a71cf6980666eb2e7d1b96b8dc10ba006cfe5cbf66e5f529ebf67d981bd99`). In a third isolated disposable MySQL schema, the old executable creates Gateway/Tool data, and the new exact-candidate executable starts on that **same** schema and must preserve stable database IDs, migration-history entries, anonymous management HTTP 401, and **real authenticated TCP/TLS MCP `tools/call` execution** for the persisted Local Tool and Federated Gateway Tool. The tested predecessor and successor have the **same semantic version 0.3.41**, so this is genuine **cross-build, same-version binary upgrade evidence**, not a historical semver upgrade, old database fixture, supported downgrade or AOT equivalence. A previous **released version** and its authentic database baseline are still necessary to claim full cross-version GA compatibility. The snapshot tracks three distinct persisted identities: Gateway in `clever_gateway`, Local Tool in `clever_local_tool`, and gateway-discovered Federated Tool in `clever_tool` (joined by `gateway_id`). It must not look for Local Tools in the registry `clever_tool` table. The old JVM must first execute its own seeded Local/Federated Tools and create a durable, authenticated JWT Session. The current JVM and its next restart must both accept the identical historic Session JTI and execute the persisted Tools. Migration witnesses include the complete `clever_schema_migration` and legacy `clever_schema_version` histories, with description SHA-256 and `applied_at`, not just module/version numbers. Any already-applied row rewrite or deletion blocks upgrading; new migrations are allowed. The restart must not change stable SQL IDs or any migration-history witnesses; after the restart the historic Session must be revoked, with both its session and management routes returning HTTP 401. JWT/bootstrap secrets are ephemeral to the RC, the previous JAR is used as-is, and no extra HTTP/3/QUIC/Native test run is added. This remains a **0.3.41 → 0.3.41 cross-build** gate, not semantic-version upgrade or downgrade evidence.
- **Legacy core history bridge:** H2 (PostgreSQL/MySQL/H2 modes) and real PostgreSQL/MySQL acceptance now simulate an old `clever_schema_version`-only core history by removing its duplicated modular rows, then verify that current startup rebuilds the module-history bridge *without reapplying DDL* and preserves the existing Gateway/Resource records. This validates history-format compatibility and idempotent bridge behavior. It **does not** execute a genuine older Clever binary or prove a real cross-version upgrade of historical schema bytes; a pinned previous-version runtime and representative source database backup remain mandatory for that GA claim.
- **Database downgrade fence:** prior to any pending migration DDL, the JDBC migrator rejects applied migration versions it does not recognize in every loaded module or the legacy core history, **and rejects any persisted module ID not loaded by this binary**. H2 and real PostgreSQL/MySQL tests verify this fail-closed check; it **prevents an unsafe older binary from starting** but does not provide a rollback mechanism, backup, or evidence of prior-version forward compatibility.
- Unchanged tracked sources and independent JAR/checksum/provenance verification

The workflow **must not run Native Image** or package any native executable. The later Native GA workflow stays separate.

## JVM and AOT deployment packages

A Seata-style `distribution/` facility assembles **two distinct** Linux-amd64
installable archives from exact candidate inputs, preserving the same launch
script, non-secret configuration template and operations layout.
The JVM RC unpacks the *actual* JVM tarball and runs its required strict
Logback/MySQL/QUIC/HTTP3/MCP smoke through `bin/clever run`. The same
installed package is then restarted against the populated database after
verifying its bundled JAR matches the exact original candidate. JVM ships its
Java 25 shaded JAR under `lib/`; AOT ships the platform-specific executable
under `bin/`, without requiring a Java runtime. See
`distribution/README.md` for packaging, independent verification and operator
commands. Distribution assembly never rebuilds release binaries and cannot
substitute for the independent JVM or Native Image smoke.

The package format is currently an internal release candidate capability.
**Public JVM GA** requires the project's conjunctive
`Apache-2.0 AND LicenseRef-Anti-996-1.0` declaration in
[LICENSE](../LICENSE), [NOTICE](../NOTICE), and both full texts in
[LICENSES](LICENSE_POLICY.md), plus relevant third-party attributions.
The release-grade packager and
`scripts/verify_release_legal.py --release-grade` verify the legal files
byte-for-byte in each candidate archive, not ownership, enforceability or
third-party compliance. See [licensing policy](LICENSE_POLICY.md) and
[release integrity](GA_RELEASE_LEGAL_GATE.md). No ASF vote is required.
Any change to license terms requires a **new exact-SHA JVM RC**; never
repackage or promote old Draft assets.

## Artifacts and promotion

Exact uploaded JVM RC assets are four files:

- `clever-core-0.3.41.jar`
- `clever-0.3.41-jvm-linux-amd64.tar.gz` — Seata-style, installable JVM distribution
- `jvm-candidate.txt` — SHA, tree, frozen Maven version, JVM runtime, Netty and Ant Design 6.6.5 versions, pinned HTTP/3 probe and toolchains/DB images
- `jvm-checksums.sha256` — digests for the JAR, provenance and JVM deployment tarball

After downloading the exact run's files, independently verify:

```bash
python3 scripts/verify_jvm_release_artifacts.py \
  --artifacts release-artifacts \
  --sha "$CANONICAL_SHA" \
  --tree "$CANONICAL_TREE" \
  --version 0.3.41 \
  --netty-version 4.2.19.Final
```

The verifier rejects unexpected files, symlinks, missing checksums, wrong identity, duplicate provenance, invalid Java 25 entry point, missing bundled console assets and frontend-version mismatch. Offline checks **supplement** live JVM runtime acceptance.

**JVM RC artifact carrier:** GitHub Draft Release assets replace the Actions upload-artifact step, which previously failed due to the shared Actions/Packages storage quota. After all runtime and structural gates succeed, the workflow creates an exact-SHA lightweight `candidate-jvm-0.3.41-<SHA>` tag and an **unpublished** draft prerelease with exactly the four JVM assets listed above. The tag prefix triggers neither JVM nor Native RC. The workflow requires `GITHUB_TOKEN` with `contents: write` only for RC operations; the release is never automatically published. `gh release create --verify-tag` prevents targeting a different default-branch commit.

The RC verifies the tag ref against the canonical SHA, rejects a published release, checks the asset inventory, uploaded states, sizes and GitHub-recorded SHA-256 digests, then **re-downloads all four assets** and reruns the independent JAR/provenance/checksum and distribution verifiers. If any check fails, the release remains a draft and JVM GA stays blocked. An already-existing candidate tag is not silently overwritten.

For final JVM promotion, independently re-download and verify the draft assets, check their SHA-256 digests and tag commit identity, and require the exact-candidate workflow to be green. Only then fast-forward `main`, create the formal `v0.3.41` tag and publish **the identical JAR bytes without rebuilding**. Draft assets remain mutable until promotion, so repeat the integrity check immediately before publishing. Neither this draft nor its candidate tag represents a GA release.

Native Image ships only after its separate exact-candidate Native build and runtime gate passes. The JVM GA release must not claim that evidence.
