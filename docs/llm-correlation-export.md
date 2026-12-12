# Export one LLM request timeline

[Issue #367](https://github.com/funky-eyes/clever/issues/367) covers correlation of LLM attempts and request outcomes. [The standalone exporter](../scripts/export_llm_correlation.py) reads one request from one team and writes one redacted JSON object to standard output. No background exporter starts with Clever. This profile has no webhook, database connection or automatic retries. It leaves existing metrics, traces and usage exporters unchanged.

## Operator procedure

Use a POSIX host with Python 3.12 and the gateway's trusted CA. Choose the team's UUID and the lowercase `x-clever-request-id` returned by Clever. Supply a current management bearer in a regular file owned by the invoking user with no group or other permissions, for example mode `0600`. The file contains the token alone, without the `Bearer` prefix. Keep the file outside the checkout and use an operator-authorized HTTPS origin.

```sh
python3.12 scripts/export_llm_correlation.py --enabled \
  --gateway https://gateway.example.org \
  --team bd87e96a-c61b-44ce-8b99-14d33283fca4 \
  --request-id b01d85b7-1c84-4a2d-a383-a9686ca4cc01 \
  --token-file /run/secrets/clever-operator
```

Omitting `--enabled` with these arguments sends no request. The client checks HTTPS certificates and hostnames, refuses redirects, ignores proxy settings, and uses the bearer only for two GETs to the supplied origin. There is no platform or caller mode. Manage access to local output and retention separately. Request IDs are sensitive correlation keys and must stay out of metric labels.

1. `/teams/{team}/llm/usage/attempts?request_id={id}` checks `llm.manage` for that exact team and returns up to nine ordered attempts.
2. `/teams/{team}/llm/usage/explain?request_id={id}` requires `llm.read` and independently checks `llm.manage` to reveal the operator timeline. A missing explanation or caller-only summary yields no export, including when permission changed between reads.

The [management API](../core/src/main/java/icu/funkye/clever/llm/LlmManagementApi.java) and [usage store](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmUsageStore.java) enforce the team scope. The responses echo the request ID and normally omit the team ID. Both paths use the same explicit team. The client rejects a mismatched scope or request ID when present. Both reads require HTTP 200 and `Cache-Control: no-store`.

## Event contract

The only top-level fields are `schema` (`clever.llm.correlation.v1`), `request_id`, `status`, `outcome`, `cache` and `attempts`. Each attempt contains only its one-based `attempt`, allowlisted operation and outcome, `streaming` flag and nullable `fallback` flag. Older rows can have a null operation. No caller, team, model, provider, account, alias, credential, prompt, response, failure text, token count or raw claim is copied into the event.

```json
{
  "schema": "clever.llm.correlation.v1",
  "request_id": "b01d85b7-1c84-4a2d-a383-a9686ca4cc01",
  "status": 200,
  "outcome": "success",
  "cache": "none",
  "attempts": [
    {"attempt": 1, "operation": "chat", "streaming": true, "fallback": false, "outcome": "upstream_error"},
    {"attempt": 2, "operation": "chat", "streaming": true, "fallback": true, "outcome": "success"}
  ]
}
```

The event comes entirely from the second operator view. Every overlapping row must match the first read in order, type and value apart from the explanation's additional failure reason. Only the second view can include a tenth row after an embedding probe. Neither read pins a transaction across the two requests. Changes to the overlapping rows, missing ordinals or inconsistent terminal evidence stop the export. Retry manually after settlement. A stable view is still subject to asynchronous write loss and the [24-hour diagnostic window](llm-registry.md). Later writes, omitted attempts and expiration cannot be reconstructed.

| Observation | Export |
| --- | --- |
| Completed inference with a successful final inference observation | `success` with the recorded HTTP status |
| Exact cache hit | `cache=exact` and no synthetic attempt |
| Semantic cache hit | `cache=semantic` with its successful embedding probe |
| HTTP 4xx or 5xx, including denial before dispatch | `error` with the recorded status and any admitted attempts |
| Stream opened | The matching stream attempt supplies `success`, `upstream_error`, `timeout`, `client_closed`, `shutdown` or `pending`. Until a stream row appears the outcome stays pending. |
| Output guard still pending, blocked or unavailable | `pending` or `error` even when the response head was HTTP 200 |
| Retained historical attempts without a routing explanation | Null status and `unknown` outcome and cache |

The client accepts at most 64 KiB per response, nine diagnostic rows and ten explanation rows. The two HTTPS reads share a 15-second deadline. A byte or row overflow discards the entire event and prints `{"result":"overflow","exported":0,"overflow":1}` to standard error. These counters are per invocation. Success reports `ok`, one export and zero overflow. A nonzero exit reports a bounded failure code without echoing server or parser messages. The profile has no queue. It cannot count events Clever never retained or guarantee delivery after stdout is written.

## OSS comparison and evidence

The [#354 baseline](https://github.com/funky-eyes/clever/issues/354) is AISIX OSS `11bf123f094da132ba17c600839583dfdffa925d`. The [access log](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-obs/src/access_log.rs#L1-L46) records one line per request when enabled and defers streamed results until completion or cancellation. [Attempt accounting](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/attempt.rs#L1-L45) distinguishes initial, retry and fallback calls. The [per-attempt test](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/tests/e2e/src/cases/per-attempt-telemetry-e2e.test.ts#L16-L29) correlates separate events by request ID. The [terminal marker test](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/tests/e2e/src/cases/final-attempt-marker-e2e.test.ts#L385-L407) covers fallback, final failure and a distinct cache-hit row. At the [rechecked AISIX revision](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3) both cited tests match the baseline. The access log gained downstream TLS metadata and attempt classification added error cases. This comparison is source-based.

Clever at `2bd11423859a696b58d00a6af94396db7f17487e` exposes a bounded read model. This pull profile keeps the order and fallback flags of retries. It does not infer a retry label, target identity or AISIX `is_final_attempt` marker from adjacent rows. There is no synthetic cache row, continuous access log, raw content capture, new external sink or identity attribution. A separate authorization and retention decision would be needed for those fields.

Run the HTTPS tests and existing gateway contracts from the repository root with GraalVM JDK 25.

```sh
python3.12 -B -m unittest -v scripts.tests.test_export_llm_correlation
mvn -pl core -am -Dskip.installnodenpm=true -Dskip.npm=true \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=LlmAttemptDiagnosticsTest,LlmChatPolicyHttpTest test
```

The Python tests use a local HTTPS fixture. The Java tests cover real loopback gateway and upstream requests, management permissions, H2, streaming fallback and guarded cache behavior. The tests do not establish interoperability with deployed providers or a live AISIX service.
