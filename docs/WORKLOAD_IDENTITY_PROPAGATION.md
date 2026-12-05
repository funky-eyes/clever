# Workload identity propagation and MCP data-plane audit

Clever models an application, AI agent or service account as a first-class **Workload** identity. A delegated request therefore has two authoritative principals, not two competing user tokens:

```text
Authorization: Bearer <human credential>
Clever-Workload-Authorization: Bearer <workload credential>
```

The authenticated human retains resource ownership. Workload authorization can only narrow the request: effective permissions and team scope are the intersection of the human and Workload scopes, administrative bypass is removed, Virtual Server scope is enforced by the Workload identity, and durable Tasks retain their creator Workload binding.

## Identity propagation

The existing propagation controls remain authoritative:

```text
CLEVER_IDENTITY_PROPAGATION_MCP_META=true|false
CLEVER_IDENTITY_PROPAGATION_HEADERS=off|clever|forwarded|both
```

`io.clever/identity` MCP metadata and generated identity headers are rebuilt only from Clever's authenticated `Principal`; caller-provided identity metadata and reserved identity headers are removed before egress.

Generated Clever headers can include the authenticated user, Workload kind/name/id and effective team scope. `forwarded` compatibility mode continues to emit the user-facing `X-Forwarded-User-*` subset.

### Optional HMAC authentication

For deployments where an upstream MCP server must cryptographically verify the Clever assertion, configure:

```text
CLEVER_IDENTITY_PROPAGATION_SIGNING_SECRET=<at least 32 UTF-8 bytes>
CLEVER_IDENTITY_PROPAGATION_ALLOWED_HOSTS=mcp.internal.example,*.trusted.example
```

When a signing secret is configured, the host allowlist becomes an identity-disclosure boundary for both identity headers and `io.clever/identity` MCP metadata. An exact host matches only itself. `*.trusted.example` matches subdomains but not the bare `trusted.example` domain.

For an allowed target, Clever signs the exact generated identity header set and adds:

```text
X-Clever-Identity-Timestamp: <epoch-seconds>
X-Clever-Identity-Signature: v1=<base64url(HMAC-SHA256(...))>
```

The canonical payload is:

```text
clever-identity-v2
POST
<scheme>://<lowercase-host>:<effective-port><raw-path>[?<raw-query>]
<epoch-seconds>
<lowercase-header-name-1>:<value-1>
<lowercase-header-name-2>:<value-2>
...
```

Identity header entries are sorted by lowercase header name. The signature therefore binds the precise authoritative User + Workload envelope, target path/query and issue time. A downstream verifier should reconstruct this payload, compare the HMAC in constant time and reject timestamps outside a small deployment-specific replay/skew window.

If no signing secret is configured, existing identity-propagation behavior is preserved. Signing never forwards the human or Workload bearer credential.

## MCP data-plane audit

Enable best-effort asynchronous data-plane audit with:

```text
CLEVER_DATA_PLANE_AUDIT_ENABLED=true
```

The audit decorator runs after authentication and authorization have produced the effective User/Workload `Principal`. It records Tool, Resource, Prompt and Task operations with MCP method and optional Virtual Server ID. Existing `AuditTrailService` authoritative actor enrichment writes both `_actor.user` and `_actor.workload`, including whether the request is delegated.

The audit path deliberately does **not** persist MCP arguments, credentials, response bodies or arbitrary exception messages. Resource URIs are represented only by a SHA-256 fingerprint. Failure records contain only the bounded Java exception type.

The MCP switch is disabled by default. Direct A2A invocation audit remains enabled independently and uses the same queue. Each audit queue holds up to 10,000 queued events by default (`CLEVER_DATA_PLANE_AUDIT_QUEUE_CAPACITY`). Full queues drop new events. Failed writes retry up to 3 times (`CLEVER_DATA_PLANE_AUDIT_MAX_RETRIES`) at a 1,000 ms interval (`CLEVER_DATA_PLANE_AUDIT_RETRY_INTERVAL_MS`), then are discarded. Shutdown attempts a bounded drain; a crash can lose queued or in-flight events. Monitor `clever_audit_data_plane_dropped_total` and `clever_audit_writes_failed_total`; this does not provide lossless audit. Management audit keeps its existing behavior.
