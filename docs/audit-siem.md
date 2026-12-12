# Send persisted audit events to a SIEM

Use [export_audit_siem.py](../scripts/export_audit_siem.py) for a one-shot transfer from one Clever deployment to one HTTPS JSON receiver. The operator selects a closed time window. The script runs outside the gateway on a POSIX host with Python 3.10+ and the standard library. It needs neither Redis nor database access. No exporter starts with Clever.

## Run a window

1. Review [which events exist](AUDIT_COVERAGE.md) and [security event settings](OPERATIONS.md#security-events). Credential failures and classified security decisions require `CLEVER_SECURITY_AUDIT_ENABLED=true`. Recording successful logins also requires `CLEVER_SECURITY_AUDIT_LOGIN_SUCCESS=true`. Neither switch can recover past events.
2. Use an operator-controlled environment with a trusted CA bundle. Set `CLEVER_SIEM_GATEWAY` to the HTTPS origin of Clever and `CLEVER_SIEM_WEBHOOK` to a different HTTPS origin with an optional receiver path. Omit URL credentials, query strings and fragments. Limit network egress to these destinations. Redirects are rejected.
3. Inject `CLEVER_SIEM_AUDIT_TOKEN` and `CLEVER_SIEM_WEBHOOK_TOKEN` as **distinct** environment secrets without the Bearer prefix. The gateway credential needs global `audit.export` on every page. A team role or `audit.read` alone is insufficient. Use a receiver credential limited to ingestion. Keep both out of command arguments, shell history and logs.
4. Choose a past interval in Unix milliseconds. Allow time for queued writes and clock skew. Both endpoints of the interval are inclusive. For a five-minute window ending one minute ago, run the following after injecting the credentials.

```sh
export CLEVER_SIEM_GATEWAY=https://gateway.example.org
export CLEVER_SIEM_WEBHOOK=https://collector.example.org/clever/events
end_ms=$(( ($(date +%s) - 60) * 1000 - 1 ))
python3 scripts/export_audit_siem.py \
  --from-ms "$((end_ms - 299999))" --to-ms "$end_ms"
```

The default adds `resource_type=security_event` to every request. Use `--include-audit` only for a destination authorized to receive all tenants' audit metadata. Filtering limits what is fetched or sent. It does not narrow the credential's global authority. The process reads sensitive source records in memory. Protect the host and restrict collector access and retention accordingly.

## Receiver contract

Accept one JSON object per POST. A 2xx status acknowledges the request. The body of the response is ignored. Deduplicate on `event_id` within the deployment. The `Idempotency-Key` header contains the same SHA-256 hex digest of the audit record ID. It remains stable on retry and replay and does not attest to the record contents.

| Persisted input | Destination and fields |
| --- | --- |
| Security credential rejection or login success | Webhook, `source=auth`, category `authentication` |
| Access denial | Webhook, `source=security`, category `authorization` |
| Login lockout, quota or budget denial | Webhook, `source=security`, category `rate_limit` |
| Management and data-plane events | With `--include-audit`, webhook, `source=audit`. Includes recorded successes and failures for create, read, update, delete, execute, access, export and import actions. Unknown resource types become `other`. |
| Audit export of the audit trail itself | Excluded and counted to avoid feeding earlier runs back into the receiver. Each page request still generates its normal gateway audit event. |
| Unrecorded decisions, pre-persistence losses, raw application logs, OTLP spans and LLM usage | No delivery through this integration. |

Every event carries `schema=clever.siem.v1`, `event_id`, `timestamp_ms`, `source`, `action`, `resource_type`, `success` and `requires_review`. Security events additionally carry allowlisted `operation`, `category` and `reason`. The projection excludes raw actor and team identifiers, correlation IDs, email, IP, headers, paths, free-form names, errors, context payloads and archive fingerprints. A credential rejection never asserts who submitted it. Use the authorized source system for investigations requiring identity.

## Delivery, replay and loss

- The script requests `GET /audit/export` with fixed `from` and `to` values, validates each complete `clever.audit.export.v1` page and continues with the previous timestamp and ID. It accepts strictly increasing timestamp/ID pairs and bounded ASCII record IDs. A malformed page, inconsistent cursor, unknown security decision or changed boundary stops the run before sending that page.
- The script posts in source order. It waits for each acknowledgement before sending the next event or reading the next page. A slow destination applies backpressure to this process only. There is no background queue, local spool or archive acknowledgement.
- `--page-size` defaults to 50 (1–100). Source responses are capped at 4 MiB before JSON parsing. Reduce the page size after `oversized_page`. `--max-pages` defaults to 100 (1–100000). A remaining cursor at the cap returns `page_limit`. Increase the cap or split the interval before replaying.
- `--timeout` defaults to 10 seconds per HTTPS attempt (1–60). `--retries` defaults to 2 additional attempts (0–5). Transport errors and HTTP 408, 429 or 5xx retry in place after 1, 2, 4, 8 and 16 seconds as applicable. Certificate verification failures, redirects and permission failures stop immediately. No later event overtakes a failed delivery.
- Exit zero and `outcome=success` mean every selected event in the returned pages received a 2xx. Monitor the JSON summary for `stage`, `outcome`, optional `http_status`, `pages`, `delivered`, `excluded_exports`, `retries` and `unconfirmed`. The last field covers the current validated page only, including any in-flight write. Unread pages and records lost before persistence are outside that count. A failed or exhausted run exits nonzero. SIGINT and SIGTERM stop work without draining or advancing a checkpoint. An abrupt crash may leave no summary.
- Keep the original window in the scheduling system. On failure, replay it before source retention expires. A lost acknowledgement can cause duplicates. A timestamp boundary cannot freeze concurrent writes. Overlap windows to pick up late commits and deduplicate at the receiver. A 2xx provides no proof of durable storage. Never use the report as an archive receipt or as authorization to delete source records.

Source queues can drop events during saturation, exhausted retries, shutdown or a crash. Monitor `clever_audit_security_dropped_total`, `clever_audit_data_plane_dropped_total` and `clever_audit_writes_failed_total`. Existing [retention and archive rules](OPERATIONS.md#durable-audit) apply independently.

## Open-source comparison

For [#370](https://github.com/funky-eyes/clever/issues/370), the four linked Context Forge modules have identical Git blobs at the [#354 baseline](https://github.com/IBM/mcp-context-forge/tree/1c082902352c6fd6c9ad8cfbf450eb8388749c0f) and the inspected main revision `0506b67be10a693376561fc5653eb9eb6e2c0277`. Clever was checked at `7c45f1e1701f1bcb0133efb07d673751f5730bdb`.

| Context Forge OSS | Clever scope |
| --- | --- |
| [Audit trail](https://github.com/IBM/mcp-context-forge/blob/0506b67be10a693376561fc5653eb9eb6e2c0277/mcpgateway/services/audit_trail_service.py) and [security logger](https://github.com/IBM/mcp-context-forge/blob/0506b67be10a693376561fc5653eb9eb6e2c0277/mcpgateway/services/security_logger.py) submit audit, auth and security events. The exporter filters on source, severity, event type and category. | Pull persisted rows through the existing global permission gate. No new runtime hooks, severity inference or per-tenant routing. |
| [SIEM service](https://github.com/IBM/mcp-context-forge/blob/0506b67be10a693376561fc5653eb9eb6e2c0277/mcpgateway/services/siem_export_service.py) supports Splunk HEC, Datadog, Elasticsearch, webhook and syslog destinations, JSON/CEF/LEEF formatting and recursive field redaction. | One HTTPS JSON webhook and a fixed allowlist. No native vendor formats, template renderer, arbitrary headers or fan-out. Existing Clever OTLP traces and Datadog LLM usage export are separate feeds. |
| The service supports a local bounded queue or Redis Streams, drop-oldest or producer blocking on the local queue, delayed retries for failed destinations and dead letters. Shutdown cancels worker and retry tasks. | Bound one page and one in-flight delivery. Stop on exhaustion and report undelivered work. Operators replay from retained records. |
| [Administration](https://github.com/IBM/mcp-context-forge/blob/0506b67be10a693376561fc5653eb9eb6e2c0277/mcpgateway/routers/siem.py) requires `admin.security_audit` for destination, test and health APIs. | Deployment configuration only. No new UI, endpoint, permission, database migration or JVM/Native code path. |

Run `python3 -B -m unittest discover -s scripts/tests -p 'test_export_audit_siem.py'` for the HTTPS receiver tests. [AuditExportSecurityHttpTest](../core/src/test/java/icu/funkye/clever/audit/AuditExportSecurityHttpTest.java) exercises the real HTTP source, session revocation and H2 persistence on GraalVM JDK 25. These tests use local fixtures. They do not establish acceptance by a production SIEM or a Native Image binary.
