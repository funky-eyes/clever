# Realtime and Fun-ASR traffic controls

This is the non-plugin traffic comparison for [#362](https://github.com/funky-eyes/clever/issues/362), alongside the [provider, wire and close-code matrix](llm-aisix-parity.md#realtime-and-fun-asr-websocket-contracts). It covers [Clever `26a6f90`](https://github.com/funky-eyes/clever/tree/26a6f90192e71b7e95e4ddb63f8d13accd2158af) after [#391](https://github.com/funky-eyes/clever/pull/391) and the [#354](https://github.com/funky-eyes/clever/issues/354) [AISIX OSS baseline `11bf123`](https://github.com/api7/aisix/tree/11bf123f094da132ba17c600839583dfdffa925d). The upstream comparison is source-based. The Clever tests use loopback providers and synthetic credentials.

## Where admission happens

| Boundary | AISIX OSS | Clever |
| --- | --- | --- |
| Realtime | [Before HTTP upgrade](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/realtime.rs#L718-L871), the gateway checks the requested model, key access and source IP. It rejects virtual routing, ensemble and semantic models. | [Realtime admission](../core/src/main/java/icu/funkye/clever/llm/LlmRealtime.java) requires a caller with inference access to a single team, an authorized alias, its source network and a primary OpenAI-compatible or Azure Realtime target. A blocked health state stops dispatch. A rejected model grant returns 403. The gateway opens one upstream socket before accepting the client upgrade. |
| Fun-ASR | [Each task](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/realtime/fun_asr.rs#L269-L372) authenticates again, resolves the model, checks access and source IP, selects a direct Alibaba target and checks its budget. | [Fun-ASR](../core/src/main/java/icu/funkye/clever/llm/LlmFunAsr.java) authenticates the connection, then checks the caller and granted primary Fun-ASR alias at each `run-task`. Each admitted task opens a new supplier socket. The downstream connection supports up to 128 distinct serial task IDs. |
| Upstream credentials | [Realtime](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/realtime.rs#L749-L765) and [Fun-ASR](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/realtime/fun_asr.rs#L330-L341) support configured client-header forwarding. The selected credential affects quota attribution. | The WebSocket adapters build the upstream handshake with the configured provider credential. Caller bearer values, cookies and browser credential subprotocols stay at the gateway. Realtime supports the explicit beta opt-in. This comparison establishes no arbitrary header-forwarding support. |

[Caller and route checks](../core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) apply to the current registration. Realtime rechecks before `response.create`, `session.update` and `input_audio_buffer.commit` and periodically during an active session. Fun-ASR checks again before dialing, on audio when the grant check has aged, and before `finish-task`. A revoked grant can close a session with 1008 before the next checked write. This does not recall sent frames or establish a cluster-wide revocation deadline.

## Quotas, budgets and settlement

AISIX uses [single-attempt reservation](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/quota.rs#L812-L861), including key, model and applicable provider checks. [Realtime](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/realtime.rs#L1052-L1102) accumulates token reports for the session and [commits the total](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/realtime.rs#L1583-L1589). [Fun-ASR](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/realtime/fun_asr.rs#L420-L425) commits zero tokens and records the [latest reported duration](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/realtime/fun_asr.rs#L525-L531).

Clever's default Realtime and Fun-ASR handlers share **32 connection slots per handler instance**. Exhaustion can return 429 before a model quota is evaluated. [Routed usage admission](../core/src/main/java/icu/funkye/clever/llm/LlmUsageAttempt.java) then checks one Realtime session or one Fun-ASR task at a time. The following distinctions matter when diagnosing a refusal.

| Condition | Realtime | Fun-ASR |
| --- | --- | --- |
| Concurrency quota exhausted while another connection slot is free | Upgrade rejected with 429 and `quota_exceeded`. The model concurrency test checks `x-ratelimit-scope: concurrency` and a fresh admission after settlement. | A second client can upgrade. Its task fails with `quota_exceeded` and closes with 1008. The active task can finish and settle its reported duration. |
| Provisional hold exceeds available team budget | Upgrade rejected with 429, `spend_exceeded`, a budget period and `retry-after`. | The task receives `task-failed` with `quota_exceeded` and closes with 1008. The error does not distinguish spend from quota. |
| Settlement | One record per admitted session. The [usage ledger](../core/src/main/java/icu/funkye/clever/llm/LlmRealtimeWire.java) deduplicates response and transcription reports. Replayed reports are counted once. | One record per admitted task. Request and concurrency controls apply. Token quotas are skipped. Clever keeps the highest cumulative duration observed for the task, including partial duration, and supports pricing by audio second. |

The [WebSocket application tests](../core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java) exercise the [JDBC admission path](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmUsageStore.java) with H2. The budget cases check that a refused operation opens no supplier socket and leaves no additional usage or spend. A second-task case tightens the same provider's budget after the first task settles. The [AISIX fixture](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/tests/e2e/src/cases/fun-asr-e2e.test.ts#L366-L379) instead selects a different over-budget provider key and expects `budget_exceeded`.

[Application wiring](../core/src/main/java/icu/funkye/clever/ApplicationRoutes.java) uses [asynchronous usage](../core/src/main/java/icu/funkye/clever/llm/LlmAsyncUsageStore.java) when the verified LLM snapshot and JDBC usage store are active. That path checks local [quota](../core/src/main/java/icu/funkye/clever/llm/LlmLocalQuotaAdmission.java) and [budget](../core/src/main/java/icu/funkye/clever/llm/LlmLocalBudgetAdmission.java) state and queues persistence. RPM is per instance. The H2 refusal tests do not prove atomic cross-replica admission, identical timing during outages or lossless settlement.

## Differences that affect deployment

- **Timeouts.** AISIX applies a [connection budget](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/realtime.rs#L457-L489) and resolves the [stream idle timeout](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/realtime.rs#L1148-L1155) from the model and deployment defaults. Clever uses the gateway upstream connect timeout plus a five-minute idle limit and a one-hour connection lifetime for both handlers. Fun-ASR also bounds the wait after `finish-task` by the idle limit. These limits are independent of HTTP per-target retry and timeout policy.
- **Upstream revision.** The [AISIX revision rechecked on December 12, 2026](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3) adds downstream TLS metadata to the two relay files. The cited admission logic, `quota.rs`, and the Realtime and Fun-ASR end-to-end test files retain the compared behavior. No AISIX runtime or commercial control plane was exercised.

## What the WebSocket guardrails inspect

At [AISIX OSS 3061a56](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3), a configured chain can inspect one Realtime text message at a time. The [adapter](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime.rs#L2012-L2042) supplies the entire serialized string as a synthetic user or assistant message and records monitor hits. The two directions have different ordering.

| Traffic | AISIX OSS | Clever |
| --- | --- | --- |
| Client Realtime text | [Scan before rewriting the model and sending](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime.rs#L1390-L1418). A block attempts an error event and close code 1011. | [Validate and screen the incoming event](../core/src/main/java/icu/funkye/clever/llm/LlmRealtime.java), then recheck authorization before dispatch. |
| Provider Realtime text | [Observe usage before scanning](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime.rs#L1459-L1504). A block attempts an error event and close code 1011 before the original text reaches the client. | [Record valid usage before checking delivery](../core/src/main/java/icu/funkye/clever/llm/LlmRealtime.java). An allowed event retains model projection and session-secret removal. |
| Fun-ASR commands and results | Scan the [start command](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime/fun_asr.rs#L349-L362) and [finish command](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime/fun_asr.rs#L487-L505). For [results](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime/fun_asr.rs#L535-L548), scan the transcript string when present. The [fallback](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime/fun_asr.rs#L434-L457) collects decoded JSON string values. | [Check the selected task and commands](../core/src/main/java/icu/funkye/clever/llm/LlmFunAsr.java). Inspect the result transcript when present. Otherwise join decoded string values with newlines. Retain valid reported duration even if policy prevents delivery. |

For [#445](https://github.com/funky-eyes/clever/issues/445), use [operator bindings](llm-registry.md#protocol-and-route-guardrail-bindings) to enable local WebSocket inspection. A Chat rule alone leaves both WebSocket routes unchanged. Set `CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS` on every serving replica and restart it after all replicas support the new settings. Remove these surface bindings before a downgrade.

```json
{
  "definitions": [{
    "id": "speech-review",
    "local": {"mode": "enforce", "rules": [
      {"direction": "both", "action": "block", "literal": "restricted phrase", "case_sensitive": false}
    ]}
  }],
  "bindings": [
    {"guardrail_id": "speech-review", "surface": "realtime", "scope": "team", "scope_id": "team-5"},
    {"guardrail_id": "speech-review", "surface": "fun_asr", "scope": "team", "scope_id": "team-5"}
  ]
}
```

Use `deployment`, `team`, `model`, `model_tag` or `caller` to select the authenticated caller and approved target. Priority, exclusions and duplicate suppression use the [existing resolver](../core/src/main/java/icu/funkye/clever/llm/LlmGuardrailBindings.java). A Realtime session resolves its bindings once at admission. Fun-ASR resolves them per task. These bindings accept local keyword and regular expression policies. Startup rejects semantic checks, `latest_turn` and `join_messages` for these surfaces. These rules never send frame content to an embedding or inspection service.

- Choose `input`, `output` or `both`. In `monitor`, a match or inspection error records a decision and delivery can continue. In `enforce`, a matching `block` or `redact` rule suppresses the entire message. Rewriting structured frames could change the command. After inspection, delivery requires the grant to remain valid.
- Each text message is inspected independently after reassembling its WebSocket fragments. Text split across independent application events can evade a rule. A prior event already delivered cannot be recalled. Binary audio and the sound represented by Base64 are outside text inspection. Realtime text rules can match the literal encoded characters in a JSON event.
- Realtime checks the serialized event and decoded JSON escapes, including one further layer for stringified tool arguments. The 1 MiB event limit applies before inspection. Fun-ASR checks decoded command and result values. Its inspection projection has a maximum depth of 48, 20,000 JSON nodes and 65,536 UTF-16 code units of selected text.
- A refusal attempts to return a sanitized `content_filtered` error. A failed enforcing inspection instead uses `guardrail_unavailable`. Realtime sends an `error` event and closes with 1011. Fun-ASR sends `task-failed` and closes with 1008 for a match or 1011 for unavailable inspection. Neither response includes the matched text or rule. The gateway retains valid reported tokens or audio duration in the interrupted session or task. A blocked `run-task` incurs no provider attempt. Both handlers settle local policy interruptions as `CLIENT_CLOSED` to avoid attributing a local refusal to the provider.

## Realtime text events

Both peers must send JSON events with valid Unicode in every string and field name. A message can be valid UTF-8 and still contain a JSON escape such as `\uD800` without its matching low surrogate. The [event parser](../core/src/main/java/icu/funkye/clever/llm/LlmRealtimeWire.java) checks the reassembled message. An unpaired surrogate closes the session with `1008` before the event reaches the other peer or contributes usage. Earlier valid usage remains billable. Paired escapes such as `\uD83D\uDE80` and literal text such as `"\\uD800"` are valid. This check does not inspect transcript content or audio.

## Realtime binary messages

By default, use JSON events with Base64 audio on `/v1/realtime`. A binary message in either direction closes the session with `1003`, including an empty message or one ending in an empty continuation. Oversized messages close with `1009`.

The pinned AISIX OSS relay forwards binary messages from the [client](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime.rs#L1418) and the [provider](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime.rs#L1499-L1504). Clever requires explicit operator approval for each target. **Enabling this option authorizes uninspected data in both directions for every caller already granted that target.** Keep it off where media or transcript inspection, redaction or model rewriting is required. Only enable it for trusted endpoints that treat these bytes as opaque media, never as commands, credentials or billing events. Chat guardrails do not inspect these messages.

Set `CLEVER_LLM_REALTIME_UNINSPECTED_BINARY_TARGETS` on each gateway before startup. Use the exact team ID, model ID and version, and provider ID and version from the active registration. For example, the following allows model `model-7` at version 3 with provider `provider-2` at version 0 in team `team-5`.

```properties
CLEVER_LLM_REALTIME_UNINSPECTED_BINARY_TARGETS=team-5/model-7@3/provider-2@0
```

- The [policy parser](../core/src/main/java/icu/funkye/clever/llm/LlmRealtimeBinaryPolicy.java) accepts up to 128 distinct comma-separated entries without spaces, up to 32,768 characters in total. IDs are case-sensitive and contain 1–64 ASCII letters, digits, underscores or hyphens. The platform team uses `@platform`. Versions are nonnegative decimal long values without leading zeroes. Missing or blank configuration disables forwarding. Wildcards, duplicate entries and malformed lists fail initialization without printing the value.
- A new model or provider version requires a new entry. Restart the gateways to apply changes. Caller headers, query parameters and session events cannot enable forwarding. The [session](../core/src/main/java/icu/funkye/clever/llm/LlmRealtime.java) checks the caller, grant, source network and provider binding before **each** binary write, including after waiting for a previous write. An observed denial closes with `1008`. A failed authorization lookup closes with `1011`. Snapshot visibility still applies, and a write already submitted cannot be recalled.
- Each reassembled binary message becomes one binary message with identical bytes. Fragment boundaries can change. Text and binary share a FIFO in each direction. Each message is limited to 1 MiB. The [client bridge](../core/src/main/java/icu/funkye/clever/server/WebSocketBridge.java) allows 16 waiting messages and 2 MiB of queued payload. The [provider connection](../core/src/main/java/icu/funkye/clever/llm/LlmRealtimeSocket.java) allows eight waiting messages and 1 MiB including the active delivery. Queue overflow closes with `1009`. Session timeouts and disconnect handling still apply.
- Only validated JSON usage events contribute tokens. Binary bytes do not provide usage, even if they encode JSON. The separate Fun-ASR endpoint still accepts client audio during an authorized task and rejects provider binary messages.

The [#470 loopback comparison](https://github.com/funky-eyes/clever/issues/470) uses synthetic credentials and two real WebSocket connections. Tests cover non-UTF-8 data, interleaved fragments, empty payloads, message order, size and queue limits, revocation and single settlement. Live provider and third-party SDK binary interoperability remain unverified.

## Reproduce

Run on GraalVM JDK 25. The [Realtime contract tests](../core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java) connect a real WebSocket client to a loopback gateway and provider. They check the exact 1 MiB boundary and the first byte over it in both directions. A ping and matching pong confirm that the gateway has received the first fragment. Text still flows in the opposite direction before revocation or disconnect discards the unfinished message. A separate rejection test verifies that previously reported usage survives closure. The [provider socket tests](../core/src/test/java/icu/funkye/clever/llm/LlmRealtimeSocketTest.java) exercise fragmented binary at 1 MiB and one byte above it.

Other application tests use a test client peer and real upstream WebSockets. [Transport tests](../core/src/test/java/icu/funkye/clever/server/Http1WebSocketUpgradeTest.java) cover browser authentication, unauthorized origins, fragmented and oversized messages. The [data-plane test](../core/src/test/java/icu/funkye/clever/llm/LlmDataPlaneJdbcIsolationTest.java) exercises real client and upstream sockets, revocation and the request-thread JDBC boundary.

```sh
mvn -B -ntp -pl core -am -Dskip.installnodenpm=true -Dskip.npm=true \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=LlmRealtimeContractTest,LlmRealtimeSocketTest,LlmRealtimeWireTest,LlmGuardrailBindingsTest,LlmProtocolGuardrailsTest,Http1WebSocketUpgradeTest,LlmDataPlaneJdbcIsolationTest test
```

Live OpenAI-compatible, Azure, Entra and DashScope behavior remains unverified. Use authorized disposable accounts and a defined spend limit for that separate qualification.
