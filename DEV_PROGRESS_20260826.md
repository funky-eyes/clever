# Clever development checkpoint - 2026-08-26

This is an interim source checkpoint, not a release claim.

Implemented in the current work tree beyond checkpoint 0.1:

- JDBC Gateway/Tool/Resource/Prompt registry and upstream MCP 2026-07-28 discovery/refresh/call path.
- HTTP/1.1, TLS ALPN HTTP/2, h2c, HTTP/3/QUIC, virtual-thread business execution, io_uring -> epoll -> NIO selection.
- Local session JWT vs JDBC-backed API JWT split (`token_use=session|api`) and token-chaining defense.
- JDBC USER/TEAM/ROLE/PERMISSION with ContextForge v1.0.7 built-in role matrix and team-scoped permissions.
- Local interactive login and API token issuance/revocation.
- User/team/member administration including bulk team member seeding for existing local users.
- ContextForge v1.0.7 `GET /v1/search` grouped + flattened response contract, caller-scoped filtering.
- ContextForge v1.0.7 `GET /v1/catalog`, local YAML mtime/size cache, no Redis, caller-visible registration state only.
- Gateway `auth_type` plus AES-GCM encrypted `oauth_config`; catalog `requires_oauth_config` is derived from visible registered Gateways.
- Runtime-only Roots with default-deny URI policy, allowed schemes/file prefixes, encoded-separator/double-encoding/traversal defenses, strict POST/PUT/PATCH payloads, and URI-targeted GET/PUT/PATCH/DELETE.
- Router final-segment wildcard and prefix-boundary hardening.

Validation available in this environment:

- Pure JDK identity/RBAC subset compiles with JDK 21.
- Root policy/router smoke passes (`ROOT_ROUTER_SMOKE_OK`).
- POM XML parses.
- Full Maven build cannot yet be executed because this container has no Maven executable or dependency cache/network access. Full javac scans therefore report missing external dependencies (Netty/Jackson/Hikari/SLF4J), not a successful full build.

Major compatibility work still pending includes OIDC/JWKS, full team/user wire parity, virtual Servers, A2A, Tasks/subscriptions, complete token update/scoping features, OAuth flows/DCR, imports/exports/OpenAPI, plugin/telemetry parity, and a real Maven/native-image integration run.
