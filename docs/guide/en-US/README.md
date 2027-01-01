# Clever deployment and usage guide

[English](../en-US/README.md) | [简体中文](../zh-CN/README.md) | [繁體中文](../zh-TW/README.md) | [日本語](../ja-JP/README.md) | [한국어](../ko-KR/README.md)

Clever is a self-hosted AI gateway for model requests, MCP services and agents. The 0.4.0 release targets the Java 25 JVM. Native Image has a separate release process.

## Choose your first request

1. [Route a model request and trace the provider that replied](console.md#models)
2. [Register an MCP service and verify the tools a client can see](console.md#mcp)
3. [Preview an OpenAPI operation and call a read-only tool](console.md#openapi)

[Illustrated console guide](console.md) · [Upgrade to 0.4.0](../../releases/0.4.0.md)

> **For 0.4.0, the default `memory` accounting mode requires a single active LLM gateway. Set `CLEVER_LLM_ACCOUNTING_MODE=database` for multiple active gateways sharing budgets. Remove any old `local` value before starting.**

## Configuration files

Copy `conf/clever.properties.example` to `conf/clever.properties` and set values such as `clever.jwt.secret`, `clever.bootstrap.admin.username`, and `clever.bootstrap.admin.password`. For a direct JAR run, use `clever.properties` in the working directory. `CLEVER_CONFIG_FILE` selects a different file. Environment variables such as `CLEVER_JWT_SECRET` override the corresponding properties; built-in defaults apply last. Protect files containing secrets. The existing `conf/clever.env` remains supported.

The bootstrap password is used only when the administrator is first created. Editing it later does not reset an existing database account. With a valid interactive session, change the password through `POST /users/me/change-password`; existing sessions are revoked. Restart after changing startup configuration.

## Choose a distribution

| Runtime | Package | Notes |
| --- | --- | --- |
| JVM | `clever-0.4.0-jvm.tar.gz` | Requires a compatible Java 25 runtime (GraalVM JDK 25 is the tested build line); no JDK is bundled. |
| AOT | `clever-<version>-aot-linux-amd64.tar.gz` | Runs as a Linux amd64 native executable without Java. It still requires compatible system libraries and must pass a separate Native Image release gate. |

Source builds from `main` produce `clever-<version>-jvm-worktree.tar.gz`. Frozen JVM candidates built with the `main` packager use `clever-<version>-jvm.tar.gz`. [Source packaging](../../../distribution/README.md#build-an-installation-archive-with-maven)

For the next candidate after RC1, use the same JVM archive on Linux, macOS and Windows. On macOS use `shasum -a 256 -c jvm-checksums.sha256`. On Windows, follow the [PowerShell installation steps](../../../distribution/README.md#windows) and use `.\bin\clever.cmd run`. Both launchers also accept `start`, `status`, `restart` and `stop`.

The JVM package includes PostgreSQL and development H2; MySQL requires an independently obtained Connector/J in `libs/`. Native supports PostgreSQL only: Connector/J is excluded because its separate redistribution terms are not established for the native executable, and H2 is excluded by the PostgreSQL-only distribution scope. This is a distribution choice, not a GraalVM limitation. Both installed launchers share PostgreSQL and core-only security defaults, properties and environment precedence; configure PostgreSQL explicitly when running the bare Native executable.

> The 0.4.0 JVM installer includes `lib/clever-core.jar`, `LICENSE` and `NOTICE`. Native Image follows a separate release process.

<a id="extract-and-start"></a>

## Download and extract

Once 0.4.0 is published on [GitHub Releases](https://github.com/funky-eyes/clever/releases), download these four files from the same release into one directory. For a preview, use all four files from one verified 0.4.0 candidate.

- `clever-0.4.0-jvm.tar.gz`
- `clever-core-0.4.0.jar`
- `jvm-candidate.txt`
- `jvm-checksums.sha256`

```bash
sha256sum -c jvm-checksums.sha256
```

Check that all three digests pass and that `jvm-candidate.txt` identifies the expected version, commit and tree before extracting.

```sh
tar -xzf clever-0.4.0-jvm.tar.gz
cd clever-0.4.0-jvm
```

## Configure securely

For a fresh installation, copy the properties template and keep the new file private.

```sh
(
  umask 077
  test ! -e conf/clever.properties && test ! -L conf/clever.properties &&
    cp conf/clever.properties.example conf/clever.properties &&
    chmod 600 conf/clever.properties
)
```

Set the following keys in `conf/clever.properties` and replace the placeholder values with independently generated secrets. For example, use `openssl rand -hex 32` for the signing secret and `openssl rand -hex 16` for the initial password.

```properties
clever.auth.required=true
clever.jwt.secret=<generated-signing-secret>
clever.bootstrap.admin.username=admin
clever.bootstrap.admin.password=<generated-admin-password>
```

PostgreSQL is the installer default. For actual deployment configure `clever.db.url`, `clever.db.user`, `clever.db.password`, a stable `clever.encryption.key` and TLS. Application environment variables such as `CLEVER_DB_URL` and `CLEVER_AUTH_REQUIRED` override corresponding properties. [Runnable loopback H2 example](https://github.com/funky-eyes/clever/blob/cc23457c16d9882e23509302e129443018292ca7/README.md#configure-and-run-locally)

## Start Clever and check readiness

On Linux and macOS, run these commands from the extracted directory after saving `conf/clever.properties`.

```sh
./bin/clever run
```

For the local loopback setup with TLS disabled, check readiness from a second terminal.

```sh
curl -fsS http://127.0.0.1:6011/health
```

Open [the management console](http://127.0.0.1:6011/console/) and sign in with the administrator credentials you configured. If you enabled TLS, use the configured HTTPS host and port for both `/health` and `/console/`. For a private CA, pass its certificate to curl with `--cacert`.

## Additional configuration

### JVM / AOT memory settings

Set launcher memory values in the service environment or private `conf/clever.env`. The JVM package defaults to G1 and a 512k thread stack. It sets both the initial and maximum heap to 70% of the memory available to the JVM, accounting for container memory limits detected by the JVM. Choose `G1`, `Parallel`, `Serial`, or `ZGC` with `CLEVER_JVM_GC`; set heap and thread-stack sizes with `CLEVER_JVM_XMS`, `CLEVER_JVM_XMX`, and `CLEVER_JVM_XSS`. The AOT package defaults to GraalVM Native Image Serial GC's 75% maximum-heap setting and a 512k thread stack. Set `CLEVER_AOT_MAX_HEAP_PERCENT=60` to change the percentage, or `CLEVER_AOT_XMX=2g` for a fixed maximum (the fixed value takes precedence). `CLEVER_AOT_XMS` optionally sets the initial heap, and `CLEVER_AOT_STACK_SIZE` sets the thread stack. Foreground `run` and managed `start` / `restart` use the same settings.

### Upstream OAuth credential caching

User OAuth access tokens and dynamically registered clients use separate process-local caches. Their storage recheck intervals default to 300 seconds and can be changed with `CLEVER_OAUTH_USER_TOKEN_CACHE_TTL_SECONDS` and `CLEVER_OAUTH_DCR_CLIENT_CACHE_TTL_SECONDS`; their retained-entry limits default to 10,000 each and are configurable with `CLEVER_OAUTH_USER_TOKEN_CACHE_MAX_ENTRIES` and `CLEVER_OAUTH_DCR_CLIENT_CACHE_MAX_ENTRIES`. These are cache limits, not request-concurrency limits; active credentials can temporarily exceed the retained-entry target until requests complete. On the verified snapshot route, a user-token cold miss starts a background read and returns JSON-RPC error `-32001` (HTTP 200); the caller must retry, and no upstream request is sent. A confirmed recoverable database connection failure can allow a previously loaded access token that has not actually expired to be reused. Parsing, decryption and authentication failures fail closed. Management operations and legacy-route dynamic client registration (DCR), token refresh, refresh leases and interactive authorization can still wait for durable storage. As in [AISIX](https://github.com/api7/aisix/blob/1e5bc7b93f5bf8e58fdc2f119ac8db6bad9415da/crates/aisix-mcp/src/user_oauth/mod.rs), a local access token may continue to be used during a storage outage. Consequently, revocation on another replica can take longer than the cache interval during an outage, with no time bound when the token expiry is unknown. Idle access-token snapshots with a known expired time are removed by the background sweep; an active request may retain its pinned snapshot until it finishes. The store is checked again after recovery; a user OAuth MCP request receiving HTTP 401 refreshes credentials and retries at most once only when eligible; a custom store without a trustworthy credential revision is rejected without replay; non-replayable interactive continuations remain single-attempt. Already-sent requests cannot be recalled. Verify timing for each replica and database-proxy topology.

On the verified MCP snapshot route, a user OAuth credential must have a storage revision before dispatch. After an upstream 401, the rejected revision is fenced locally and refresh or conditional deletion runs in bounded background work. The current Tool call retries at most once only when an already observed successor passes the current configuration and authorization checks; otherwise it returns the existing non-retryable MCP error without waiting for storage, and a later request can use a recovered credential. If storage remains unavailable while many different revisions are rejected, rejection metadata can grow in memory; it is reclaimed after storage recovery confirms replacement or deletion. Legacy routes retain their existing synchronous behavior.

On the verified snapshot route, an OAuth issuer mismatch returns authorization-required (`-32004`) without upstream dispatch and schedules a bounded background re-read. The mismatched durable credential is retained so a concurrent authorization using the same access token cannot be deleted; a later valid authorization replaces it. Other replicas observe changes through their own cache refresh.

For the verified snapshot route, including when client configuration is discovered, a user token in its refresh window can be used until its actual expiry while refresh runs in a bounded background worker. An expired token returns `-32001` without upstream dispatch until refresh completes. Once this replica observes `invalid_grant`, it rejects the credential even if database deletion fails; a later durable replacement is reloaded. Before that observation, an unexpired token may still be sent, and other replicas apply their own observations. Management operations and legacy-route DCR, discovery, 401 handling and refresh can still wait on storage. Background maintenance retries failed conditional deletion and bounds refresh attempts; a credential without a refresh token is not refreshed again before expiry. The denial and pending deletion are in memory; shutdown or restart before deletion succeeds can lose them. Shutdown stops new refresh and denial-maintenance work and waits up to two seconds for those workers. Credential-cache loads run separately, and JDBC drivers that ignore interruption may continue; a late refresh lease can remain until its 60-second expiry.

Each replica caches `client_credentials` tokens until 60 seconds before expiry. An omitted `expires_in` defaults to one hour; a supplied lifetime is capped at 30 days, and tokens valid for at most 60 seconds are not cached. The cache has no entry-count limit. Expired entries stop being reused immediately and are removed by a background sweep every 60 seconds. An upstream 401 invalidates the token for subsequent calls but does not replay the current MCP call. User authorization-code retries follow the separate rule above; token-exchange can also obtain a new token and retry once after a 401. Exchanged tokens are cached per replica until 60 seconds before expiry, defaulting to one hour when unspecified and capped at 30 days, without a database lease; a 401 seen by one replica does not immediately invalidate another replica. A background sweep removes expired exchanged tokens every 60 seconds. When a user OAuth token is the exchange subject, its separate lookup can still depend on durable storage.

User authorization tokens are bound to the Gateway upstream URL and configured `oauth_config.token_url`. Legacy unbound tokens and tokens whose binding no longer matches after a configuration change require reauthorization; the binding does not store plaintext copies of those URLs. When no token URL is configured, this binding alone does not detect changes in discovery results for the same issuer.

OIDC pending invitations and first-time provisioning still use the existing database path. A snapshot transition can briefly return HTTP 503; if Tool processing has started and its outcome is uncertain, the MCP error carries `retryable: false` and the client must not replay it automatically.

OIDC signing keys and discovery addresses are cached for 600 seconds by default; configure `CLEVER_OIDC_JWKS_CACHE_TTL_SECONDS` to change it. As in [AISIX](https://github.com/api7/aisix/blob/1e5bc7b93f5bf8e58fdc2f119ac8db6bad9415da/crates/aisix-proxy/src/jwt.rs), a previously fetched key remains usable while the identity provider is unavailable, so a revoked signing key may remain accepted until a successful refresh. Authentication fails if no key was cached; signature, issuer, audience, and token expiry are still verified.

When MCP snapshot conditions are met, an already mapped, enabled OIDC user without a matching pending invitation can use the Tool snapshot on root and Virtual Server routes; identity and authorization come from the same snapshot. First-time provisioning, invitation redemption, and unsupported requests still use the database path. Freshness depends on authoritative database reads; already-sent requests cannot be recalled, and missing or expired signing keys can still require an IdP request.

### Optional Direct Proxy interactive continuations

Direct Proxy `tools/call` applies Tool pre-invoke plugins and validates their final arguments before forwarding. Tool post-invoke plugins apply to completed and Task results. Interactive handles remain bound to the client's original arguments.

When snapshot prerequisites are met, root Direct Proxy `tools/list` and `tools/call` for open upstreams use an in-memory snapshot. Static Bearer and API-key upstreams can also use it when per-user credential overrides are disabled. The production snapshot age and outage rules above also apply to revocations and configuration changes. Requests are rejected after the applicable age limit. An already dispatched request cannot be recalled. Eligible `tools/list` requests can use the snapshot with Tasks or MRTR enabled; `tools/call` and Task and interactive continuation operations retain their existing paths when either is enabled. OAuth `client_credentials`, `authorization_code`, and `token-exchange` with either `inbound_user_jwt` or `user_oauth_token` as its subject source are eligible. User-token credentials use their separate cache and outage and revocation limits described above; their cache and outage rules are distinct from the production snapshot outage age. Vault credential lookup can still require network I/O. For eligible root `tools/list` and `tools/call` requests, installed HTTP plugins use the same policy snapshot, including for verified, already mapped OIDC users. If the snapshot changes after Tool handling begins, Clever returns a correlated MCP error with `outcome: unknown` and `retryable: false`; do not automatically repeat the call. Other Direct Proxy HTTP paths can still read the database synchronously. Eligible human-delegated API tokens follow the MCP authorization setting. First-time OIDC provisioning and invitation transitions use the established database path.

MCP `input_required` on the root Direct Proxy endpoint is **disabled by default**. Enable it only with `CLEVER_DIRECT_PROXY_ENABLED=true`, `CLEVER_DIRECT_PROXY_MRTR_ENABLED=true`, durable JDBC storage, and a configured `CLEVER_ENCRYPTION_KEY`. Async Tasks use a separate flag. The upstream continuation state is encrypted and replaced with a local single-use handle that expires after two minutes. It is bound to the original Tool arguments, identity, Gateway version, and issued input methods; every round receives a fresh handle. There is **no automatic retry** after a consumed handle encounters an upstream failure or OAuth 401: restart the Tool interaction. Upstream responses without both nonempty `requestState` and `inputRequests` fail closed. This opt-in does not authorize Virtual Server or AppBridge routing.

## Control plane and login

Open `/console/` on the configured HTTP(S) listener. The UI supports **Simplified Chinese and English**. When available, browser `localStorage` retains the interactive session JWT across reloads; pasted API and Workload credentials remain in page memory only. Log in with a valid account, or provide a scoped bearer token. Authorization and team visibility are enforced by the server, not by the UI.

```text
https://your-clever-host.example/console/
```

<a id="llm-start"></a>

## LLM gateway quick start

Before migrating from AISIX OSS, compare the [LLM contracts](../../llm-aisix-matrix/README.md) and the [later changes](../../llm-aisix-matrix/evidence.md) for your providers. Each gateway replica enforces its own RPM and concurrency limits. Database accounting can share TPM and daily token reservations.

1. Start one gateway for this example. Sign in to `/console/` as a platform administrator and open **LLM gateway → Platform catalog**.
2. Add an upstream provider URL and credential in **Providers**. Create a `support-chat` alias in **Model aliases**, select its provider, and enter the upstream model ID. For team-scoped access, use **Manage team access** on the alias to grant it to a team. Changing a provider URL with a stored key requires replacing or clearing the key.
3. In **Platform catalog → Caller tokens**, create a named token and grant `support-chat`. Save the token value in a secret manager when it appears. An empty model list grants no models. To rotate, issue a replacement token, switch clients, and revoke the old token. Under **Granted models**, edit the selected models or suspend and reactivate the same token. The existing bearer, usage history and quotas stay associated with its caller ID.
4. Under **Quotas**, select a model or enter the caller token ID. Save any positive RPM, concurrency, TPM and UTC daily token limits. Blank fields clear limits. **Usage** accepts model and caller filters. Platform catalog access requires global `llm.manage`. Team reads require team `llm.read`, and team changes require `llm.manage`. Token administration requires an authorized management session.

Install the OpenAI Python SDK. Set `CLEVER_BASE_URL` to the gateway origin and `CLEVER_CALLER_TOKEN` to the caller token.

The example sends two Chat requests to `support-chat`. It prints the first request’s `x-clever-request-id` before sending a separate streaming request.

```python
import os
from openai import OpenAI

with OpenAI(base_url=os.environ["CLEVER_BASE_URL"].rstrip("/") + "/v1",
            api_key=os.environ["CLEVER_CALLER_TOKEN"], max_retries=0) as client:
    print([m.id for m in client.models.list().data])
    chat = {"model": "support-chat", "messages": [{"role": "user", "content": "Hello"}]}
    response = client.chat.completions.with_raw_response.create(**chat)
    print("x-clever-request-id", response.headers["x-clever-request-id"])
    print(response.parse().choices[0].message.content)
    with client.chat.completions.create(**chat, stream=True,
            stream_options={"include_usage": True}) as stream:
        for chunk in stream:
            if chunk.choices:
                print(chunk.choices[0].delta.content or "", end="")
            elif chunk.usage:
                print(chunk.usage.total_tokens)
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

## Agents, virtual servers and API tokens

The console can register and invoke A2A agents, including configured authentication. When creating an MCP virtual service, select MCP services and their Tools, Resources and Prompts, or select local entries, A2A agents and gRPC services. Existing associations shown in the console are limited to those visible to the caller. Incremental Tool/Resource/Prompt, A2A and gRPC association changes require an unnarrowed local session for an `is_admin=true` user and identity, session, Server and target stores sharing the standard JDBC storage factory transaction domain with transactional outbox. Inactive or missing targets cannot be changed here. Updates to a server with hidden associations can be rejected by the backend. These operations remain subject to server-side permissions and the deployment's enabled stores.

Local and federated catalogs have separate unique indexes; they do not prevent concurrent insertion of the same ID into both tables. Row locks cover existing target rows, not cross-catalog ID uniqueness.

Use **Change password** with a local interactive session; success revokes all sessions. The sign-in screen offers email recovery when the deployment enables it. Configure the reset URL base to `CLEVER_PASSWORD_RESET_URL_BASE=https://<host>/console`; mail delivery requires a configured SMTP service, and the response does not disclose whether the account exists.

The console also provides gRPC registration and reflection (only unary methods are projected as MCP tools), local Tools/Resources/Prompts, plugin modes and team bindings, and a local YAML MCP catalog when enabled. Import supports preview and conflict strategies; preview does not lock state, execution may partially succeed, and exported files can contain sensitive configuration and encrypted secrets.

If an A2A invocation, Tool execution, or actual OpenAPI import is interrupted or its response cannot be confirmed, the operation may already have run or may finish later. Check the target system or import result and acknowledge the warning before retrying. For an OpenAPI import, a successful refresh of the Tool list is also required before acknowledging review; preview does not write data. The console stores only boolean markers in the current tab’s `sessionStorage`, not request contents or credentials. If storage is unavailable, the corresponding invocation, execution, or actual import is blocked. This does not guarantee coordination across tabs or backend idempotency.

When deleting a Gateway, A2A Agent or virtual server, the console sends the version shown on screen. A stale version returns HTTP 409; refresh and review before trying again. This version protection is available only in the standard JDBC factory transaction domain; unsupported custom stores return HTTP 503 and the console cannot perform that delete. Existing API calls without a version remain compatible. For direct A2A calls the server generates the JSON-RPC request ID, so the console cannot verify whether the response ID matches; a displayed response is not proof of correlation.

A2A request numbers retain their numeric values; exponent notation and trailing zeros need not retain their original spelling. The console displays the upstream response text without reserializing it.

The legacy version-only precondition cannot distinguish a deleted record from a replacement with the same ID and version. This has been reproduced through the virtual-server management routes. For virtual servers the console now uses a dedicated safe-delete route and includes the record's incarnation as well as its version. If the marker is missing, the backing store cannot guarantee the operation, or a replica does not support the new route, safe deletion is unavailable; the console never falls back to the legacy route. Legacy clients and old replicas still have the earlier behavior, so this does not establish mixed-version writer safety. Source inspection indicates that Gateway and A2A imports can create the same condition; those cases have not been runtime-verified.

For configuration import, preview and execution have different IDs; a preview ID cannot check a lost execution response. If execution returns `running`, copy its ID and query status: only a validated terminal result with the same ID and `dry_run=false` clears the block. The execution ID is lost on reload; only a boolean warning remains in the current tab's session storage. If that marker cannot be stored, execution is disabled. After an interruption or unknown result, independently check the configuration and acknowledge that the original request may still finish before previewing and retrying. The marker survives a same-tab refresh when storage is available, but does not cover other tabs or a closed session and does not make imports idempotent.

Workload identities and their scoped credentials can be managed in the console. Existing credentials use the workload’s current permissions and scope; expanding the workload scope also expands them. Issued credentials appear once; if issuance has an unknown outcome, inspect the credential list before attempting it again. Version-checked issuance requires the management route and credential service to share the same Workload store and an authoritative transaction domain created by the standard JDBC storage factory. Unsupported or mismatched storage returns HTTP 503. The legacy issuance API without an expected version remains unchanged. The overview samples health and authorized metrics separately; it does not provide system logs or dependency-readiness guarantees.

For gRPC management, `timeout_ms` and `max_message_bytes` must be integers in the supported range; fractional values are rejected. Creation uses defaults when these fields are omitted or null. Updates preserve omitted values and reject explicit null. For gRPC updates, an optional `version` must be a non-negative JSON integer representable as a signed 64-bit integer; omitting it preserves existing behavior.

**Roots** are held in process memory and are not shared across replicas or retained on restart. The Roots API has no version precondition; verify the current value before changing or deleting it.

**API Tokens** requires an interactive management session. Enter explicit permissions and optional team IDs; an empty team list requests public scope. Copy the newly issued token before dismissing it: it is displayed once and held only in page memory. Revoke compromised or unneeded tokens from the list.

The question mark beside permissions explains the action names and provides examples. The token cannot exceed your own permissions in the selected scope. Enter a positive whole-number validity and select minutes, hours, days or years (365 days per year). There is no fixed day limit; values that cannot be represented precisely or exceed the server's supported time range are rejected.

## Users and teams

Open **Identity & Teams** under `/console/`. The **Users** tab uses `GET /users`, which is restricted to platform administrators even when a caller has a valid token; creating a user uses `POST /users` and the backend's password policy. Newly created users are **not** granted platform administrator privileges by the UI. Passwords are never persisted in browser storage and are cleared from the form after submission succeeds or fails.

The **Teams** tab uses `GET /teams`, returning only teams visible under the caller's server-side scopes. `POST /teams` requires the backend's `teams.create` permission. A missing permission results in 403 and is not worked around by the console. Select **View members** to read `GET /teams/{id}/members` for a visible team. The console shows add/remove controls only if the server sets `can_manage_members=true`; the `POST /teams/{id}/members` and `DELETE /teams/{id}/members/{user}` endpoints still enforce `teams.manage_members` for that exact team. This UI only offers `viewer` and `developer`; elevated roles cannot be assigned here. Sensitive responses are not saved in browser storage.

Team membership writes return only the explicitly affected user records. When resolving an identifier for add/remove, an exact immutable user ID takes precedence over a colliding username or email; this prevents ambiguous identifiers from selecting the wrong account. Team listing, details, member and pending-external-member reads also check the caller's **teams.read permission in the exact target team**, not just membership or a permission on another team.

**Pending OIDC identities:** Expand **Pending external OIDC members** in a team's member view to read `GET /teams/{id}/external-members`. With server-side `teams.manage_members`, add rules via `POST /teams/{id}/external-members` or remove via `DELETE /teams/{id}/external-members/{pending}`. Each rule binds a trusted HTTPS issuer to either an exact case-sensitive `sub` or an email that the IdP marks `email_verified=true`; these are mutually exclusive. Pending identities do not auto-link to existing local users. The UI permits only `viewer` and `developer` roles.

**Atomic team role changes:** The team member screen supports **Change role** for ordinary `viewer` and `developer` members. It calls `PUT /teams/{id}/members/{user}/role` with `{"expected_role":"developer","role":"viewer"}` (both fields mandatory). Unlike the legacy additive `POST /teams/{id}/members`, this operation locks the membership, checks the expected role, removes all previous ordinary team grants, and inserts exactly one replacement role in a single transaction. Concurrent stale updates return HTTP 409; invalid or elevated roles are rejected. It does not alter membership, global roles or other teams. An existing `team_admin` grant cannot be changed through this screen. Removed permissions are re-evaluated on existing Session/API Token requests; affected delegated API Tokens may need reissuing.

**Stale role or revoked access:** If a role update returns HTTP 409, the console closes the stale editor, fetches fresh member and team data, and asks the operator to review before retrying. HTTP 403 disables member mutations for that open team; reopening requires a fresh server capability. If the team is no longer visible, its dialog is closed. **Administrator handoff and compatibility:** `DELETE /teams/{id}/members/{user}` now returns **HTTP 409** if it would remove the final `team_admin` grant or the final enabled `team_admin`; a disabled backup does not preserve operable administration. This is an intentional HTTP API safety tightening; integrations relying on removing the only administrator must transfer first. `POST /teams/{id}/admin-transfer` accepts `from_user_id` and `to_user_id` for an **existing** team member. Only the departing administrator using an interactive session (or an interactive platform administrator) may initiate a transfer; API Tokens cannot. The transaction locks the team and both membership rows, grants `team_admin` to the successor, removes the departing user's `team_admin`, and retains their other ordinary team roles or adds `viewer` if none remain. Stale membership, disabled successors and already-administrator successors return 409 without partial changes. The legacy Java `IdentityStore.removeTeamMember()` method retains its prior internal semantics, so the invariant applies to the HTTP-safe removal path, not arbitrary direct database writes.

**GA security change — administrator grant paths:** Regular team member creation (`POST /teams/{id}/members`), initial `POST /teams` member lists, and pending external OIDC invitations (`POST /teams/{id}/external-members`) now accept only `viewer` or `developer`. An explicit `team_admin` or its legacy `owner` alias returns **HTTP 403**, even with a full-privilege API Token or an interactive administrator. Batch requests fail before any members are added. The team creator still becomes the initial `team_admin` when a NEW team is created, as specified by the `teams.create` permission. To grant administrator access to an existing local user, an **interactive platform administrator** must use the separately audited `POST /users/{id}/roles` endpoint; API Tokens cannot grant `platform_admin` or `team_admin`, nor create users with `is_admin=true` or privileged `role_assignments`. Ordinary provisioning remains available within granted scope. The existing `admin-transfer` endpoint retains its interactive self-transfer/platform-admin policy. **Migration:** previously stored OIDC pending `team_admin` assignments now fail closed *before* first-login provisioning or membership changes, including for existing mapped users. An operator with `teams.manage_members` must remove the legacy pending rule, enroll the identity with `viewer`/`developer`, then use interactive platform administrator approval for any elevation. No automatic downgrade or silent authorization occurs. The Java store's trusted internal seed APIs are retained for compatibility and are not public privilege-grant contracts.

**Disabled administrator recovery:** A disabled backup can be removed while an enabled administrator remains. If only a disabled administrator remains, an interactive platform administrator can transfer the role to an existing enabled team member. These HTTP checks do not constrain direct SQL status changes or the legacy internal Java removal method.

### Identity and API-token security

Clever sets `Cache-Control: no-store` and `Pragma: no-cache` on identity and API-token administration responses (including authentication failures). On these management routes, the gateway checks API tokens delegated by a local user against the current JDBC user status, team membership, and role grants on **every** authenticated request. Removing a member, downgrading their permissions, or disabling their account makes affected existing tokens unusable on those routes before JWT expiry. Revoke and reissue affected tokens. A previously issued bootstrap-subject API token is valid only while the management bootstrap credential remains configured. A token's catalog `is_active` field reflects expiry/revocation, not necessarily the current identity authorization state.

### Interactive session management

Open **My Sessions** in the console to list the current user's active sessions using `GET /auth/sessions`. The API accepts **interactive session JWTs only**, not an API Token or bootstrap credential. The response contains at most 100 session records with IDs and issued/expiry times (epoch **seconds**); the `count` field counts returned rows, not every session in the account. Use `DELETE /auth/sessions/{sessionId}` to revoke an owned session, or `POST /auth/logout-all` to revoke every owned session. Revoking the current session or signing out everywhere clears the in-memory credential and applicable stored session JWT immediately. Session IDs are masked; the page does not display the raw JWT or full JTI.

**Search teams:** `GET /teams?search_query=engineering` filters only teams already visible to the caller, matching name or description case-insensitively (up to 500 characters). Missing or blank search returns the original unfiltered list; duplicate parameters, control characters, or overlong values return HTTP 400. Search never grants access to hidden teams. This API does not yet include the upstream team `slug`, cursor, `skip` or `limit` contracts, so it is a **partial** ContextForge team-search alignment.

The user list can add the ordinary global `platform_viewer` role from a local interactive session. This is an additive grant, not a role replacement; the current API does not list or revoke global roles. Server-side authorization remains authoritative.

## Audit trail

After signing in at `/console/`, open the **Audit Trail** tab. The page is read-only and requires server-side `audit.read` permission; a logged-in user without that permission receives HTTP 403. Filters support user ID, action, and success/failure. Pagination uses `/audit?limit=21&offset=0` for a page of 20 items: the API's `count` is **the returned count**, not the total number of records. Switching or clearing credentials unmounts the audit view and cancels in-flight requests. The page can export audit records using the current filters; the server checks the separate `audit.export` permission. Each page contains at most 250 records and downloads as a separate JSON file. Download and save each successive page when more are available; the current page can be downloaded again if needed. Changing filters or identity clears the continuation state. Files retain the server-provided record fingerprints and may contain sensitive information; downloading does not acknowledge archival. The export time boundary is not a database transaction snapshot: concurrent writes or retention cleanup can affect completeness.

**JVM RC recovery acceptance:** The GA candidate runs the same JVM archive against a populated MySQL database, verifies persisted Gateway/Tool state and anonymous HTTP 401, sends `SIGKILL` to the verified JVM, then restarts the exact candidate and repeats the checks. This runs only in the standalone JVM RC and the pre-Native stage of the dual-runtime RC, not ordinary CI. It does not demonstrate cross-version schema downgrade or rollback; follow [JVM GA](../../jvm-ga.md) and [dual-runtime RC](../../release-candidate.md) for release evidence.

**Legacy core migration-history compatibility:** Real PostgreSQL/MySQL and H2 tests check that an old unscoped core history (`clever_schema_version` versions 1–8) can be bridged to modular history without losing Gateway/Resource records. These fixtures use the current physical schema and **do not** prove that an older Clever executable or its original schema can be upgraded; that requires a separate pinned historical runtime and database backup test.

**Database downgrade protection:** Startup now refuses a database whose migration history contains versions unknown to the current Clever binary in any loaded migration module or the legacy core history. This prevents an older binary from silently writing to a newer schema before applying pending DDL. It also refuses any persisted module whose migration implementation is **absent from the current distribution**, even if all known versions are valid. Reinstall that module or use a tested data/schema decommission procedure; do not delete migration history to bypass the fence. This does **not** restore a database or provide automatic schema rollback. For an actual rollback, restore a validated backup and follow the version-specific upgrade plan.

**MySQL logical backup recovery in release candidates:** After JVM crash recovery, the RC snapshots the populated, disposable MySQL smoke database and imports the logical backup into a **separate** disposable schema. It launches the identical JVM candidate once against the restored schema and rechecks persisted Gateway/Tool data and anonymous management HTTP 401. The SQL dump is held only in a private temporary Runner directory and is never uploaded as a release artifact. This establishes same-version MySQL backup-restoration evidence, **not** real cross-version upgrade/rollback or PostgreSQL restore compatibility.

**First GA upgrade scope:** The previous prerelease is a change-history reference. A supported cross-version upgrade requires a released baseline and a representative source schema.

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
- The default TCP port is 6011, and HTTP/3's UDP port follows the TCP port. TCP TLS defaults to enabled when the certificate and key are configured. For an isolated cleartext h1/h2c test alongside TLS HTTP/3, set `CLEVER_TCP_TLS_ENABLED=false` and enable h2c and HTTP/3.
- On Linux, Clever starts io_uring with one-shot `POLLIN` by default. The JVM option `-Dio.netty.iouring.pollAddMultishotEnabled=true` enables multishot polling.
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

## Advanced configuration for snapshots, plugins and rate limits

For registered LLM HTTP routes and Realtime/FunASR WebSocket setup, a verified JDBC plugin runtime policy is loaded in the same background transaction as caller authorization and routing. Enabled HTTP hooks run from that generation; disabled hooks are skipped. A changed or unavailable generation rejects the request without repeating a hook or upstream call. Custom runtime stores retain their existing behavior; enabled LLM caches may still access the database on requests. Mounted passthrough candidates use this policy too, so an unknown path can return 503 when the snapshot is unavailable. If policy changes after an LLM HTTP handler begins, the gateway returns an outcome-unknown HTTP 409 with `retryable:false` and `x-should-retry:false`; it does not replay the operation. Streaming responses not yet sent are aborted. Clients must handle this uncertain result without automatic retries. A FunASR handshake returns HTTP 503 if the policy generation changes before the upgrade.

The experimental Gateway/Tool snapshot shadow mode is disabled by default and does not reduce MCP request database queries. See [snapshot shadow mode](../../snapshot-shadow.md) for configuration and limitations.

Production MCP snapshots are separate from shadow mode. After globally disabled plugins are re-enabled, snapshot-backed requests can still observe the disabled state until refresh or expiry. The normal maximum age is five seconds, configurable with `CLEVER_SNAPSHOT_MAX_STALENESS_MS`. While the database cannot provide a fresh snapshot, production MCP can serve the last successful one for up to one hour by default, configurable with `CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS`. Revocations can remain unseen during that window. Verify database-proxy and replication lag separately.

The default refresh interval for MCP, LLM, file, job, video, governance and shadow snapshots is 5 seconds. Set `CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS` to override it. The scheduler allows time to load the next generation before the current snapshot expires.

Local `prompts/get` and `resources/read` can use a snapshot with canonical, unique local hashes and supported authentication and policy. If federated rows exist, all federated hashes must be canonical; Resource reads require installed plugins to be globally disabled, and the fully validated target must have no matching federated hash. Ambiguous or unsupported requests use the existing database-backed route.

For these eligible local requests, an already mapped and enabled OIDC user without a matching pending invitation can use the same snapshot for authentication, authorization, resources and plugin policy. First-time provisioning and invitation redemption use the database route. OIDC signing-key discovery or refresh can still contact the identity provider.

Fully validated extension notifications without an `Mcp-Method` header or with an extension header can use the authentication snapshot when plugins are absent or globally disabled, authentication and policy are supported, and Direct Proxy is not selected. Other notifications retain their existing routes; `notifications/initialized` remains unsupported. When HTTP pre/post hooks are not installed, supported notifications can also use the verified production snapshot with global MCP plugins enabled; their MCP pre-request hooks still execute against the selected generation. The generation and caller are checked before and after the entire plugin chain, not between individual hooks. An observed change or revocation fails closed without replaying hooks.

A human-delegated API Token lets a program call a model within the permissions a user granted it. For example, a team script can use a member’s token without that member staying signed in. If the member loses permission to invoke the model, the gateway rejects the token once it observes the change.

With snapshots enabled, eligible MCP requests default to `CLEVER_MCP_AUTHORIZATION_MODE=memory`. Each replica checks delegated API tokens, owners, team membership and roles in its verified snapshot. Revocations take effect when that replica successfully refreshes the affected snapshot and can be delayed during a database outage. Set `CLEVER_MCP_AUTHORIZATION_MODE=database` for the previous live checks. Explicit `memory` requires supported snapshots at startup.

The LLM data plane uses [snapshot authorization by default](../../llm-replica-contract.md#snapshot-authorization-in-memory-mode) for human-delegated API Tokens and OIDC callers mapped to them. For management, direct A2A, legacy MCP routes and data planes in `database` mode, the gateway checks the token, account, team membership and roles against the database on every use. If a required live check cannot reach the database, the gateway returns HTTP 503 before dispatch. It cannot recall requests already sent. Bootstrap-subject API Tokens still require a configured bootstrap trust anchor.

Eligible local Prompt/Resource reads use the same snapshot for enabled HTTP, MCP and fetch hooks. If the generation changes during hooks, the request is rejected without replaying them; external access performed by plugins is outside this guarantee. Validated extension notifications have separate snapshot eligibility; other routes may still access the database synchronously.

Eligible root and Virtual Server catalog `tools/list` and `tools/call` use the same caller and HTTP-plugin policy generation, including for verified, already mapped OIDC users. If Tool handling has started and the generation changes, the correlated MCP error reports `outcome: unknown` and `retryable: false`; do not automatically repeat the call. Unsupported policies keep the complete database-backed path. First-time OIDC provisioning, invitation transitions and Task persistence retain their existing database paths.

Snapshot-backed gRPC Tool listings and calls read registrations and Reflection results from memory. The gRPC management API, Tool Preview, and legacy MCP gRPC path still read the database on request. Eligible direct A2A calls on a running instance use the same outage window and recheck the caller and Agent against the current snapshot before dispatch. A missing or expired snapshot returns HTTP 503. Legacy A2A calls and process startup require a database connection. [Database outage behavior by route](../../CONFIGURATION.md#database-outage-behavior-by-route)

When Tool or A2A plugin bindings exist, supported MCP list requests, server discovery, and cancellation notifications can still use snapshots and execute global MCP hooks; `tools/call` may still fall back to the database-backed path.

For catalog Tools, the background snapshot resolves team bindings using the database's own rules in the same consistent transaction, up to 256 team/Tool pairs and 20,000 matched bindings. Calls can use it when those bounds hold and no unsupported Agent bindings exist. Direct Proxy calls with Tool bindings, exceeded bounds, and other unsupported cases retain the database-backed path; targets absent from a selected snapshot are rejected.

Agent bindings with `on_error: fail` or `ignore` can also be pre-resolved in that transaction, up to 256 team/Agent pairs and 20,000 matched bindings. `on_error: disable` retains the database-backed path because disabling after failure is durable.

Gateway circuit policies are persisted and refreshed in the background. Circuit state and half-open probes are independent on each replica; status and reset operations affect only the replica serving that management request. There is no circuit limit unless a policy is configured. Policy changes can take effect after snapshot refresh, and an unavailable or expired policy snapshot rejects requests.

The optional Tool circuit-breaker plugin also maintains its rolling window and half-open probe separately on each replica. Its state is reset when that replica restarts.

MCP and Tool rate limits are disabled unless configured. Each replica uses independent Bucket4j token buckets, which reset on restart; aggregate capacity can increase with the number of replicas. Tool bindings support only `backend: memory` and `algorithm: token_bucket`; existing `fixed_window` and `sliding_window` settings must be changed explicitly and are not converted automatically.

For MCP, `requests` is both the number of tokens refilled per `window` and the bucket capacity; after an idle period up to that many requests can be admitted in a burst. This is neither an exact sliding window nor a quota shared among replicas.

Optional MCP data-plane audit uses a bounded in-memory queue and background persistence; Direct A2A audit remains enabled independently. The default queue capacity is 10,000 (`CLEVER_DATA_PLANE_AUDIT_QUEUE_CAPACITY`); full queues discard new records. Failed writes are retried up to 3 times after the initial attempt (`CLEVER_DATA_PLANE_AUDIT_MAX_RETRIES`), with a 1-second delay (`CLEVER_DATA_PLANE_AUDIT_RETRY_INTERVAL_MS`, milliseconds); exhausted records are discarded. The same ID is reused for retries. Shutdown attempts a bounded drain; crashes and forced termination can lose records. Monitor `clever_audit_data_plane_dropped_total` and `clever_audit_writes_failed_total`; this is not lossless audit.

Direct A2A invocation audit remains enabled independently of the MCP audit switch and uses the same queue.

## LLM endpoints and policies

| Endpoint or field | Supported values |
| --- | --- |
| `GET /v1/models` | Enabled, routable aliases granted to this caller |
| `POST /v1/chat/completions` | One buffered or SSE text completion; use the public alias |
| `POST /v1/embeddings` | Batch or single embeddings from an alias with the Embeddings capability |
| `POST /v1/rerank` | Rank text documents with an alias configured for Rerank |
| `POST /v1/audio/speech` | Synthesize audio with a Text to Speech alias |
| `POST /v1/images/generations` | Generate a raster image using an Image Generation alias |
| `POST /v1/responses` | Stateless text and function-tool Responses with JSON or SSE |
| `messages` | Nonempty array, string content, developer/system/user/assistant roles |
| `temperature`, `top_p`, `presence_penalty`, `frequency_penalty` | 0–2, 0–1, −2–2, −2–2 |
| `max_tokens` or `max_completion_tokens`, `n`, `stop` | One positive 32-bit limit, one choice, one string or 1–4 strings |
| `stream`, `stream_options.include_usage` | Boolean. Final counts depend on the provider |

Register a direct alias such as `vendor/*` with an upstream model like `*` to serve a model family. Grant the wildcard alias to the caller. An exact registration has priority, and models matched by the same wildcard share its quota. [Wildcard model aliases](../../llm-registry.md#wildcard-model-aliases)

In the routing policy, each Chat target can choose how translated Messages or Responses handle later instructions: **Legacy** preserves existing behavior, **Preserve** keeps system/developer roles, and **As user** sends marked reminders with lower authority. The selected fallback uses its own setting. [Details](../../llm-registry.md#mid-conversation-instructions-on-translated-chat-targets)

Grant a `decisions` alias to classify text or score it on an ordered scale. Choose `openai`, `typesafe`, `openrouter` or `azure-openai` for Microsoft Foundry. Send a question array to `POST /v1/decisions`, or named questions to `POST /v1/systemone`. [Decision models](../../llm-registry.md#decision-models)

For Foundry Cohere, `azure-cohere` accepts up to 96 text inputs. Use `encoding_format` to request `float` or `base64` directly. An optional single-entry `embedding_types` array must agree with it. Vertex SDK clients can use the `v1beta1` Google publisher path with a Clever token and a `gemini_generate` alias. The project and location must match the registered Vertex Gemini provider.

Use a Files alias on an OpenAI-compatible provider and grant it to the caller. Select it with `X-Clever-Model` on upload. Use the returned file ID to read metadata, download content or delete the file. [Files API](../../llm-registry.md#files)

Grant the caller a Batch or Fine-tuning alias and a Files alias on the same provider. Upload the dataset, then use its public file ID to create the job. Retrieve the job to refresh its status. [Asynchronous jobs](../../llm-registry.md#batch-and-fine-tuning-jobs) With production snapshots, file bindings and deletions are written asynchronously. An uploaded file cannot be read or used as job input until its binding is confirmed in the database; other replicas observe changes after refresh. A full write queue rejects mutations before upstream dispatch, and abrupt termination can lose pending bindings. Batch and fine-tuning bindings, status changes and event cursors are also written asynchronously. A new job is unavailable for polling until its binding is confirmed. Pending status can temporarily differ between nodes; the first terminal state stored in the database wins. Generated files become readable after persistence and snapshot refresh. A duplicate provider job ID invalidates the unconfirmed handle. If an associated team or resource has been deleted, a binding rejected by a database constraint is invalidated without blocking later writes.

Use a granted Video generation alias on Zhipu AI to submit a text prompt, poll the job and download the MP4. A Gemini GenerateContent alias accepts Gemini SDK text and supported function calls. [Video jobs](../../llm-registry.md#asynchronous-video-generation) · [Gemini API](../../llm-registry.md#gemini-generatecontent) With production snapshots, new video bindings and status changes are persisted asynchronously. The submitting node can read its pending changes; another node observes them after persistence and refresh. A full write queue rejects a new mutation before upstream dispatch; abrupt termination can lose unpersisted bindings. Providers without a verifiable request identifier require database confirmation before their video job can be polled or downloaded. If persistence detects an existing binding for the same provider task ID, the pending handle is invalidated.

Zhipu `PROCESSING` appears as `in_progress` from submission onward. By default Clever proxies the MP4 and keeps signed URLs private. Enable `CLEVER_LLM_VIDEO_REDIRECT_ORIGINS` only for trusted HTTPS origins and clients allowed to see signed URLs. Strip gateway credentials before following a 302 and enforce download limits in the client. [Download policy](../../CONFIGURATION.md#video-asset-delivery)

To check video prompts, bind a local input rule to `"surface":"video"` in `CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS`. Enforced block and redact matches return 422 before submission and quota use. Monitor mode leaves the prompt intact. Polls, downloads and generated media are outside this check. [Video prompt rules](../../llm-registry.md#video-prompt-rules)

Use a granted Realtime alias for text and audio WebSocket sessions. Use governed passthrough to grant a specific provider HTTP method and path. [Realtime WebSocket](../../llm-registry.md#realtime-websocket) · [Governed passthrough](../../llm-registry.md#governed-passthrough)

Realtime rejects binary messages by default. Only [enable binary forwarding](../../llm-realtime-traffic.md#realtime-binary-messages) for trusted model and provider versions where content inspection is unnecessary.

Set a path prefix, an inbound Host rule, or both in `passthrough_match` to mount a granted operation under a custom path. [Mount a provider operation](../../llm-registry.md#mount-a-provider-operation)

To keep an existing client path, set `CLEVER_LLM_URL_REWRITES` on every replica and restart. The first rule matching the incoming Host and path selects an existing inference endpoint or an authorized mount. Rewriting defaults to off. [LLM URL rewrites](../../llm-registry.md#llm-url-rewrites)

Set **Capability → Embeddings** when configuring an embedding alias and grant that alias to the caller token. Use the same alias with `client.embeddings.create(model="search-embedding", input=["first", "second"])`. Usage is attributed to the caller, alias and actual provider. [Embeddings API](../../llm-registry.md#embeddings)

Create a **Rerank** alias using a provider that serves the compatible `/rerank` endpoint, then grant the alias to the caller token. Send a query, a list of text documents and an optional `top_n`. Results identify the ranked documents by their original indices. [Rerank API](../../llm-registry.md#rerank)

Choose **Capability → Text to Speech** for an OpenAI-compatible provider with a Speech endpoint and grant the alias to the caller token. Call `client.audio.speech.create(model="speaker", voice="alloy", input="Hello")` to generate binary audio. The SDK also supports incremental downloads. [Speech API](../../llm-registry.md#speech)

Choose **Capability → Image Generation** on an OpenAI-compatible provider and grant the alias to the caller token. Use `client.images.generate(model="illustrator", prompt="A blue bicycle")` and decode `data[0].b64_json` to get the image. The route returns one buffered PNG, JPEG or WebP per call. [Image Generation API](../../llm-registry.md#image-generation)

For uploaded media, choose **Image Editing**, **Audio Transcription** or **Audio Translation** on a compatible alias and grant it to the caller token. The OpenAI SDK sends multipart uploads through `client.images.edit`, `client.audio.transcriptions.create` and `client.audio.translations.create`. In **Quotas → Conditional quota policies**, configure request limits for matching callers, team members, models and providers, and schedule pauses for each policy. [Image Editing API](../../llm-image-editing.md) · [Audio Upload API](../../llm-audio-upload.md) · [Conditional Quotas](../../llm-registry.md#conditional-request-quotas)

For [streaming transcription](../../llm-audio-upload.md), send `stream=true` with `json` or `diarized_json`. Read the SSE events until `transcript.text.done`. Translation remains buffered.

To limit one person in a team policy, enter their user ID in **Team member ID** (`match.member_id`). Only requests using a local API token verified to belong to that member match. Leave this field blank to skip the member filter.

In [conditional quotas](../../llm-registry.md#conditional-request-quotas), group by up to eight dimensions. For example, select `member`, `model` and `tag:region` to count each combination separately on each gateway. A missing value skips the policy. Add a team rule to cover all requests.

For verified caller tags, group by `caller_tag:region`. The existing `tag:region` grouping still uses account tags with provider fallback. In **Additional conditions**, combine up to 16 tests in three levels using AND, OR and negation. A missing dimension fails a test even when negated. Select **Sliding** for minute, hour or day limits to count across fixed boundaries. Each gateway keeps its own sliding counts in memory. Restarting it clears those counts. Fixed windows remain the default.

Select **Combine multiple limits** to apply request, token and concurrent attempt limits together. Leave unused limits blank. Zero blocks matching attempts. For example, `rpm` of 20 and `concurrency` of 3 allow up to 20 attempts in a minute with three in flight. Each gateway keeps these counts in memory in every accounting mode. A restart clears them.

For **Tokens per minute** or **Tokens per day**, **Token charge time** defaults to **At admission**. The gateway reserves one token and adjusts the starting window when usage arrives. Select **At completion** to count reported or estimated usage in the finishing window. Missing usage then counts as zero. Concurrent attempts can exceed either limit. This choice leaves direct quotas and monetary charges unchanged.

For a combined request limit, **Count requests by** defaults to **Each admitted attempt**. Select **Once across retries** only for policies independent of the target. The first admitted attempt counts once for retries and failovers of that call. Direct limits, target-specific rules, concurrency, tokens and spend continue to apply to each attempt. Panel calls, the judge and retrieval follow-ups count separately. Upgrade every replica before enabling this option.

Select **Once per Headroom turn** (`ccr_turn`) to count an admitted request and its retrieval rounds once on the same target and account. Retries and failovers count separately. Use model tags here and put provider and account rules in separate policies. Every round still checks rights, direct limits, tokens, concurrency and spend.

Choose **Capability → Responses API** on a supported alias and grant it to the caller token. Use `client.responses.create(model="respond", input="Hello")`. Send any prior messages and tool results in the next request. For an upstream that serves Chat Completions or Anthropic Messages, choose **Responses API via Chat adapter**. The caller still uses `/v1/responses`. For a native upstream that stores responses, choose **Stateful Responses API** and pass the returned ID as `previous_response_id` on the same alias to continue. [Responses API](../../llm-registry.md#responses-api)

On a stateless Responses alias using the Chat bridge, a `function_call_output` may carry a JSON object when its matching call appears earlier in the same input. Use `tool_choice.type=allowed_tools` and `mode=auto` or `required` to expose only the listed, currently active functions or custom tools. Match type, name and namespace exactly. Native and stored calls keep their existing formats.

Responses accepts inline WAV or MP3 audio through compatible Chat targets and inline PDF documents through compatible OpenAI targets. [Inline audio and PDFs](../../llm-registry.md#inline-audio-and-pdfs)

Set the alias capability to **Text Completions** on an OpenAI-compatible provider that supports the legacy endpoint, and grant the alias to the caller token. Use `client.completions.create(model="text", prompt="Write a sentence.")` for JSON or add `stream=True` for SSE. [Legacy text completions](../../llm-registry.md#legacy-text-completions)

Set the provider protocol to **Anthropic Messages** and provide the Anthropic API prefix and key. Use a Chat alias for Claude through `client.chat.completions`. JSON, SSE, function tools and usage are translated for the SDK. [Anthropic Messages](../../llm-registry.md#anthropic-messages-provider)

For a native Claude alias, enable **Anthropic prompt caching** in **Model aliases** and choose a five-minute or one-hour lifetime and one or two breakpoints. Usage reports separate cache reads and writes. [Anthropic prompt caching](../../llm-registry.md#anthropic-prompt-caching)

For Azure OpenAI, select **Azure OpenAI** as the provider protocol and enter the resource origin. Set the upstream model ID to the Azure deployment name. Use an API key or an Entra service principal credential. [Azure setup and API versions](../../llm-registry.md#azure-openai-provider)

Azure native stateless Responses uses `/openai/v1/responses` with the deployment in `model`, even when Chat uses a dated API version. Choose `responses` or select `native` for an Azure target in `responses_auto`. Automatic Azure targets default to the Chat bridge. Stored continuation is unavailable on native Azure targets.

For **AWS Bedrock**, use the regional Runtime origin and SigV4 credential JSON. For **Google Vertex AI**, use the project and location URL and a service-account key. Each supports Chat and selected text embedding models. [Bedrock setup](../../llm-registry.md#aws-bedrock-provider) · [Vertex AI setup](../../llm-registry.md#google-vertex-ai-provider)

Anthropic SDK clients can call `/v1/messages` with a Clever caller token as the API key and a granted Chat alias. Upstream targets can use Anthropic or a Chat Completions provider that supports the requested fields. SSE ends with `message_stop`. The `/v1/messages/count_tokens` endpoint accepts a native Anthropic or supported Vertex AI or Bedrock Runtime Claude target. Request and concurrency limits apply, and the estimate stays outside inference usage. [Anthropic client setup](../../llm-registry.md#anthropic-messages-clients)

Caller, model and provider quotas must all admit each attempt. RPM/TPM use UTC minutes and daily tokens reset at UTC midnight. Each token-metered attempt reserves one token. By default, provider usage or an available Chat text or tool estimate settles once against the original window. In-flight requests can exceed the token limit. The Usage report shows estimates separately. Cached tokens count within input. Unknown usage is displayed separately from zero. Concurrency is released on completion, disconnect or timeout. A crashed replica’s lease expires after the upstream request timeout plus one second.

All modes include estimated tokens by default. Set `CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE=true` to release their provisional TPM and daily tokens. If either input or output is estimated, the exemption covers that entire attempt. Other attempts are settled separately. Enable this only for trusted callers. A stream closed before the provider's usage frame can also qualify for the exemption. Conditional token limits also honor this switch. With exclusion on, an estimated attempt releases its admission reservation or adds zero tokens at completion. With no usage at all, direct limits and admission accounting retain one token. Completion accounting adds zero. Requests, concurrency, fully reported attempts, budget holds and recorded estimates retain their usual treatment. [Upgrade every journal reader](../../llm-replica-contract.md#estimated-token-quota-policy) before enabling this option. Replay honors the original decision even after a setting change.

In **Model aliases → Routing policy**, add up to two other team providers, enter their native model IDs and save them in priority order. The gateway tries higher priority tiers first and applies the selected strategy within each tier. At equal priority, ordered failover starts with the primary. Set a shared provider budget in **Quotas** and filter **Usage** by provider to see actual attempts. An interrupted stream ends without switching providers. Choose ordered failover, weighted round robin or session affinity. Assign weights from 1 to 100 and use `X-Clever-Session-ID` for the default session affinity policy. In the same editor, set the maximum fallback targets, retries per target, retry delay, retryable upstream statuses and Retry-After limit. Enable target health checks in the same editor to set the failure threshold and cooldown and see each target's status. A normal inference request verifies recovery. The routing editor also offers lowest cost, lowest latency and lowest load. Lowest cost uses current prices in one currency. With production LLM snapshots enabled, lowest latency, lowest load, and health cooldowns are local to each gateway process and reset on restart; replicas do not share recovery leases. Without snapshots the established shared database signals and cooldowns apply.

For weighted round robin, **Fallback order** defaults to registration order. Select **Cyclic** to continue after the first pick and wrap within its priority tier. For a concrete team OpenAI Chat primary, turn on background checks only if you accept additional provider charges. Enable `CLEVER_LLM_BACKGROUND_HEALTH_ENABLED=true` on the probing gateway and choose a public prompt, output limit, interval, timeout, ignored HTTP statuses and optional expiry. Leave expiry blank for three intervals. Probe timeouts count as 408. The default ignored statuses are 408 and 429, and an empty list ignores none. Keep credentials out of routing headers and cookies.

On routes without semantic selection, if the first health check blocks every eligible target before inference, an HTTP 503 response with `upstream_unavailable` can include `Retry-After`. Treat the number of seconds as a suggestion. A probe or recovery attempt can still fail. The gateway omits the hint when the wait is unknown.

Upgrade all replicas before choosing **Exponential with jitter** in **Same-target wait**. For inference retries, waits start at 250 ms and double up to 2 seconds. A valid, accepted `Retry-After` replaces this base. The delay field sets a minimum. Each wait adds a random 0–250 ms, up to 5 seconds total. Switching providers or accounts uses only the delay field. The request deadline and retry limits stay in force. Select **Fixed delay** to restore the default.

After upgrading every replica, enable [target health checks](../../llm-registry.md#target-health-and-cooldown) in the model alias’s routing policy. HTTP 408, 429 and all 5xx count by default. Choose up to 16 custom status codes or leave the custom list empty to ignore HTTP statuses. You can switch off timeouts and transport failures independently. A cooldown `Retry-After` limit of zero keeps the fixed duration. Set 250–600,000 ms to use positive provider hints up to that limit. Cooling a target does not grant additional retries.

In **Routing policy**, order headers, cookies, caller key ID and client IP by preference. The first nonempty value determines affinity. A custom list bypasses response caching. Leave each retry override blank to inherit the alias setting or enter 0–5. Zero disables retries on that target. The initial call, retries, account switches and failovers share a limit of nine attempts. Semantic lookups and Headroom CCR follow-up calls count separately.

To compress history, open **Headroom policy** on a Responses alias and choose a trusted service. A stored Responses alias sends only eligible history supplied in this request and never enables CCR. On supported stateless routes you can enable CCR and separately allow OpenAI Chat or Anthropic Messages bridges. Each provider call is metered separately. Combined usage normally requires a report from every round. When using the optional `X-Clever-Headroom-Affinity` header, route the same key to one Headroom instance for the whole turn.

After upgrading all replicas, you can set `turn_id_utf8` to limit Headroom turn IDs to 128 UTF-8 bytes. Set `estimate_missing_usage` only with CCR and combined usage enabled. Eligible buffered replies with estimates carry `X-Clever-Usage-Estimated: true`. By default, estimates count toward token quotas. The provisional hold stays in uncertain spend. Both options default to off. Disable them before rolling back.

To reuse completed CCR replies for identical Chat requests from the same caller, enable `cache_retrieval`, retrieval and usage aggregation, and set a positive cache TTL. Use caller-scoped exact caching with direct routing. A hit rechecks access and guardrails and returns the original totals without compression, generation or a second charge. Estimated usage, a single round or application tools prevent admission.

For [usage export](../../llm-registry.md#object-storage-usage-export), configure a separate HTTPS S3-compatible destination, Google Cloud Storage or Azure Blob. Use dedicated credentials. Delivery is best effort. Set `CLEVER_LLM_AZURE_BLOB_ENDPOINT` only to override the Azure Blob default with a trusted HTTPS origin. For a custom GCS XML API, set `CLEVER_LLM_GCS_ENDPOINT` only to a trusted HTTPS origin. It receives the storage bearer token. The token exchange stays with Google.

Only native Amazon S3 and GCS support [workload identity](../../llm-registry.md#cloud-identity-for-usage-export). Set `CLEVER_LLM_S3_AUTH_MODE` or `CLEVER_LLM_GCS_AUTH_MODE` to `cloud_identity` and omit that destination’s explicit export credentials and custom endpoint. Test the workload’s permission to create objects in the destination bucket.

Set the [prefix and compression](../../llm-registry.md#object-prefixes-and-compression) separately for each object destination. For plain NDJSON in Amazon S3, set `CLEVER_LLM_S3_COMPRESSION=none`.

[Object retries](../../llm-registry.md#object-upload-retries) are off by default. Set `CLEVER_LLM_S3_MAX_RETRIES=1` for one retry after a transient HTTP response. All attempts share two seconds and the same create-only object key. An uncertain write can still be reported as failed.

[Cache hit records](../../llm-registry.md#cache-hit-objects) are off by default. Set `CLEVER_LLM_S3_CACHE_EVENTS=true` to write accepted exact and semantic Chat hits under `cache_hit/`. The optional counts describe the cached reply. Keep them separate from billing. Embedding lookups can still incur charges.

Set `CLEVER_LLM_S3_JOB_EVENTS=true` to write [terminal job summaries](../../llm-registry.md#terminal-job-objects) under `job_terminal/`. This option is off by default. A committed batch or fine-tuning result can emit one summary. Polling adds no inference charge. Missing counts stay absent.

In **Spend & budgets**, set upstream model rates, the per-attempt hold and the team's daily, weekly, monthly or quarterly limit. Review estimated spend, live holds and uncertain holds by currency. JDBC gateways always use LLM snapshots, even when MCP production snapshots are disabled. Startup fails if the storage transaction domain cannot be verified. In `memory` mode, each gateway reserves money locally using the last loaded policy. Committed charges become visible to peers after their next successful refresh.

Set `clever.llm.accounting.mode=memory` in `clever.properties` or omit the setting for the same default. The old `local` value prevents startup. Before upgrading, change it to `memory` for asynchronous billing or `database` for live delegation checks and shared reservations. The environment override `CLEVER_LLM_ACCOUNTING_MODE=database` lets active gateways reserve TPM, daily tokens and budgets on one primary. Exhaustion returns 429 and unverified admission returns 503. Actual usage can exceed reservations. RPM, conditional rate limits and concurrency stay per process in all modes. Drain traffic, replay local journals and reconcile before switching every replica together. Remove journal settings before enabling `database`. The asynchronous delivery and journal guidance below applies to `memory` mode. See [accounting modes and recovery](../../llm-replica-contract.md#choose-a-billing-topology).

**Snapshot authorization for LLM calls.** Revocation takes effect on refresh with `CLEVER_LLM_ACCOUNTING_MODE=memory` and when the mode is omitted. Route inference to exactly one active gateway using external traffic controls. For model discovery and inference, the gateway checks human delegation for local API-token JWTs and mapped OIDC callers in the current verified LLM snapshot. It rechecks access before dispatch. Management, MCP and A2A keep their existing checks. In `database` mode the gateway also verifies human delegation against JDBC.

Revoked access may remain usable until refresh or expiry. The default maximum age is 5 seconds, or 1 hour from the start of the last successful load during a qualifying database outage. Set `CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS=0` to keep the normal limit during outages. Missing or expired snapshots block dispatch. JDBC startup, refresh and billing delivery, optional journal sync, shared caches, JWKS refresh, integrations and upstream requests can still perform I/O.

**Local deployment.** Use one gateway when it can handle peak load. For a warm standby, connect both gateways to the same primary with matching policies, signing and credential keys. Use an external load balancer to admit public traffic on one gateway only. Clever has no automatic leader election. Block all paths to the old active, drain streams, verify committed charges and replay, then confirm the standby's budget view before switching. Reverse the steps for failback. Active/active can temporarily overspend. RPM and TPM stay local to each process. See [handover and disk loss](../../llm-replica-contract.md#active-and-standby-handover).

**Default in-memory delivery.** Parallel consumers share a queue with a default limit of 131,072 writes in `memory` mode and 10,000 in `database` mode. The limit includes queued, delayed and in-flight writes. One request can enqueue both a usage record and a routing explanation. A larger queue absorbs bursts but can retain more heap and take longer to drain. It does not increase sustained database throughput. Set `CLEVER_LLM_USAGE_WRITE_QUEUE_CAPACITY` to a positive integer to change it. In-flight request tracking has a separate fixed limit of 8,192; when it is exhausted, accounting for an additional request can be lost even if the queue has room. Events for the same request retain submission order; other requests can be processed concurrently while a failed group waits for retry. After a database write fails, retryable SQL failures are retried up to 3 times after the initial attempt, with a fixed 1-second interval. Configure `CLEVER_LLM_USAGE_WRITE_MAX_RETRIES` (nonnegative; 0 disables retries) and `CLEVER_LLM_USAGE_WRITE_RETRY_INTERVAL_MS` (positive milliseconds). A write is discarded after its retries are exhausted, or immediately when the queue is full. Confirmed data/constraint errors and unrelated runtime failures are also discarded without retry. Each discarded write increments `clever_llm_usage_write_failures_total`; cumulative drops are logged at power-of-two counts. Graceful shutdown waits at most 10 seconds for all consumers; remaining writes can be lost. The typed event boundary does not provide durable or broker delivery. Account cooldown writes retain their existing behavior: if a database commit succeeds but its acknowledgement is lost, a retry can increment the limit count again and extend cooldown. This is separate from usage charges.

**Batch delivery.** In `memory` mode the in-process queue preserves order per request. A single collector groups up to 128 distinct requests for parallel writers. If a usage receipt and routing explanation for the same request are next to each other and both are available, they can share a commit. Each still uses one queue slot. The default window is 1 second from publication of the oldest event in the batch. Set `CLEVER_LLM_USAGE_WRITE_BATCH_WINDOW_MS` in milliseconds (0 disables waiting). Full batches and shutdown start draining early. Queuing, retries and database work can delay visibility beyond the window. PostgreSQL can insert routing explanations and eligible usage and spend details in one transaction. With an active team budget, successful provider-reported token charges can include caller, member and provider budgets, caller/model/target quotas and persistent fixed-window request limits. Conditional budgets, scoped alert thresholds and resource or budget tags still use individual settlement. Other settlements retain per-record handling. Monitor `clever_llm_usage_write_pending` for queued, retrying and active events. Stop traffic, wait for zero, then check failures and reconcile the ledger before shutdown.

**Billing failures.** `CLEVER_LLM_BUDGET_FAIL_MODE` defaults to `sticky`, which keeps using the local budget view. If asynchronous billing delivery keeps failing, `closed` rejects new attempts with an applicable blocking budget with HTTP 503 `budget_unverified` after `CLEVER_LLM_BUDGET_CLOSED_GRACE_SECONDS` (default 600, range 1–86,400). After database recovery, confirm successful delivery on that gateway. Without a journal you may need a controlled billable probe with no budget.

**Optional journal.** Set `CLEVER_LLM_USAGE_JOURNAL_DIR` to a private, persistent absolute POSIX directory (`0700`) per process and `CLEVER_LLM_USAGE_JOURNAL_KEY` to a separate 32-byte key in standard Base64. `CLEVER_LLM_USAGE_JOURNAL_CAPACITY` defaults to 10,000 entries (1–100,000, up to 256 KiB each after encryption). Terminal accounting waits for local disk synchronization. JDBC delivery remains asynchronous. A full or unwritable journal can stop new admissions immediately. Preserve the volume, key, path, JDBC URL and dialect for [replay](../../llm-registry.md#billing-delivery-and-local-replay). A lost disk or a crash before persistence can leave gaps.

For token totals by user, OIDC issuer or mapping rule, configure `CLEVER_LLM_USAGE_ATTRIBUTION_KEY` consistently across replicas. Collection is off by default. Team operators with `llm.read` and `llm.manage` can [query and export pseudonymous usage](../../llm-attribution-export.md). The report separates provider counts from estimates. Existing caller quotas still apply. The report includes provider counts received before interruption. Separately reported reasoning counts once at the output rate when the provider total confirms it.

For a DashScope Fun-ASR model, set the audio rate per second. Clever uses the provider-reported duration to settle each WebSocket task, including partial usage reported before a disconnect. [Model pricing](../../llm-registry.md#spend-estimates-and-team-budgets)

Uploaded transcriptions and translations keep the provisional amount by default. After upgrading every replica, check that you trust the providers and set the rate per second. Set `CLEVER_LLM_AUDIO_REPORTED_DURATION=true` to settle successful uploads with an unambiguous duration report. File headers never determine the charge. [Upload pricing](../../llm-audio-upload.md#charging-for-uploaded-audio)

For function calling on `/v1/chat/completions`, declare `tools` and read the returned `tool_calls`. Validate arguments in the application before executing. Send the results as `tool` messages with their `tool_call_id`. [Function tool format](../../llm-registry.md#function-tools) Null top-level `functions` / `function_call` and assistant-history `function_call: null` are treated as absent. Only OpenAI-compatible targets, the dedicated Anthropic adapter, Vertex Claude, Vertex AI Gemini 2.0 and 2.5 models with modern function support, and Bedrock Converse Chat accept the legacy subset, and the dedicated Anthropic adapter, the Vertex Gemini path and Bedrock Converse Chat accept a single choice only. Bedrock Converse Chat allows one call only, rejects `strict: true` and cannot mix legacy and modern fields, and its buffered and binary streaming responses are mapped to legacy Chat and SSE. Vertex Claude requires declared `functions`, a single choice and at most one returned call. It rejects remote images and `strict: true`. Use Messages for ordinary Claude conversations and modern tools. Vertex Gemini 3.x and other translated adapters reject legacy calls.

If an OpenAI-compatible Chat endpoint sends complete tool calls without an `index`, enable `CLEVER_LLM_CHAT_COMPLETE_TOOL_DELTAS=true` on every replica at startup. It is off by default. Each call needs its own ID and a complete JSON object as arguments. Mixing calls with and without indices in a choice fails. [Streaming tool rules](../../llm-registry.md#function-tools)

For an OpenAI-compatible provider that supports progress counts, set `CLEVER_LLM_CHAT_CONTINUOUS_USAGE_STATS=true` on every replica and restart. The default is off. A single-choice Chat stream can then forward the boolean `stream_options.continuous_usage_stats`. Set `include_usage` to `true` for one final usage summary. [Limits and billing](../../llm-stream-usage.md#optional-upstream-progress-counts)

For JSON output on `/v1/chat/completions`, choose an OpenAI-compatible model that supports `response_format`. Use `json_object` for JSON mode or `json_schema` for structured output. The same option works with SSE. [Structured output](../../llm-registry.md#structured-output) Vertex Gemini also accepts both formats. Selected Bedrock Converse targets accept `json_schema`. Check the model and verify the completed JSON in your application.

[Bedrock Titan](../../llm-registry.md#aws-bedrock-provider) accepts 1–9 texts per embeddings request. Each text incurs a separate quota and cost check. A failure after the first success stops the batch without returning any vectors. Completed calls remain billable.

For reasoning models on `/v1/chat/completions`, use an OpenAI-compatible target and set `reasoning_effort` as supported by that model. Read `reasoning_content` separately from the answer, and replay it in assistant history when the provider requires it for tool calls. [Reasoning models](../../llm-registry.md#reasoning-models)

Use typed `text` and `image_url` parts in a user message when calling a vision-capable model. The provider retrieves HTTPS images. Inline Base64 images share the request size limit. [Image input formats](../../llm-registry.md#typed-content-and-image-input)

For Chat audio input, choose **Chat Completions with audio input** on an alias with an audio-capable OpenAI-compatible or Azure OpenAI target. Send Base64 WAV or MP3 as an `input_audio` part of the user message. Buffered and SSE calls return the usual text or tool output. [Audio input formats](../../llm-registry.md#chat-audio-input)

For Chat audio output, select the audio-output capability and request `modalities=["text","audio"]`. Read buffered audio from `message.audio` or PCM16 chunks from `delta.audio`. [Audio output contract](../../llm-registry.md#chat-audio-output)

Under **Spend & budgets**, set warning or blocking budgets for a team caller or provider. Choose a UTC day or a calendar week, month or quarter in an IANA timezone. Optional thresholds are visible in the Console and can be delivered to an operator webhook. [Scoped spend budgets](../../llm-registry.md#caller-and-provider-spend-budgets)

Choose **Per team member** to share one limit across each verified member’s tokens. Totals cover all members. Configure caller and model tags through the [budget tag API](../../llm-registry.md#budget-tag-assignments), then add matching conditions in the console. If every target of a Chat alias is refused by its own target budget before any upstream attempt, the response reports the first target’s rule in configured order.

To let one inference issuer supply [verified cost tags](../../llm-registry.md#apply-verified-cost-tags), configure `tag_claims` in `CLEVER_LLM_OIDC_ISSUERS` on every replica and restart. Valid claims override the corresponding caller or team tags for that request. Missing or invalid claims leave existing assignments in place. Use only issuer-managed, non-sensitive labels because priced usage stores the effective values in plain text.

For a Chat alias, an exhausted provider or credential-specific budget skips that target without using a fallback slot. A team or caller cap stops the request. If all targets are over budget, Clever returns HTTP 429 `budget_exceeded`.

Open **Model aliases → Chat policy** to configure local Chat guardrails and opt into exact response caching for supported text requests. The cache TTL can be 1–604,800 seconds; upgrade every replica before setting more than 3,600 seconds. Before rolling back, lower affected TTLs to 3,600 or less and confirm every replica has observed the update. [Chat policy](../../llm-registry.md#chat-guardrails-and-exact-response-caching)

Chat caching applies to the caller only by default. Set `cache_scope` to `team` through the management API only for trusted callers authorized for this alias in the same team, because semantic reuse can reveal a teammate's response even for different prompts. Omitting it on PUT preserves the current scope, and setting it to `caller` reverts.

To expose Chat cache diagnostics to callers, set `CLEVER_LLM_CACHE_DEBUG_HEADERS=true` on each replica at startup (off by default). Hits include `x-clever-cache-layer`. Only semantic hits include `x-clever-cache-similarity`. A fresh response can carry `x-clever-cache: miss` even if the gateway could not store it. To opt eligible ordered text-only block arrays into the exact cache on Chat aliases with a positive TTL, set `CLEVER_LLM_CACHE_EXACT_TEXT_BLOCKS=true` on every replica at startup (off by default). It requires no semantic cache and does not enable embedding calls or change existing include_history behavior. Independently, to cache plain-string JSON-object responses, set `CLEVER_LLM_CACHE_EXACT_JSON_OBJECT=true` (`clever.llm.cache.exact.json.object=true`) on every replica at startup (off by default). With a positive TTL it uses exact-only memory or JDBC caching for plain-string prompts whose `response_format.type` is `json_object`, with no embeddings, semantic matching, tools, media, streaming or `json_schema`. Only assistant content that is exactly one valid JSON object is stored, rechecked on replay, with no schema change. For JSON mode with text-only block arrays, enable both settings. The same text limits apply. The semantic `include_history` option cannot replace the text-block setting.

To reuse empty answers, explicit refusals with null content, and nonblank text cut short by `length`, enable `CLEVER_LLM_CACHE_EXACT_EXTENDED_TEXT=true` on each replica at startup. It defaults to off and requires a positive TTL and caller scope. Only an exact text request can reuse these replies. A matching caller can receive the same refusal or incomplete answer until expiry. JSON-object and team entries keep their original rules.

Chat output guardrails inspect each returned tool call’s arguments separately, including across streaming fragments. An enforcing redaction match blocks structured arguments instead of rewriting them. Input guardrails also inspect function names and arguments in the selected history; tool-call IDs remain unchanged. An enforcing redaction match on those structured fields blocks the request. A tool call's arguments are a JSON document carried as one string, so they are also checked once more with their JSON string escapes resolved, and a word hidden inside them by Unicode escapes is found. Only arguments are checked this way: function names, message content and every other field are checked as they stand. The resolved text is only used to find a match; arguments that match are refused, never rewritten. When external or semantic checks are configured, each field is still sent as one text, and arguments that contain an escape are sent with the escapes resolved instead of as they stand, so the number and total length of the texts sent do not grow. In monitor mode a streamed response is checked frame by frame and delivered unchanged; a keyword rule is matched on the text as written and once more on the resolved text, with the same result however the provider splits the frames, and a regular expression is matched on both forms of the complete arguments. Configured external or semantic output inspection may send those arguments to the selected inspection or embedding service.

Operators can attach guardrails to MCP Gateways, Virtual Servers, passthrough routes and other supported inference protocols. [Protocol and route bindings](../../llm-registry.md#protocol-and-route-guardrail-bindings)

To check text on WebSockets, add separate `realtime` and `fun_asr` bindings to `CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS`. Chat settings alone leave both routes unchecked. [WebSocket text rules](../../llm-realtime-traffic.md#what-the-websocket-guardrails-inspect) apply to one reassembled message at a time and do not inspect audio.

Use local input rules on `speech`, `image_generation`, `image_editing`, `embeddings`, `batches` and `fine_tuning` to inspect text or job creation parameters before dispatch. `audio_transcription` and `audio_translation` support local rules on the optional prompt and the returned transcript. Enforcing output checks hold the supported transcript stream until completion. Binary files and generated media stay outside these checks.

Local input rules can inspect all messages (default) or only the latest turn. Each rule can inherit that choice or override it individually. Presidio has a separate `external_guardrails.input_messages` setting that also defaults to `all`. With `latest_turn`, the selected check skips earlier answered history and system/developer instructions. Presidio receives only the selected input text. Output inspection still covers the full answer. Upgrade every serving replica before enabling per-rule overrides or changing the Presidio window.

Rules support case-insensitive keywords and bounded regular expressions. Operators can reuse policies across deployment, model, team and caller scopes and configure semantic allow/deny screening for Chat Completions. [Chat guardrail bindings](../../llm-registry.md#reusable-chat-guardrail-bindings)

After upgrading every serving replica, open **Chat policy** and add a [local sensitive data rule](../../llm-registry.md#local-sensitive-data-rules). Choose one matcher per rule. Select one of nine built-in detectors with `pii`, or set `capture_group: 1` on a custom regex to mask only its first group. Test synthetic examples in `monitor` for false positives and missed matches before switching to `enforce`. Remove these rules before downgrading.

The same editor can connect a Presidio Analyzer and enable semantic reuse through an authorized Embeddings alias. Including conversation history is off by default; enabling it sends eligible history, including system and developer instructions, to the embedding provider. Upgrade all replicas before enabling it and disable it before rolling back. [External inspection](../../llm-registry.md#external-content-safety-with-presidio) · [Semantic caching](../../llm-registry.md#semantic-chat-response-caching)

To use a separate anonymizer, select **Presidio Analyzer and Anonymizer** and enter both HTTPS base URLs. A shared bearer credential requires the same origin. Choose **Redact** to apply per-entity actions. **Block** rejects every match in enforce mode. Leave the entity list empty to use all recognizers. Review both destinations before enabling this option because matching text can reach both services. [Presidio pipeline](../../llm-registry.md#presidio-pipeline)

In **Chat policy**, enable **Format single user messages with their role** to add the user role and a final newline to a single embedding input. This option (`semantic_cache.include_user_role`) defaults to off and leaves conversation history under its own switch. Upgrade every replica first, recalibrate the similarity threshold and turn the option off before downgrading.

After upgrading every serving replica, enable **External guardrails** and select **OpenAI Moderation**. Enter a separate OpenAI key and set a timeout of 50–2,000 ms. Switching services never carries over a key. Review `external_guardrails.input_messages` before saving. This option sends the selected input text to `https://api.openai.com/v1/moderations` using `omni-moderation-latest`, even in monitor mode. The default `all` covers every message. Select `latest_turn` to omit answered history and system/developer instructions.

**Monitor** records flagged input and continues. **Enforce** blocks it before inference (HTTP 422). If the remote check fails, enforce mode returns HTTP 503 by default. Enable `fail_open` only if requests may continue during such failures. [OpenAI Moderation settings](../../llm-registry.md#openai-moderation-for-input-text)

For output checks, enable **Configure Moderation service and output checks**. Review the HTTPS base, model and fields. Re-enter the key if you switch modes or destinations. Selected text is joined with newlines. Output can include cached answers and tool arguments, even in monitor mode. If `category_thresholds` is nonempty, only listed scores at or above their thresholds trigger a finding. Choose `output_fail_open` separately for output failures. It defaults to false.

After upgrading all replicas, select **Lakera Guard** and enter a separate API key. Choose input, output or both. Even in monitor mode, Clever sends selected input as `user` and enabled output, including cached text and tool arguments, as `assistant` to the configured service (default `api.lakera.ai`). Enable enforcement for each role in Lakera and in Clever. Enforce holds streamed output for inspection. Monitor forwards it immediately. Input and output each have their own failure switch, both off by default. Enter the optional `project_id` for both directions or leave it blank for the default policy. Re-enter the API key when changing projects or returning to the default. [Limits and failure settings](../../llm-registry.md#lakera-guard-for-input-text) Use `lakera_base_url` only for a trusted HTTPS service. Clever appends `/v2/guard` and sends the key and selected text. Changing or clearing a custom base requires a replacement key.

In **Chat policy**, select Bedrock Guardrails, Azure Prompt Shield, Azure Text Moderation, either Aliyun service or a trusted custom HTTPS service. Configure a separate credential and select input, output or both. Monitor mode still sends text to that service. Enforce holds streamed output and checks cached replies. Lakera can optionally mask attributed personal data. Upgrade every replica before enabling these settings. [Credentials, limits and failure behavior](../../llm-registry.md#external-chat-screening-services)

For a custom service, leave `include_model` off unless the service must select a rule by model. Enabling it sends the public alias in `model` for input, output and cache checks. The provider’s deployment name and the caller’s credential remain private.

For Messages, Responses, Gemini, text completions and rerank, operators can add an `external` definition in [protocol bindings](../../llm-registry.md#external-review-for-text-protocols). Use `action=block` and all input messages. The configured service also receives text in monitor mode. Inject secrets at deployment and restart every replica after changes. Enforced streams wait for review of the assembled output.

Use the Chat policy editor to select one model by meaning or run a bounded panel and judge. [Semantic routing](../../llm-registry.md#semantic-model-routing) · [Ensemble](../../llm-registry.md#multi-model-ensemble-and-judge)

In **Chat policy → Semantic routing**, turn on **Keep the selected provider for this session** to reuse a successful match for one caller. Send one `X-Clever-Session-ID` or `X-Aisix-Session-ID` on each Chat request. The idle timeout defaults to 3,600 seconds. Each gateway keeps its own entries and loses them on restart. A hit skips the embedding or classifier call. Authorization and Chat charges still apply.

To require a different score for one routing example, set its **Example similarity threshold** from 0 to 1. Leave it blank to use the policy threshold. The highest eligible score wins.

In **Chat policy → Ensemble**, enable **Allow streamed judge replies** to accept `stream: true` for a single plain-text user message. Panel replies stay internal. Request `stream_options.include_usage` to receive a single usage total before `[DONE]` when every successful answer reports usage. Check each attempt separately for billing.

For buffered ensemble replies, **Show combined usage in buffered replies** adds successful panel reports to the judge’s report. It defaults to off. If the gateway cannot verify the sum, it omits `usage`. The setting does not change streaming or per-attempt charges.

In the platform catalog, open **API key accounts** for an OpenAI-compatible or Anthropic provider to configure a secondary key, check cooldown and review reported usage. [Provider accounts](../../llm-registry.md#manage-a-secondary-provider-api-key)

In the team’s **Model aliases** tab, open **Client setup** to copy commands for Claude Code or Codex. Use a Clever caller token granted to that alias. [CLI setup](../../llm-registry.md#connect-claude-code-or-codex)

If Codex sends namespaced tools, select **Responses through Chat** (`responses_bridge`). Third-party native Responses aliases reject these declarations.

Open **Explain routing** and paste the SDK response’s `x-clever-request-id` within 24 hours. A caller can view their own summary. In the authorized scope, operators with `llm.manage` can inspect the selected target and attempt timeline. [Request and attempt diagnostics](../../llm-registry.md#request-and-attempt-diagnostics) Caller explanations use a bounded view of the 8,192 most recently accessed entries per node. A first lookup for an older or another node’s request can return a null explanation while a background read runs; retry to retrieve it. During a database outage, only explanations already present on that node are available.

**401**, check caller expiry or revocation. For **403**, check the team, session permissions, model grant and enabled registrations. For **409**, reload the current version. For **429**, inspect the error code and honor `Retry-After` when present. For **502/504**, check provider setup and deadlines. For **503**, check the backing service or database. After SSE begins, an error or a stream ending before `[DONE]` means the response is incomplete. [API and lease details](../../llm-registry.md)

## Related technical references

- [Clever distribution](../../../distribution/README.md)
- [JVM release gate](../../jvm-ga.md)
- [JVM/AOT release candidate](../../release-candidate.md)
- [ContextForge compatibility scope](../../COMPATIBILITY.md)
