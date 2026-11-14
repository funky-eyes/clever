# Post-0.2 session delta not present in recoverable source

The following work was discussed/reported after checkpoint 0.2, but the corresponding source files are not present in the current runtime. Treat these as reconstruction requirements, NOT as implemented code in this archive.

## MCP 2026-07-28 Tasks

- Implement `tasks/get`, `tasks/update`, `tasks/cancel`; do not implement removed `tasks/list`.
- Enforce `Mcp-Name == params.taskId` for task methods.
- Use opaque Clever task IDs rather than exposing upstream task IDs globally.
- Persist mapping: Clever task ID -> gateway + upstream task ID + creator subject.
- Bind task access to original authorization boundary: permission + visibility + team + owner.
- For tasks created through Virtual Server, also bind `server_id` and re-authorize `servers.use` plus Server scope on every get/update/cancel/notification.
- Respect task `createdAt + ttlMs` rather than recomputing TTL from proxy receipt time.
- Fail closed if upstream task ID changes unexpectedly.

## subscriptions/listen

- JDBC ordered notification journal for multi-replica fan-out, no Redis.
- SSE ACK, subscriptionId, heartbeat, graceful max-lifetime close.
- Filter list_changed/resource/task notifications by current authorization.
- Re-authenticate long-lived streams during polling so revoked API tokens/team membership terminate the stream.
- Encrypt task/resource journal payloads using Clever AES-GCM storage rather than persisting sensitive payload plaintext.
- Use database identity sequence as cursor, not timestamp+UUID.
- Task polling should use a per-task JDBC lease + status fingerprint so multiple subscribers/replicas do not multiply upstream polling.
- Virtual Server subscriptions must also be association-scoped.

## Virtual Servers

- Add ContextForge-compatible `GET/POST/PUT/DELETE /servers` control plane.
- `POST /servers` should return 201.
- Persist tags, visibility, owner_email, team_id, tool/resource/prompt associations.
- A Server must never be more public than an associated entity; association creation/update must fail closed when it would create an information-flow escalation.
- Implement `/servers/{id}/mcp` as a scoped MCP endpoint using Server associations plus normal entity authorization.
- Re-evaluate Server access on every request and periodically during long-lived subscriptions.

## Registry refresh correctness

- Replace delete-all/reinsert child refresh with stable-ID upsert.
- Delete only upstream entities that actually disappeared.
- Preserve Virtual Server association rows and child versions across Gateway refresh.

## MCP cache hint security

- Do not label authenticated list responses as `cacheScope: public`.
- Default cacheable results conservatively to private/zero or otherwise compute scope from the actual result authorization boundary.

## ContextForge v1.0.7 wire compatibility follow-up

- `POST /gateways` should match ContextForge default status 200 rather than 201.
- Main list endpoints should support ContextForge-style query surface:
  `include_inactive`, `team_id`, `visibility`, `limit`, `cursor`, `include_pagination`; tools also `gateway_id`.
- Paginated object field names should be `gateways|tools|resources|prompts` plus `nextCursor`.

## Database migration issue discovered

- Audit the task migration SQL in `CleverDatabase`: a duplicated `WHERE visibility='private'...` fragment was reported and should be fixed before adding further schema migrations.

## Protocol forwarding correction

- Preserve incoming `io.modelcontextprotocol/clientCapabilities` in `_meta` when forwarding upstream; only fill defaults when absent instead of overwriting with an empty object.

## Validation still required

- Real Maven reactor build against Netty 4.2 APIs.
- New unit/integration regressions for Tasks, subscriptions, Virtual Servers, scope revocation and cache hints.
- HTTP/1.1, HTTP/2 and HTTP/3 streaming response parity.
