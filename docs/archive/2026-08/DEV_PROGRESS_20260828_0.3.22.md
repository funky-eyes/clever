# Clever 0.3.22-dev checkpoint - 2026-08-28

## Scope

This checkpoint generalizes the OAuth-only metrics introduced in 0.3.21 into a platform runtime metrics layer and turns the existing append-only audit table into a queryable, secret-hardened compliance surface with substantially broader mutation coverage.

## Platform runtime metrics

Added `PlatformRuntimeMetrics`, deliberately implemented without making the core runtime depend on Micrometer or an OpenTelemetry SDK.

Prometheus exposition now covers:

- HTTP requests by bounded method, registered route template and status class, with latency histograms;
- logical MCP requests by bounded MCP method/outcome, with latency histograms;
- actual upstream MCP HTTP attempts by bounded MCP method/status-class/outcome, with latency histograms;
- A2A outbound attempts by bounded A2A method/status-class/outcome, with latency histograms;
- task bind/get/update/cancel/poll operations and latency;
- subscription admission/rejection/completion/event/heartbeat counters and active-stream gauge;
- business virtual-thread executor submitted/completed/failed/rejected counters and active-work gauge;
- audit persistence success/failure counters;
- JVM heap/process/thread/CPU-visibility/uptime gauges.

The Router records the route template registered at startup, for example `/servers/{id}/mcp`, rather than a concrete runtime ID. MCP/A2A method labels are normalized through fixed allowlists and unknown methods collapse to `other`. User IDs, gateway IDs, task IDs, tokens, audiences and arbitrary target URLs are never metric labels.

Logical MCP requests and real upstream HTTP attempts are intentionally separate. A downstream 401 OAuth retry therefore increments one logical MCP request but two outbound attempts, exposing retry amplification rather than hiding it.

## Audit query and hardening

`AuditTrailStore` now supports `get` and bounded filtered `search` in addition to append. JDBC queries use prepared parameters and support:

- user ID;
- action;
- resource type/resource ID;
- success/failure;
- from/to epoch-millisecond bounds;
- bounded limit/offset;
- deterministic `timestamp DESC, id DESC` ordering.

Added RBAC-protected:

- `GET /audit`
- `GET /audit/{id}`

The read permission is `audit.read`. No ordinary built-in role receives it; the current default access path is the wildcard platform administrator.

`AuditTrailService` now recursively sanitizes context before persistence. Secret-like keys such as Authorization/cookie/password/client-secret/access-token/refresh-token/ID-token/subject-token/actor-token/code-verifier/API-key/credential and `*_token`, `*_secret`, `*_password` variants are redacted. Context depth, array length, text values and total serialized size are bounded.

`ManagementAuditSupport` intentionally never copies a management request body or full response into audit context. It only derives an ID/name/URI from path parameters and a small successful response projection. The one-time API-token `access_token` is therefore ignored even though token metadata and the secret are returned by the same creation response.

## Control-plane mutation audit coverage

Successful and failed authenticated mutations now record audit events for:

- Gateway create/update/delete/refresh;
- Virtual Server create/update/delete;
- Local Tool/Resource/Prompt create/update/delete;
- A2A Agent create/update/delete/invoke/jsonrpc;
- user create and role assignment;
- Team create/add-member/remove-member;
- API Token create/revoke, including failed token-chaining attempts after authentication;
- Root create/update/delete;
- OAuth Gateway catalog refresh;
- per-user Gateway OAuth authorization revoke;
- registered DCR OAuth client delete;
- existing configuration export/import audit events remain in place.

Unauthenticated traffic is not blindly persisted as a compliance mutation event by these wrappers; authenticated permission denials are recorded where the principal is known.

## OAuth registered-client bugfix

The `GET /oauth/registered-clients` implementation contained two identical append loops and therefore returned every durable DCR registration twice. It now projects the source list exactly once through `registeredClientsJson(...)`; a regression test asserts two source registrations produce two response entries.

## Tests/source checks added

Added or extended tests for:

- route-template metrics and bounded labels;
- MCP method normalization/outcomes;
- platform runtime metrics/histograms/JVM exposition;
- audit recursive secret redaction;
- audit query bounds;
- JDBC audit get/search/filter/order behavior;
- management audit safe projection, including API-token response secret exclusion;
- registered OAuth client list projection without duplication.

## Verification performed in this environment

The environment still has JDK 21 but no Maven executable and no complete dependency cache. Full reactor/JUnit execution cannot be claimed.

Performed instead:

- direct JDK 21 compilation of the audit core (`AuditAction`, `AuditRecord`, `AuditQuery`, `AuditTrailStore`, `AuditTrailService`, `ManagementAuditSupport`, `PlatformRuntimeMetrics`, routing/auth dependencies) against temporary Jackson/SLF4J type stubs: PASS, 0 errors;
- direct JDK 21 compilation of the eight modified management/OAuth API classes against project sources plus temporary dependency type stubs: PASS, 0 errors;
- direct JDK 21 compilation of `JdbcAuditTrailStore` was already performed during this pass: PASS, 0 errors;
- all Maven POMs remain XML-parseable;
- checkpoint archive is verified separately with `unzip -t` before publication.

Temporary compilation stubs live outside the project tree and are not included in the checkpoint.

## Still incomplete

- full Maven reactor/JUnit run;
- real MySQL migration/query/concurrency verification;
- storage pool/query latency metrics;
- Netty event-loop/channel-level gauges;
- audit retention/archival policy and periodic cleanup;
- login/authentication security-event audit strategy;
- OpenTelemetry tracing/export;
- full ContextForge metrics/audit field parity;
- native-image and HTTP/2/HTTP/3 interoperability release gates.
