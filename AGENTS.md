# Clever agent development instructions

## Runtime and build baseline

- Develop, compile, and test only on **GraalVM JDK 25**. The CI toolchain is the **GraalVM 25.4** release line. Never add a JDK 21 compatibility matrix or lower `maven.compiler.release=25`.
- Keep protocol, authentication, TLS, storage and HTTP/3 behavior identical between JVM and eventual Native Image. Do not hide or disable production functionality to make native checks pass.

## Oracle GraalVM official guidance

Follow the [Oracle GraalVM Skill](https://github.com/oracle/skills/blob/6c57a52588c2a68e261ff0542b8fde80fd2b9c42/graal/SKILL.md) at pinned upstream commit `6c57a52588c2a68e261ff0542b8fde80fd2b9c42` when developing features that may affect Native Image.

Route to the specific official reference before changing a subsystem:

- [Native Build Tools](https://github.com/oracle/skills/blob/6c57a52588c2a68e261ff0542b8fde80fd2b9c42/graal/native-image/native-build-tools.md): Maven profile, plugin and build-tool semantics
- [Reachability Metadata](https://github.com/oracle/skills/blob/6c57a52588c2a68e261ff0542b8fde80fd2b9c42/graal/native-image/reachability-metadata.md): reflection, dynamic proxies, JNI, resources and serialization
- [Troubleshooting](https://github.com/oracle/skills/blob/6c57a52588c2a68e261ff0542b8fde80fd2b9c42/graal/native-image/troubleshooting.md): class initialization, metadata and runtime failures
- [Native Image CLI](https://github.com/oracle/skills/blob/6c57a52588c2a68e261ff0542b8fde80fd2b9c42/graal/native-image/build-native-image.md): flags and binary configuration

These are external Oracle sources, not locally installed or vendored Skills. Their contents can change upstream; review before updating the pinned commit. For repository-specific rules consult `docs/NATIVE_IMAGE.md`.

## Reproducible management console

- Use Ant Design `6.6.5` for every existing interactive console widget; do not reintroduce handwritten native HTML controls or competing component libraries.
- Keep `console/src/main/frontend/package-lock.json` committed. Never replace Maven `npm ci` with `npm install` in release builds; validate the installed Ant Design version at build time.
- Console text must use the typed `src/i18n.ts` dictionary with complete `zh-CN` / `en-US` coverage; Ant Design's matching `ConfigProvider.locale` drives component-localized labels. Never persist auth tokens as part of locale preference.
- Identity admin UI must never infer global access from authentication: `/users` remains platform-admin-only; `/teams` uses server-side team scoping. All team details, member lists and external pending-member reads must recheck the exact target team's `teams.read` permission, not mere membership or a permission on another team. Never auto-grant admin roles or persist newly created user passwords. Abort in-flight reads on unmount/credential changes. Pending OIDC invitations must bind an HTTPS issuer and exactly one of case-sensitive subject or independently verified email; the console may provision only viewer/developer roles.
- All Identity and API Token administration responses, including 401/403/5xx and one-time access tokens, must be HTTP `no-store`. Human-delegated API Tokens must revalidate JDBC account status, team membership and role grants on every request; do not reintroduce JWT-only stale authorization. Transitional bootstrap-subject tokens must fail when the configured bootstrap trust anchor is removed.
- Role mutation must distinguish legacy additive `POST /teams/{id}/members` from atomic `PUT /teams/{id}/members/{user}/role`. The latter uses optimistic `expected_role`, serializes on the member row, replaces ordinary team-scoped grants only, rejects privileged/unknown roles and preserves membership, other team grants and global grants. Do not imply that adding viewer removes developer. On HTTP 409 close stale editors and reload authoritative team/member data; on HTTP 403 immediately disable management controls, resync server capability and close teams no longer visible. Do not infer status from error-message text. Never enable team_admin changes through the ordinary role form. HTTP `DELETE /teams/{id}/members/{user}` must use `removeTeamMemberPreservingAdmin` and return 409 for the final team_admin **or the final enabled team_admin** (a disabled backup cannot preserve operable team administration); `POST /teams/{id}/admin-transfer` requires an interactive management credential and either the departing team administrator or an interactive platform administrator. Serialize these operations on the team row, lock both member rows in deterministic order, grant the successor before revoking the old team_admin, and roll back on conflicts. The internal Java `removeTeamMember` remains legacy-compatible and can remove the final admin; never describe this as an unconditional database invariant. This HTTP behavior tightening is intentional and must be documented and regression-tested.
- Privileged authorization fences: routine `POST /teams/{id}/members`, `POST /teams` initial member lists and `POST /teams/{id}/external-members` may grant only `viewer`/`developer`, never `team_admin` or its `owner` alias (including through API Tokens or batch requests). `POST /users/{id}/roles` may grant `platform_admin`/`team_admin` only from an interactive platform-admin management session; `POST /users` with `is_admin=true` or privileged role assignments requires the same. Creating a new team still grants its creator the initial `team_admin` by the existing `teams.create` contract. Legacy privileged pending OIDC records must fail closed before any OIDC user provisioning/membership side effect. The console must permit revocation of legacy elevated pending rules so sign-in can recover. Internal Java trusted provisioning retains its prior behavior; never describe the HTTP protection as a universal store-level prohibition. Add regression coverage for `owner` alias and API-token bypass.
- Session administration in the console must remain **self-service and session-token-only**. Only display masked session IDs; never persist or expose raw session JWTs. `GET /auth/sessions` returns at most 100 own sessions and epoch-second timestamps, `DELETE /auth/sessions/{sessionId}` is opaque and ownership-bound, and `POST /auth/logout-all` revokes all of the current user's sessions. Revoke-current and logout-all must clear the in-memory bearer immediately. Abort requests on identity change.
- Keep the operator-facing usage guide synchronized in `docs/guide/{zh-CN,en-US,ja-JP,ko-KR,zh-TW}/README.md`; the React console itself deliberately supports only Simplified Chinese and English.

## Database compatibility and downgrade safety

- `JdbcSchemaMigrator` must reject persisted migration versions unknown to **each loaded migration module**, including legacy `clever_schema_version` for core, **before** running any module's pending DDL. Keep the two-phase module preflight and tests for H2, real PostgreSQL/MySQL and extension modules. Do not silently ignore future versions or treat a passing refused-downgrade test as successful upgrade/rollback evidence; actual rollback requires a separately verified backup/restore path and explicit supported-version matrix. Every module ID recorded in `clever_schema_migration` must be present among loaded migration modules; a module removed from the distribution must cause startup refusal before pending DDL, with H2 and PostgreSQL/MySQL evidence. Safe module removal requires a separately documented and verified data/schema decommission process, not manual deletion of history rows. This is a runtime downgrade guard, **not** a global database compatibility or automatic rollback guarantee. Real PostgreSQL/MySQL acceptance suites share their disposable test database across classes: use the same **production `ServiceLoader` migration discovery** as the deployed server, not `new JdbcSchemaMigrator(..., List.of(new AuthJdbcModule()))` or another restricted module list on the shared database. Explicit module subsets are allowed only in isolated schema-migration unit fixtures intended to simulate absent modules. Do not weaken the production missing-module fence to accommodate shared test setup.

## Distribution contract

- Use `distribution/package.py` to assemble distinct `jvm` and `aot` linux-amd64 tarballs from **already verified** candidate binaries; the packaging tool must not compile either payload.
- Preserve a common `bin/clever` run/start/stop/restart/status interface, `conf/`, `lib/`, `meta/`, `data/`, `logs/`, and `run/` layout. Do not embed plaintext secrets or user production configuration.
- Every candidate tarball must carry frozen version, exact Git SHA/tree, runtime and binary checksum provenance, deterministic archive metadata, and a fail-closed verifier.
- Exact-candidate real protocol smoke must exercise the **unpacked installer** through `bin/clever run` (JVM and AOT respectively), with no duplicated full smoke. JVM restart persistence must use the same installed JVM payload and MySQL database. Release-only JVM RC acceptance must recover the *same* candidate after an observed `SIGKILL`, repeat persisted Gateway/Tool and anonymous 401 probes, and fail closed on altered files, a changed MySQL URL, or an unexpected process exit. The dual-runtime RC must perform this JVM crash-recovery check once **before** the one permitted Native Image build. Do not add a second full protocol suite or move this gate into routine CI. This is **not** evidence of cross-version schema rollback. The AOT tarball must never masquerade as a JVM package or vice versa.
- The repository does not yet have approved root LICENSE/NOTICE. Never invent them, copy Seata's legal files or publish unapproved distribution archives. `scripts/verify_release_legal.py --release-grade` requires the two reviewed SHA-256 values and checks each released tarball's LICENSE/NOTICE against the exact source tree; retain its JSON evidence and independently audit third-party attribution. Both RC workflows permit **unpublished Draft** candidates when neither review digest is configured, but require both `CLEVER_APPROVED_LICENSE_SHA256` and `CLEVER_APPROVED_NOTICE_SHA256` Actions variables and matching archive bytes once review is configured. Draft-only success is not GA. Any legal-file addition changes the canonical tree and requires a new exact-SHA RC. See `docs/GA_RELEASE_LEGAL_GATE.md`.
- Packaging tests belong to the stdlib JVM contract gate; no routine JVM/Storage Matrix job may build Native Image.

## Everyday changes — no native binary build

1. Prefer static dispatch, explicit registries and `ServiceLoader`; avoid unconstrained runtime class loading, reflection or bytecode generation.
2. Review every new reflection, proxy, JNI, resource, serialization and class-initialization call. Own the matching metadata in the same change; do not use blanket registrations merely to silence a warning.
3. Check the GraalVM-compatible metadata and reviewed dynamic-call-site inventory:
   ```sh
   ./scripts/check-native-image-metadata.sh
   ./scripts/check-native-image-dynamic-features.py
   python3 scripts/check-native-transport-dependencies.py
   ```
4. Run focused Maven/JUnit tests locally on GraalVM JDK 25 when available. The automatic **GraalVM 25 JVM and Native Static Checks** workflow runs the full JVM test suite once. **Storage Matrix** alone tests real PostgreSQL/MySQL contracts.
5. **Do not run `native-image`, `mvn -Pnative package`, or `./scripts/build-native.sh` on routine development commits or on PR/main auto triggers.** Preserve this separation when editing workflows.

## GA-only binary evidence

- The standalone **JVM Release Candidate** workflow may promote only the exact GraalVM 25 shaded JAR after version freeze, MySQL/QUIC/HTTP3/MCP acceptance and independent SHA-256/provenance validation; it must not compile Native Image. See `docs/jvm-ga.md`.
- Only the original exact-candidate **Release Candidate** workflow may produce promoted **Native** GA binaries after version freeze and canonical SHA verification.
- `Native Image (Manual Diagnostics)` is optional and manually invoked for release investigation. Its artifacts are **not** promoted as GA artifacts.
- The release candidate must pass strict Native Image with `MissingRegistrationReportingMode=Exit`, real MySQL, TLS/HTTP/3/QUIC, MCP and tool smoke. Do not bypass the gates or rebuild binaries after successful RC verification.
- A prior Native smoke hit Netty QUIC JNI `Inet4Address.getByAddress(byte[])` lookup failure. Treat this as **an unresolved GA blocker until a fresh exact-candidate run passes**; metadata inventory success is not equivalent to binary runtime proof.
- Follow `docs/release-candidate.md` for same-tree canonical commit, exact RC tag, checksums, provenance and promotion. The RC artifact verifier is `scripts/verify_release_artifacts.py`: its stdlib tests run during everyday JVM CI, while verification of the actual JAR and Native binary occurs only after exact-candidate build.
- Keep GitHub Action references pinned to reviewed 40-character SHA revisions using their Node 24 runtimes; do not use mutable major tags or reintroduce Node 20 actions.
