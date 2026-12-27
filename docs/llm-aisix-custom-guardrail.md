# AISIX OSS custom guardrail extension inventory

This is a source comparison for [#443](https://github.com/funky-eyes/clever/issues/443) and [#452](https://github.com/funky-eyes/clever/issues/452), not a complete guardrail or LLM compatibility assessment. AISIX baseline: [`3061a56`](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3). Clever baseline: [`bcb2122`](https://github.com/funky-eyes/clever/tree/bcb21223252bb61894829b50373e66f6c217c8e1). The first table records the earlier source comparison. [Current operator service behavior](#operator-service-contract) follows it. The [HTTP hook experiment](#can-an-http-plugin-block-a-chat-request) uses a later Clever revision. AISIX and live screening services were not run. Commercial control-plane behavior is outside this comparison.

The pinned AISIX repository contains an in-gateway custom script guardrail even though it does not have a separate directory named `plugins`. Its [guardrail crate](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/Cargo.toml) includes the script engine unconditionally. Apache APISIX AI plugins are a separate project; this inventory makes no claim about that project's capabilities.

| Capability | AISIX OSS source contract | Clever source observation | Status and follow-up |
| --- | --- | --- | --- |
| Extension and hook shape | An operator supplies an ES module with `checkInput` and/or `checkOutput`. A missing hook is skipped. [Configuration](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs#L986-L1043) · [chain construction](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/build.rs#L618-L646) | [CleverPlugin](../core/src/main/java/icu/funkye/clever/plugins/CleverPlugin.java) declares Java hooks and supports runtime/external adapters. [HTTP pre/post contexts](../core/src/main/java/icu/funkye/clever/plugins/HttpPreRequestContext.java) carry request headers and [response headers/status](../core/src/main/java/icu/funkye/clever/plugins/HttpPostRequestContext.java), not LLM content. | **Confirmed interface difference.** The generic HTTP hook alone cannot inspect or rewrite an LLM body. Other extension paths have not been proven equivalent or absent. Track #452. |
| Verdict and rewrite | A script can allow, block or return replacement content per segment. If a call site cannot safely substitute a requested rewrite, AISIX blocks. [Configuration](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs#L986-L1014) · [implementation tests](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/custom.rs#L1768-L1825) | Clever's [external inspector](../core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) supports Presidio and OpenAI Moderation. [The later revision](https://github.com/funky-eyes/clever/blob/0e69612271892601b75b0b716b5159990ad9a4be/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) also supports Lakera Guard. Its [protocol guardrail comparison](GUARDRAIL_OSS_COMPARISON.md) describes supported scan and rewrite boundaries. | **Unverified equivalence.** Built-in providers and generic HTTP header hooks do not establish an operator-defined content hook with the same verdict and rewrite contract. Track #452. |
| External service and secrets | Scripts can call their own screening service and access configured secrets. The [upstream loopback fixture](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-custom-script-e2e.test.ts) covers allow/block, a secret reaching its service, and service failure. | Clever has a bounded [external inspector](../core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) with fixed backend contracts and an [external MCP plugin adapter](../core/src/main/java/icu/funkye/clever/plugins/ExternalMcpPlugin.java). | **Unverified equivalence.** Compare arbitrary service protocol mapping, credentials and egress policy rather than treating either existing mechanism as a custom guardrail. Track #452. |
| Embeddings and cryptographic helpers | Scripts can invoke an environment embedding model and use signing helpers. [Source contract](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs#L1007-L1014) · [embedding test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/custom.rs#L1866-L1920) | Clever has a separately configured [semantic guardrail](../core/src/main/java/icu/funkye/clever/llm/LlmSemanticGuardrail.java); this does not show that a custom extension can invoke it. | **Unverified.** Trace extension context, grants, signing and error behavior in #452. |
| Validation and execution bounds | Empty or uncompileable scripts are refused when building the guardrail; the config defines per-hook wall time and memory limits. [Build](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/build.rs#L618-L646) · [limits](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs#L1016-L1050) | Clever's external inspector has its own text, response, concurrency and timeout bounds; the generic plugin pipeline has a separate execution contract. | **Unverified.** Do not infer equivalent sandboxing or cancellation. Any implementation must define its trust, egress and resource boundaries for both JVM and Native Image. |
| Streaming and failure | AISIX exposes window/full-buffer controls and independent output fail-open behavior. [Configuration](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs#L1050-L1079) · [custom guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/custom.rs#L595-L731) | Clever's [HTTP post context](../core/src/main/java/icu/funkye/clever/plugins/HttpPostRequestContext.java) does not expose streamed body content. Other guardrails have their own buffering and failure rules. | **Confirmed generic-hook difference; end-to-end equivalence unverified.** Compare output framing, holdback, overflow and failures in #452. |

## Operator service contract

[Protocol bindings](llm-registry.md#external-review-for-text-protocols) support external blocking and monitoring on Messages, Responses, Gemini, text completions and rerank. A deployment selects the registration, caller or other documented scope. Streaming enforcement checks whole projections. The supported alias field is optional. Protocol bindings do not apply replacements to wire data. A Chat alias policy has a separate credential lifecycle and can request the bounded replacements described below.

The current implementation adds [an external Chat content hook](../core/src/main/java/icu/funkye/clever/llm/LlmScreeningClient.java) selected by `external_guardrails.backend=custom`. It runs in a separately deployed operator service. Generic Java HTTP plugins retain their existing metadata-only behavior. No ES module, dynamic class, or script engine is loaded into the gateway. See the historical HTTP plugin experiment below for the distinction.

Configure the [Chat policy](llm-registry.md#external-chat-screening-services) with an endpoint under your control. A minimal external inspector object for an alias is shown below. Use a dedicated key and replace the placeholders through the authenticated console or API.

```json
{
  "backend": "custom",
  "endpoint": "https://screen.example.org/v1/review",
  "direction": "both",
  "mode": "enforce",
  "action": "redact",
  "timeout_ms": 1000,
  "fail_open": false,
  "output_fail_open": false,
  "credential": "REPLACE_ME"
}
```

The gateway POSTs JSON with `Authorization: Bearer <service credential>`. By default, the request body contains only `direction` (`input` or `output`) and a positional array `segments`. For example, `{"direction":"input","segments":["Help with this","my email"]}`. Set `include_model` to true to add `model` with the alias that the caller addressed, including on output and cache reads. The target deployment or physical provider model is never substituted for that alias. This supports [model-dependent checks](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-custom-script-model-e2e.test.ts#L149-L258). Treat all segments as sensitive. They may contain system instructions, history, reasoning, tool names and decoded arguments. Select `input_messages=latest_turn` to limit input. The service receives neither the caller's headers nor the model provider credential. It can bind a dedicated key to a separate tenant policy.

Return one complete JSON object with HTTP 200 and one `application/json` content type.

| Service response | Effect with `mode=enforce` |
| --- | --- |
| `{"decision":"allow"}` | Continue without a change. |
| `{"decision":"block"}` | Stop the request or suppress delivery. Additional fields cannot erase a block. |
| `{"decision":"rewrite","segments":["Help with this","[EMAIL]"]}` | Replace the changed text only when `action=redact`. Retain the order and count of fields. Strings must be nonempty and valid UTF-8 within the inspection text bound. Return `allow` for an unchanged result. |
| Unknown decision, malformed JSON, timeout or service error | Apply the failure policy for this direction. An ambiguous rewrite blocks. |

**Order and delivery**

1. Local rules and any semantic policy run before external inspection. There is one external inspector per Chat alias. It can implement its own prioritized chain. Replacements pass through local and semantic checks again under the original deadline. Rewriting a tool or structured field is refused. A blocking policy refuses any proposed rewrite.
2. Input screening precedes cache and inference. Output screening covers replies from both paths. A cache hit does not bypass the current policy. The [gateway](../core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) rejoins streamed text fields before enforced checks. On replacement, the first nonempty fragment carries the replacement and the later original fragments are emptied. A blocked stream returns a terminal error instead of its held answer.
3. Monitor mode records the decision without changing or withholding content. Its progressive output cannot be recalled. Use enforce mode for pre-delivery protection. Overflow, local policy rejection, revocation and disallowed destinations never become authorized service failures. Keep both failure switches off unless release on remote failure is acceptable.

**Trust, execution and egress**

- The [inspector](../core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) checks the HTTPS target at dispatch. The [management API](../core/src/main/java/icu/funkye/clever/llm/LlmManagementApi.java) validates new targets and forbids transferring a stored credential to another endpoint. The HTTP client does not follow service redirects. Use an egress allowlist and deny arbitrary destinations at the network boundary. Only trusted team operators should be able to change the service.
- One bounded request per nonempty direction uses the remaining gateway deadline and the limits in [External Chat screening services](llm-registry.md#external-chat-screening-services). Authorization is checked on both sides of each HTTP call. A timeout or disconnect stops waiting and cancels the outbound exchange. It cannot undo work the remote endpoint already received.
- Keep all secondary credentials in the operator service. It may call a screening or embedding endpoint under a separately authorized identity, sign the request, or run a local model. The gateway does not delegate internal embedding grants, cloud identities, dynamic script execution or access to arbitrary secrets. Limit destinations, CPU, memory, request size, call count and total time at that service. Do not send a prompt back to the inspected Chat alias. Do not log bearer keys or text. A service may transform text intentionally, so its deployment and update process belong to the policy trust boundary.

**Evidence** — [policy tests](../core/src/test/java/icu/funkye/clever/llm/LlmScreeningServiceTest.java), [HTTP exchanges](../core/src/test/java/icu/funkye/clever/llm/LlmScreeningWireTest.java), [authenticated policy, JDBC, cache and SSE tests](../core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) and [console serialization](../console/src/main/frontend/tests/llm-guardrail-selection.test.mjs) use synthetic services. No live screening, embedding or cloud identity was exercised. This provides content verdicts and bounded rewrites through the service contract. An in-process script environment, configurable stream windows and direct access to a gateway embedding identity remain differences from AISIX.

## Historical comparison notes

The existing [guardrail comparison](GUARDRAIL_OSS_COMPARISON.md) and [LLM compatibility audit](llm-aisix-parity.md) describe additional bounded behavior. The full matrix, actual extension alternatives, protocol wiring and live integration acceptance remain open in #443 and #452.

## Can an HTTP plugin block a Chat request?

A `deny` or `rateLimit` decision from a generic Java HTTP hook did not block Chat in [Clever 0e69612](https://github.com/funky-eyes/clever/tree/0e69612271892601b75b0b716b5159990ad9a4be). [PluginPipeline](../core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java) skips disallowed decisions in `beforeHttp` and `afterHttp`. A malformed header result or an exception preserves the original request or response for that stage. Operators should use a content guardrail when a policy requires screening before dispatch.

A temporary variant of [LlmDatabaseOutageHttpTest](../core/src/test/java/icu/funkye/clever/llm/LlmDatabaseOutageHttpTest.java) kept storage available, enabled the plugin in the runtime snapshot and sent authenticated, non-streaming requests to `/v1/chat/completions`. PostgreSQL 16 and MySQL 8.4 each ran the following ten cases with a loopback model.

| Java hook behavior | Requests per database | Observed effect |
| --- | ---: | --- |
| Allow unchanged | 1 | The provider received the input marker. The client received the answer. |
| Return deny, rate limit, an array of headers or throw from the pre hook | 4 | All four reached the provider and returned HTTP 200. |
| Add an ordinary request header, then check it in the post hook | 1 | The client received the response marker only in this case. |
| Return deny, rate limit, an array of headers or throw from the post hook | 4 | All four answers reached the client with HTTP 200. |

Each database recorded ten pre calls, ten post calls, ten provider calls and ten settled attempts. Neither body marker appeared in the HTTP hook contexts. These hooks expose metadata, including headers. The marker check says nothing about credential redaction or the behavior of other plugin stages.

In the [AISIX custom script fixture](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-custom-script-e2e.test.ts#L231-L274), a blocked input yields HTTP 422 and zero model calls. The script can send text to its own service with a configured secret. The Java HTTP hooks above cannot enforce that contract. A replacement still needs a defined trust boundary for operator code, tenant-specific secrets and outbound destinations. Input checks before cache lookup, output checks before delivery, cancellation and streaming limits all need separate verification.
