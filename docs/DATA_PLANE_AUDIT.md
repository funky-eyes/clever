# MCP data-plane audit

Clever can write durable compliance audit records for authenticated MCP data-plane operations. The feature is opt-in because enabled mode performs a synchronous JDBC audit append for each audited MCP operation.

## Enable

```text
CLEVER_DATA_PLANE_AUDIT_ENABLED=true
```

The default is `false`. When disabled, the MCP audit decorator immediately delegates without building audit targets, hashing Resource URIs, or writing JDBC records.

Management-plane audit remains independent from this switch.

## Audited operations

The initial 0.3.36 slice covers MCP service operations that access or execute registered capabilities:

```text
tools/list
resources/list
prompts/list
tools/call
resources/read
prompts/get
tasks/get
tasks/update
tasks/cancel
```

For calls routed through `/servers/{id}/mcp`, the authoritative Virtual Server ID is included in audit context.

Protocol validation failures, `server/discover`, notifications, and long-lived `subscriptions/listen` lifecycle events are not part of this first slice. They can be added later without changing the record schema.

## Dual identity attribution

When an MCP request uses only a human credential, the record contains the existing user identity fields and Agent fields are null.

When an Agent credential is also present, Clever writes:

```text
agent_id     # authoritative Agent API-token JTI
agent_name   # authoritative Agent token name
```

The same values are injected by `AuditTrailService` into canonical `context_json` together with:

```json
{
  "agent_id": "...",
  "agent_name": "...",
  "identity_mode": "dual"
}
```

Caller-provided audit context cannot override these values.

The database columns are searchable projections. The canonical copy in `context_json` is intentional because `context_json` is already covered by Clever's existing archive-record SHA-256 fingerprint.

## Query by Agent

```text
GET /audit?agent_id=<agent-token-jti>
```

Audit JSON responses expose `agent_id` and `agent_name` for both search and individual record reads. Existing records created before 0.3.36 return null Agent fields.

## Archive compatibility

Clever intentionally does **not** change `clever.audit.record.fingerprint.v1` in 0.3.36.

Historical records therefore retain the same `content_sha256` after the schema migration. New dual-identity records remain integrity-protected because their authoritative Agent identity is stored in the already-hashed `context_json`.

If context exceeds the existing audit size limit and is replaced by a truncation summary, the authenticated `agent_id`, `agent_name`, and `identity_mode` fields are retained in that summary so Agent attribution remains part of the canonical fingerprint.

## Data minimization

The data-plane audit adapter does not copy MCP request or response payloads. In particular it does not persist:

- Tool `arguments`
- Task `inputResponses`
- `Authorization`
- `X-Clever-Agent-Authorization`
- access/refresh/subject tokens
- upstream response bodies
- raw Resource URIs
- exception messages that may contain upstream secrets

Resource URIs are represented by a SHA-256 fingerprint. Failure records persist only the Java exception type, not its message.

Tool and Prompt names are bounded identifiers. Task IDs are bounded local capability identifiers.

## Failure semantics

`AuditTrailService` retains Clever's existing best-effort behavior: an audit-store failure increments audit failure metrics and is logged, but it does not change the MCP business result.

Therefore `CLEVER_DATA_PLANE_AUDIT_ENABLED=true` means audit writes are attempted synchronously and durably, not that an audit database outage blocks MCP traffic. Environments that require strict fail-closed compliance semantics should add a dedicated strict mode rather than inferring it from this switch.
