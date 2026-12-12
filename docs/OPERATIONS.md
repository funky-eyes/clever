# Operations: metrics, tracing, audit and retention

This page is the operational entry point. It documents **available controls**, not a production SLO or a benchmark result.

## MCP startup warmup

The first `GET /health` starts one warmup per process. Concurrent health checks wait for the same run.
The default is 10,000 `tools/call` requests at a target of 1,000 requests per second. Clever sends the
requests to its configured TCP port on `127.0.0.1`. The real `/mcp` handler resolves a temporary,
in-memory Gateway and Tool that targets `/warm-up-mcp`. The mock returns a valid empty MCP result.
Both routes require the process-local warmup credential for this path. The registration and credential
are released when the run ends. The synthetic requests skip configured HTTP plugin hooks.

`/health` returns its usual HTTP 200 response after the attempts finish. Individual failures are counted
and the remaining attempts continue. Check the `MCP warmup finished` log for attempted and successful
counts, duration, and the first failure category. A roughly ten-second run is expected at the default
rate when the pod has enough CPU. Cold compilation, connection setup, and timeout drain can extend it.

Set `CLEVER_MCP_WARMUP_REQUESTS=0` for immediate health responses, or tune the workload with
`CLEVER_MCP_WARMUP_REQUESTS` and `CLEVER_MCP_WARMUP_QPS`. The TCP listener must be reachable at
`127.0.0.1`. When `CLEVER_ALLOWED_HOSTS` is set, include `127.0.0.1` for the self-requests.
When TCP TLS is enabled, the warmup clients pin the configured listener certificate.

Give a Kubernetes HTTP startup probe a timeout above the measured warmup duration. For example,
set its `httpGet.path` to `/health` and start with `timeoutSeconds: 30` for the default warmup.
Keep the readiness probe on `/health` so the pod joins the Service after the run. Use the listener's
actual scheme in both probes. JVM compilation is adaptive, so the request count establishes workload
volume. Use JFR compilation events to confirm which methods reached the optimizing compiler.

## Metrics and tracing

- Private-source `GET /metrics` exposes bounded Prometheus families for route-template HTTP traffic, MCP logical requests vs actual upstream attempts, A2A, Task/subscription operations, OAuth exchange, JDBC/Hikari, Netty and JVM/runtime state. It does not require `admin.overview`; each selected source IP is limited to one request per second per process. See [Gateway metrics](GATEWAY_METRICS.md) for X-Forwarded-For handling.
- Never use User/Gateway/Task/token IDs, target URLs, SQL text or bind values as metric labels. SQL metrics classify fixed operation families.
- Optional W3C Trace Context + bounded OTLP/HTTP JSON spans have no mandatory OpenTelemetry SDK dependency. Upstream exporter errors are best-effort and **must not** fail business requests.
- The exporter is disabled by default. Example:

```text
CLEVER_OTEL_ENABLED=true
CLEVER_OTEL_TRACES_ENDPOINT=http://otel-collector:4318/v1/traces
CLEVER_OTEL_SERVICE_NAME=clever
CLEVER_OTEL_TRACE_SAMPLE_RATIO=0.10
```

Review `CLEVER_OTEL_QUEUE_CAPACITY`, `CLEVER_OTEL_BATCH_SIZE`, `CLEVER_OTEL_MAX_REQUEST_BYTES` and exporter timeout before production use. Never put collector credentials in public logs or documentation.

### Asynchronous logs

Direct execution, including from IDEA or VS Code, sends business and access logs to standard
output and does not create log files. The distribution launcher selects file logging for both
`run` and `start`: business logs go to `$HOME/logs/clever/clever.log` and access logs to
`access.log` in the same directory. Set `CLEVER_LOG_HOME` in the environment or `conf/clever.env`
to change the directory. The launcher checks that the directory and active files can be opened
before starting; runtime disk failures can still prevent writes. In background mode, the launcher
retains standard-error diagnostics in the installation's `logs/clever.log`; this stream is not
rotated by Logback.
Each of the two application logs rolls at 100 MB, retaining its active file and nine numbered files
in `history/` (`clever.1.log` through `clever.9.log`, and `access.1.log` through `access.9.log`).
The size check uses Logback's default interval, so a file may temporarily exceed the threshold.
The console appender, or each file appender when launched by script, uses a bounded `AsyncAppender` queue of
8,192 events. No queue waits for space: a full queue can
drop events, including errors. Logback's queue uses an internal lock; asynchronous logging is not a
claim that the entire logging implementation is lock-free. Shutdown attempts to flush for up to
five seconds, but concurrent shutdown hooks, forced termination, or a blocked output can lose logs.

Access records are submitted to the async appender directly from the final local response write
callback. They contain protocol, a normalized HTTP method, the raw URI path, status, write outcome,
and elapsed time from the first decoded request headers. Query strings, headers and bodies are not
recorded; path segments can contain sensitive data and operators should protect the log files.
Paths are limited to 2,048 characters, with control characters replaced. `clever_access_log_admission_dropped_total` counts records rejected by the
timing bounds or logger failure. It does not count events dropped later
inside Logback's own full queue. Access logs are operational diagnostics and do not replace the
separately configured durable audit trail.

## Durable audit
- To forward persisted events to a security operations team, see [Send audit events to a SIEM](audit-siem.md). The standalone HTTPS exporter requires global `audit.export` and defaults to security events.

- For the audited event boundaries, selected Context Forge comparison, and loss accounting, see [audit coverage](AUDIT_COVERAGE.md).
- `GET /audit` and `GET /audit/{id}` require global `audit.read`; `GET /audit/export` uses global `audit.export`. Archive acknowledgement uses global `audit.archive.ack`. Team-narrowed permissions do not implicitly become global.
- `CLEVER_MANAGEMENT_AUDIT_READS_ENABLED=true` opts into one best-effort synchronous audit event per LLM management read and per authenticated A2A list/detail read, including authorized failures and denials. It defaults to false and does not enable read events on other management routes. A2A authentication failures happen before this audit boundary. LLM and A2A authorization and response contents are unchanged. Read volume can be high; provision audit storage and retention accordingly. A2A create/update/delete events include only an allowlisted projection of `enabled`, `visibility`, and `timeout_ms`; an update's `tracked_fields_changed` compares just those fields. A false value does not establish that other fields were unchanged. The before projection is the record observed before the version-fenced operation, and the after projection is the accepted write, not a transactional history of concurrent unversioned legacy writers. Failed or stale operations contain no change projection. Endpoint URLs, credentials, descriptions, tags, headers and request bodies are not included in the projection. As with existing audit records, resource identifiers and request paths are stored and should not contain secrets.
- Control-plane mutation audit retains its existing JDBC path. MCP data-plane audit is optional (`CLEVER_DATA_PLANE_AUDIT_ENABLED=true`, default off); direct A2A invocation audit remains enabled independently of that switch. Production MCP and direct A2A share a bounded in-memory queue; legacy A2A constructors share one separate process-wide queue with a JVM shutdown hook. Each queue defaults to 10,000 entries (`CLEVER_DATA_PLANE_AUDIT_QUEUE_CAPACITY`). Full queues drop new events. Failed writes retry up to 3 times (`CLEVER_DATA_PLANE_AUDIT_MAX_RETRIES`), with a 1,000 ms interval (`CLEVER_DATA_PLANE_AUDIT_RETRY_INTERVAL_MS`), then are discarded. Shutdown attempts a bounded drain; a crash can lose events not yet stored. Monitor `clever_audit_data_plane_dropped_total` and `clever_audit_writes_failed_total`.
- The [AuditRetentionService](../core/src/main/java/icu/funkye/clever/audit/AuditRetentionService.java) **exists** and can delete old records in bounded batches after startup; it is not an unimplemented TODO.

```text
CLEVER_AUDIT_RETENTION_DAYS=90
CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS=300
CLEVER_AUDIT_RETENTION_BATCH_SIZE=500
CLEVER_AUDIT_RETENTION_MAX_BATCHES=20
CLEVER_AUDIT_RETENTION_REQUIRED_ARCHIVE_DESTINATION=compliance-primary
```

Use the archive destination fence for compliance: only rows with a durable acknowledgement for **that exact destination** may be deleted. Other destinations' receipts and timestamp-only watermarks cannot justify deletion. Without a required destination, retention follows the explicitly configured bounded policy; review legal/operational requirements before enabling.

### Security events

[Context Forge OSS](https://github.com/IBM/mcp-context-forge/blob/1c082902352c6fd6c9ad8cfbf450eb8388749c0f/mcpgateway/config.py#L2504-L2518)
defaults security logging to off and offers failures-only, all-event, and high-severity modes.
Clever uses an opt-in failure stream with a separate switch for successful interactive logins.

Set `CLEVER_SECURITY_AUDIT_ENABLED=true` to record credential rejections from local login/session routes,
MCP POST ingress (legacy and snapshot), AppBridge, direct A2A ingress, and the LLM HTTP handler.
This includes OIDC credential rejections on those ingress paths. The LLM handler also records its
authorization denials and local quota or budget rejections. Add `CLEVER_SECURITY_AUDIT_LOGIN_SUCCESS=true`
to record successful local interactive logins. Both settings default to false. Filter the audit reader
using `resource_type=security_event` with the existing global audit permission.

Each covered denial emits at most one event per ingress request. The gateway classifies the local decision at its source. An ingress credential rejection or service failure can supersede a provisional decision.

| Ingress | Covered local decisions | Explicitly outside this coverage |
| --- | --- | --- |
| Direct A2A invoke / JSON-RPC | Missing `a2a.invoke`, Agent scope denial at lookup or before dispatch, credential rejection at dispatch snapshot reauthentication | Missing or disabled Agent, transport-only registration changes, OIDC provisioning transitions, upstream replies |
| MCP, including Virtual Servers | Coarse permissions, Virtual Server and root workload scope, exact catalog Tool/Resource/Prompt access, Direct Proxy selector permissions, Task ownership and current scope | List filtering, unknown or disabled registrations, ambiguous resolution, unsupported gRPC/A2A projection resolution and mixed snapshot changes |
| AppBridge | Resource/session capability, Tool and Virtual Server visibility/permission gates, workload Server scope, exact Tool and Resource access including the final UI linkage resolution | Ambiguous session lookup (missing, expired or mismatched binding), list filtering, unresolved targets without an observed permission decision |
| MCP and AppBridge | Enforcing built-in MCP pre-request and bound Tool rate limiters with an exhausted token bucket | Permissive and third-party plugin decisions, unavailable backends, upstream throttling and service capacity |
| Local login and password recovery | Confirmed active login lockout (`login_locked`, HTTP 401), password recovery quota rejection (`password_reset`, HTTP 429) | Ambiguous login races use the existing credential rejection category. Password recovery continues to return generic responses. |

Protocol decisions may produce JSON-RPC errors over HTTP 200, notification responses with HTTP 202,
and responses that hide whether a target exists. Their audit records omit `http_status`, subjects,
targets and request details. Direct A2A initial permission denials retain HTTP 403.
Successful local logins retain the verified internal user ID in `user_id` and return the generated
correlation UUID in `x-correlation-id`. Authenticated LLM denials retain the verified local token
owner ID, or `llm-caller:<internal caller ID>` for a registered OIDC caller. LLM events use the
server-generated `x-clever-request-id` returned with the response. Identifiers are limited to 128
ASCII letters, digits, dots, hyphens, underscores and colons. The audit reader supports filtering
these values with `user_id`. Credential rejections omit the subject, including after revocation.
Audit records omit names, email addresses, passwords, bearer material, raw claims, paths, headers and
request or response bodies. Invalid, expired and revoked credentials use the same rejection reason.
Routine successful token checks, malformed requests, application or storage errors, stale-configuration
conflicts, and unsupported or ambiguous policy decisions remain outside this stream. OIDC provisioning
transitions retain their existing handling.

Security events use a separate bounded queue and worker, independently of the MCP audit switch.
Each event class has its own `CLEVER_DATA_PLANE_AUDIT_QUEUE_CAPACITY` pending-record limit and one
in-flight write. A security flood cannot consume operation-queue capacity or block its worker.
The workers share the configured database pool and audit storage, so database saturation can still
affect both. There is no per-user aggregation or sampling. Full queues drop new events of their own
class. Monitor `clever_audit_security_dropped_total` separately from
`clever_audit_data_plane_dropped_total`. Retries preserve the event ID and audit writer problems never
change the request's authentication or authorization decision.

## Outbox and subscription health

Monitor `clever_notification_outbox_ready`, `clever_notification_outbox_oldest_ready_age_seconds` and `clever_notification_outbox_status_last_success_unixtime_seconds` together. Old `pending` rows may simply be poison rows in backoff; **stale samples must not drive architectural changes**.

Maintain the publication order `due-row probe → publish fence → outbox FOR UPDATE → journal/outbox mutations → COMMIT` to avoid upgrade-time lock inversions. Diagnose real pressure using [the evidence gate](NOTIFICATION_OUTBOX_PERFORMANCE.md), not a single scrape.

Notification retention and subscription lifetime use bounded monotonic scheduling; durable row timestamps remain epoch-based. Expired Task state is not deleted under an active poll lease. See [storage invariants](STORAGE.md).

## Operational evidence rules

A green static metadata job is not proof that HTTP/3 handshakes, JWT revocation, MySQL migrations or Native Image startup work. Inspect actual logs and run the same packaged artifact through the [JVM GA](jvm-ga.md) or [Native GA](release-candidate.md) runbook. Do not infer benchmark throughput or SLOs from unit tests.
