# Clever deployment and usage guide

## Configuration files

Copy `conf/clever.properties.example` to `conf/clever.properties` and set values such as `clever.jwt.secret`, `clever.bootstrap.admin.username`, and `clever.bootstrap.admin.password`. For a direct JAR run, use `application.properties` in the working directory. `CLEVER_CONFIG_FILE` selects a different file. Environment variables such as `CLEVER_JWT_SECRET` override the corresponding properties; built-in defaults apply last. Protect files containing secrets. The existing `conf/clever.env` remains supported.

[English](../en-US/README.md) | [简体中文](../zh-CN/README.md) | [繁體中文](../zh-TW/README.md) | [日本語](../ja-JP/README.md) | [한국어](../ko-KR/README.md)

Clever is a Java/GraalVM MCP gateway with a JDBC-backed control plane. This guide covers the installable JVM and AOT (Native Image) distributions. Both use the same directory layout and launcher.

## Choose a distribution

| Runtime | Package | Notes |
| --- | --- | --- |
| JVM | `clever-0.3.42-jvm-linux-amd64.tar.gz` | Requires a compatible Java 25 runtime (GraalVM JDK 25 is the tested build line); no JDK is bundled. |
| AOT | `clever-0.3.42-aot-linux-amd64.tar.gz` | Runs as a Linux amd64 native executable without Java. It still requires compatible system libraries and must pass a separate Native Image release gate. |

The JVM package includes PostgreSQL and development H2; MySQL requires an independently obtained Connector/J in `libs/`. Native supports PostgreSQL only: Connector/J is excluded because its separate redistribution terms are not established for the native executable, and H2 is excluded by the PostgreSQL-only distribution scope. This is a distribution choice, not a GraalVM limitation. Both installed launchers share PostgreSQL and core-only security defaults, properties and environment precedence; configure PostgreSQL explicitly when running the bare Native executable.

> These are candidate distribution formats. An accepted JVM release candidate does not establish Native GA or authorization to publish. Public binaries require approved project LICENSE and NOTICE files.

## Extract and start

Download a **verified** archive for your operating system and runtime. Replace `jvm` with `aot` in both lines to use the Native distribution.

```bash
VERSION=0.3.42
tar -xzf "clever-$VERSION-jvm-linux-amd64.tar.gz"
cd "clever-$VERSION-jvm-linux-amd64"
./bin/clever run
```

## Configure securely

Copy the template and configure your real secrets locally. The env file is sourced as trusted POSIX shell syntax: it must be private to the operator and must not come from an untrusted source. Prefer external secret injection and MySQL/PostgreSQL in production; the default file-backed H2 configuration is not a recommended clustered deployment.

```bash
cp conf/clever.env.example conf/clever.env
chmod 600 conf/clever.env
# Edit conf/clever.env: protect real passwords, signing/encryption keys,
# and configure CLEVER_DB_URL/CLEVER_DB_USER/CLEVER_DB_PASSWORD.
# Typical production: CLEVER_AUTH_REQUIRED=true
```

### Optional Direct Proxy interactive continuations

MCP `input_required` on the root Direct Proxy endpoint is **disabled by default**. Enable it only with `CLEVER_DIRECT_PROXY_ENABLED=true`, `CLEVER_DIRECT_PROXY_MRTR_ENABLED=true`, durable JDBC storage, and a configured `CLEVER_ENCRYPTION_KEY`. Async Tasks use a separate flag. The upstream continuation state is encrypted and replaced with a local single-use handle that expires after two minutes. It is bound to the original Tool arguments, identity, Gateway version, and issued input methods; every round receives a fresh handle. There is **no automatic retry** after a consumed handle encounters an upstream failure or OAuth 401: restart the Tool interaction. Upstream responses without both nonempty `requestState` and `inputRequests` fail closed. This opt-in does not authorize Virtual Server or AppBridge routing.

## Control plane and login

Open `/console/` on the configured HTTP(S) listener. The UI supports **Simplified Chinese and English** and remembers only the chosen language; bearer credentials remain in page memory. Log in with a valid account, or provide a scoped bearer token. Authorization and team visibility are enforced by the server, not by the UI.

```text
https://your-clever-host.example/console/
```

## Register an MCP backend

After authentication, register a reachable MCP backend in the console, or use the management API. A newly registered backend may require separate upstream OAuth authorization; discovery and access are subject to RBAC, visibility, OAuth, and outbound network restrictions.

```bash
# Read a scoped token interactively to avoid shell command history exposure.
read -rs CLEVER_TOKEN
echo
curl --fail-with-body -H "Authorization: Bearer $CLEVER_TOKEN" \
  https://your-clever-host.example/gateways
curl --fail-with-body -X POST \
  -H "Authorization: Bearer $CLEVER_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"name":"my-mcp","url":"https://mcp.example.com/mcp","transport":"streamable-http","enabled":true,"visibility":"private"}' \
  https://your-clever-host.example/gateways
unset CLEVER_TOKEN
```

## Users and teams

Open **Identity & Teams** under `/console/`. The **Users** tab uses `GET /users`, which is restricted to platform administrators even when a caller has a valid token; creating a user uses `POST /users` and the backend's password policy. Newly created users are **not** granted platform administrator privileges by the UI. Passwords are never persisted in browser storage and are cleared from the form after submission succeeds or fails.

The **Teams** tab uses `GET /teams`, returning only teams visible under the caller's server-side scopes. `POST /teams` requires the backend's `teams.create` permission. A missing permission results in 403 and is not worked around by the console. Select **View members** to read `GET /teams/{id}/members` for a visible team. The console shows add/remove controls only if the server sets `can_manage_members=true`; the `POST /teams/{id}/members` and `DELETE /teams/{id}/members/{user}` endpoints still enforce `teams.manage_members` for that exact team. This UI only offers `viewer` and `developer`; elevated roles cannot be assigned here. Sensitive responses are not saved in browser storage.

Team membership writes return only the explicitly affected user records. When resolving an identifier for add/remove, an exact immutable user ID takes precedence over a colliding username or email; this prevents ambiguous identifiers from selecting the wrong account. Team listing, details, member and pending-external-member reads also check the caller's **teams.read permission in the exact target team**, not just membership or a permission on another team.

**Pending OIDC identities:** Expand **Pending external OIDC members** in a team's member view to read `GET /teams/{id}/external-members`. With server-side `teams.manage_members`, add rules via `POST /teams/{id}/external-members` or remove via `DELETE /teams/{id}/external-members/{pending}`. Each rule binds a trusted HTTPS issuer to either an exact case-sensitive `sub` or an email that the IdP marks `email_verified=true`; these are mutually exclusive. Pending identities do not auto-link to existing local users. The UI permits only `viewer` and `developer` roles.

**Atomic team role changes:** The team member screen supports **Change role** for ordinary `viewer` and `developer` members. It calls `PUT /teams/{id}/members/{user}/role` with `{"expected_role":"developer","role":"viewer"}` (both fields mandatory). Unlike the legacy additive `POST /teams/{id}/members`, this operation locks the membership, checks the expected role, removes all previous ordinary team grants, and inserts exactly one replacement role in a single transaction. Concurrent stale updates return HTTP 409; invalid or elevated roles are rejected. It does not alter membership, global roles or other teams. An existing `team_admin` grant cannot be changed through this screen. Removed permissions are re-evaluated on existing Session/API Token requests; affected delegated API Tokens may need reissuing.

**Stale role or revoked access:** If a role update returns HTTP 409, the console closes the stale editor, fetches fresh member and team data, and asks the operator to review before retrying. HTTP 403 disables member mutations for that open team; reopening requires a fresh server capability. If the team is no longer visible, its dialog is closed. **Administrator handoff and compatibility:** `DELETE /teams/{id}/members/{user}` now returns **HTTP 409** if it would remove the final `team_admin` grant. This is an intentional HTTP API safety tightening; integrations relying on removing the only administrator must transfer first. `POST /teams/{id}/admin-transfer` accepts `from_user_id` and `to_user_id` for an **existing** team member. Only the departing administrator using an interactive session (or an interactive platform administrator) may initiate a transfer; API Tokens cannot. The transaction locks the team and both membership rows, grants `team_admin` to the successor, removes the departing user's `team_admin`, and retains their other ordinary team roles or adds `viewer` if none remain. Stale membership, disabled successors and already-administrator successors return 409 without partial changes. The legacy Java `IdentityStore.removeTeamMember()` method retains its prior internal semantics, so the invariant applies to the HTTP-safe removal path, not arbitrary direct database writes.

**GA security change — administrator grant paths:** Regular team member creation (`POST /teams/{id}/members`), initial `POST /teams` member lists, and pending external OIDC invitations (`POST /teams/{id}/external-members`) now accept only `viewer` or `developer`. An explicit `team_admin` or its legacy `owner` alias returns **HTTP 403**, even with a full-privilege API Token or an interactive administrator. Batch requests fail before any members are added. The team creator still becomes the initial `team_admin` when a NEW team is created, as specified by the `teams.create` permission. To grant administrator access to an existing local user, an **interactive platform administrator** must use the separately audited `POST /users/{id}/roles` endpoint; API Tokens cannot grant `platform_admin` or `team_admin`, nor create users with `is_admin=true` or privileged `role_assignments`. Ordinary provisioning remains available within granted scope. The existing `admin-transfer` endpoint retains its interactive self-transfer/platform-admin policy. **Migration:** previously stored OIDC pending `team_admin` assignments now fail closed *before* first-login provisioning or membership changes, including for existing mapped users. An operator with `teams.manage_members` must remove the legacy pending rule, enroll the identity with `viewer`/`developer`, then use interactive platform administrator approval for any elevation. No automatic downgrade or silent authorization occurs. The Java store's trusted internal seed APIs are retained for compatibility and are not public privilege-grant contracts.

**Disabled administrator protection:** The protected HTTP member-removal path checks both the number of `team_admin` role assignments and the number of **enabled** administrator accounts at the time of deletion. An already-disabled backup administrator does **not** count as an available replacement; removing the only enabled administrator returns HTTP 409. Removing a disabled backup is allowed while an enabled administrator remains. An interactive platform administrator can recover a team with only a disabled administrator by transferring the role to an existing enabled team member. This check is not a database-wide invariant against direct SQL status changes or the legacy internal Java removal method.

### Identity and API-token security

Clever sets `Cache-Control: no-store` and `Pragma: no-cache` on identity and API-token administration responses (including authentication failures). API tokens delegated by a local user are checked against the current JDBC user status, team membership, and role grants on **every** authenticated request. Removing a member, downgrading their permissions, or disabling their account makes affected existing tokens unusable without waiting for JWT expiry; revoke/reissue those tokens as part of the operator workflow. A previously issued bootstrap-subject API token is valid only while the management bootstrap credential remains configured. A token's catalog `is_active` field reflects expiry/revocation, not necessarily the current identity authorization state.

### Interactive session management

Open **My Sessions** in the console to list the current user's active sessions using `GET /auth/sessions`. The API accepts **interactive session JWTs only**, not an API Token or bootstrap credential. The response contains at most 100 session records with IDs and issued/expiry times (epoch **seconds**); the `count` field counts returned rows, not every session in the account. Use `DELETE /auth/sessions/{sessionId}` to revoke an owned session, or `POST /auth/logout-all` to revoke every owned session. Revoking the current session or signing out everywhere clears the console's in-memory bearer credential immediately. No raw session JWT or full JTI is displayed or saved in browser storage.

**Search teams:** `GET /teams?search_query=engineering` filters only teams already visible to the caller, matching name or description case-insensitively (up to 500 characters). Missing or blank search returns the original unfiltered list; duplicate parameters, control characters, or overlong values return HTTP 400. Search never grants access to hidden teams. This API does not yet include the upstream team `slug`, cursor, `skip` or `limit` contracts, so it is a **partial** ContextForge team-search alignment.


## Audit trail

After signing in at `/console/`, open the **Audit Trail** tab. The page is read-only and requires server-side `audit.read` permission; a logged-in user without that permission receives HTTP 403. Filters support user ID, action, and success/failure. Pagination uses `/audit?limit=21&offset=0` for a page of 20 items: the API's `count` is **the returned count**, not the total number of records. Switching or clearing credentials unmounts the audit view and cancels in-flight requests. Full audit export requires a separate `audit.export` permission and is intentionally not exposed by this read-only screen.

**JVM RC recovery acceptance:** The GA candidate runs the same JVM archive against a populated MySQL database, verifies persisted Gateway/Tool state and anonymous HTTP 401, sends `SIGKILL` to the verified JVM, then restarts the exact candidate and repeats the checks. This runs only in the standalone JVM RC and the pre-Native stage of the dual-runtime RC, not ordinary CI. It does not demonstrate cross-version schema downgrade or rollback; follow [JVM GA](../../jvm-ga.md) and [dual-runtime RC](../../release-candidate.md) for release evidence.

**Legacy core migration-history compatibility:** Real PostgreSQL/MySQL and H2 tests check that an old unscoped core history (`clever_schema_version` versions 1–8) can be bridged to modular history without losing Gateway/Resource records. These fixtures use the current physical schema and **do not** prove that an older Clever executable or its original schema can be upgraded; that requires a separate pinned historical runtime and database backup test.

**Database downgrade protection:** Startup now refuses a database whose migration history contains versions unknown to the current Clever binary in any loaded migration module or the legacy core history. This prevents an older binary from silently writing to a newer schema before applying pending DDL. It also refuses any persisted module whose migration implementation is **absent from the current distribution**, even if all known versions are valid. Reinstall that module or use a tested data/schema decommission procedure; do not delete migration history to bypass the fence. This does **not** restore a database or provide automatic schema rollback. For an actual rollback, restore a validated backup and follow the version-specific upgrade plan.

**MySQL logical backup recovery in release candidates:** After JVM crash recovery, the RC snapshots the populated, disposable MySQL smoke database and imports the logical backup into a **separate** disposable schema. It launches the identical JVM candidate once against the restored schema and rechecks persisted Gateway/Tool data and anonymous management HTTP 401. The SQL dump is held only in a private temporary Runner directory and is never uploaded as a release artifact. This establishes same-version MySQL backup-restoration evidence, **not** real cross-version upgrade/rollback or PostgreSQL restore compatibility.

**First GA upgrade scope:** There is no previously released Clever version. The first GA does not require an upgrade test from an unpublished Draft. Future cross-version upgrade claims require a released predecessor and representative supported source schema.

## Operations

Use `run` in the foreground under systemd/Docker; `start`, `status`, `stop` and `restart` are provided for operator-managed background use. A stopped service can return status code 3 from `status`; inspect `logs/clever.log` on startup failures. The launcher verifies PID identity to avoid terminating an unrelated process.

```bash
./bin/clever run
./bin/clever start
./bin/clever status
./bin/clever stop
./bin/clever restart
```

## MCP protocol

Only MCP `2026-07-28` is supported on the downstream data plane. Legacy MCP handshakes and session IDs are intentionally unsupported. A client's MCP revision must match; do not interpret the absence of backward compatibility as a feature-parity bug.

## Security and production checklist

- Use TLS and enforce authentication in production; do not place bearer tokens into version control.
- Protect database credentials, the JWT signing secret, and the encryption key; store only a reviewed, private `conf/clever.env` if environment injection is unavailable.
- Allow specific private-network upstream hosts only when needed, to preserve SSRF protection.
- JVM and Native release acceptance are independent. Check the exact candidate SHA, archive hashes, and deployment smoke evidence before rollout.
- Legal files and third-party notices must be approved before publishing distributable GA binaries.

## Troubleshooting

- `java` missing: install Java 25 and set `JAVA_HOME` or `CLEVER_JAVA` for the JVM archive.
- 401/403: verify the session/API token and RBAC or team scope; do not disable auth to bypass authorization.
- Cannot access internal backend: check the upstream host allowlist and network/TLS configuration.
- HTTP/3 fails: configure certificates, validate hostname/trust, and ensure the UDP listener is reachable.
- `start` refuses a lock or symlinked runtime folder: inspect the existing operation and use real operator-owned directories; never blindly remove active locks.

## Related technical references

- [Clever distribution](../../../distribution/README.md)
- [JVM release gate](../../jvm-ga.md)
- [JVM/AOT release candidate](../../release-candidate.md)
- [ContextForge capability baseline](../../CONTEXTFORGE_V1_0_11_PARITY.md)
