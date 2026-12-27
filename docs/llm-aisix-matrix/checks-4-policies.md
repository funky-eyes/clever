# Inspection, extensions, caching and routing

[All checks](checks.md) · [Review criteria](README.md)

## Inspection selectors and message boundaries

### G01

**Keyword rules** · Verified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Both support a literal keyword check on Chat text and can block delivery. Regex syntax, normalization, scanning locations, scope ordering and replacement semantics require separate comparison.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [keyword.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/keyword.rs) · [guardrail.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs) · [guardrail-keyword test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-keyword-e2e.test.ts) · [guardrail-keyword-message-locations test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-keyword-message-locations-e2e.test.ts)
- Clever JVM — [LlmChatGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) · [LlmGuardrailBindings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmGuardrailBindings.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1230)
- Controlled fixtures — [Unit LlmChatGuardrailsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailsTest.java) · [HTTP LlmChatPolicyHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatPolicyHttpTest.java)

### G02

**Built-in PII detectors** · Difference · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

AISIX has built-in PII kinds and capture-group customization. Clever offers literal and regex rules and a separate Presidio integration. Detector coverage and matching behavior need specific test inputs before migrating PII policies.

**0.4.0 review · Close gap.** Inventory required detectors or media hooks and add controlled positive, negative and unsupported-content cases before enabling those policies.

- AISIX OSS — [pii.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/pii.rs) · [guardrail.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs) · [guardrail-pii-capture-group test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-pii-capture-group-e2e.test.ts) · [guardrail-pii-grouped-card test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-pii-grouped-card-e2e.test.ts) · [guardrail-pii-redaction test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-pii-redaction-e2e.test.ts) · [guardrail-pii-mask-unsupported test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-pii-mask-unsupported-e2e.test.ts)
- Clever JVM — [LlmChatGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) · [LlmExternalChatInspector](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1230)
- Controlled fixtures — [Unit LlmChatGuardrailsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailsTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### G03

**Semantic guardrails** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Both expose semantic inspection. Verify the model, example normalization, score threshold, text projection, per-stage failures and score reporting. A routing classifier or semantic cache does not imply an active guardrail.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [semantic.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/semantic.rs) · [guardrail_embedder.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/guardrail_embedder.rs) · [guardrail-semantic test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-semantic-e2e.test.ts) · [guardrail-semantic-score test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-semantic-score-e2e.test.ts)
- Clever JVM — [LlmSemanticGuardrail](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticGuardrail.java) · [LlmSemanticProbe](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticProbe.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1240)
- Controlled fixtures — [HTTP LlmChatGuardrailEscapedSemanticHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailEscapedSemanticHttpTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### G04

**Window and role selection** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Compare all-history and latest-turn boundaries after assistant messages. Include tool results, instructions, empty text and literal matches crossing a newline. Confirm exactly which original fields a rewrite can change.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [guardrail.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs) · [chain.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/chain.rs) · [guardrail-input-messages-latest-turn test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-input-messages-latest-turn-e2e.test.ts) · [guardrail-keyword-message-locations test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-keyword-message-locations-e2e.test.ts)
- Clever JVM — [LlmChatGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1230)
- Controlled fixtures — [Unit LlmGuardrailInputWindowTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmGuardrailInputWindowTest.java) · [Unit LlmGuardrailRuleWindowTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmGuardrailRuleWindowTest.java)

### G05

**Escaped argument content** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Clever inspects tool argument views and has fragmented and escaped input tests. Compare encoded names, progressive decoding, argument size, tool call identifiers and rule decisions separately on each wire.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [held_content.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/held_content.rs) · [guardrail-scan-no-tool-call-ids test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-scan-no-tool-call-ids-e2e.test.ts) · [guardrail-window-chat-tool-call-cap test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-window-chat-tool-call-cap-e2e.test.ts)
- Clever JVM — [LlmChatGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) · [LlmProtocolGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProtocolGuardrails.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-chat-tool-inspection.md)
- Controlled fixtures — [Unit LlmChatGuardrailEscapedArgumentsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailEscapedArgumentsTest.java) · [Unit LlmChatGuardrailEscapedInspectionTextsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailEscapedInspectionTextsTest.java) · [HTTP LlmChatGuardrailToolArgumentsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailToolArgumentsHttpTest.java)

### G06

**Block or redact structured content** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

**[Later evidence](evidence.md)**

- [PR 552 · LakeraMask.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LakeraMask.java) Opt-in masking requires unambiguous attribution of the affected text fields. Invalid or overlapping spans and tool matches block release.
- [PR 552 · PresidioPipelineTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/PresidioPipelineTest.java) The optional two-service path verifies per-entity policy, authorization and bounded buffering before releasing revised output. Shared deadlines differ from per-call timeouts.

**Pinned comparison**

Clever blocks a matching structured answer when a text edit could invalidate its JSON. Compare multiple actions, unsupported replacements, partial masking and the exact error delivered to clients.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [chain.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/chain.rs) · [held_content.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/held_content.rs) · [guardrail-segment-parity test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-segment-parity-e2e.test.ts) · [guardrail-output test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-output-e2e.test.ts)
- Clever JVM — [LlmChatGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) · [LlmProtocolGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProtocolGuardrails.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1230)
- Controlled fixtures — [Unit LlmChatGuardrailEscapedOutputTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailEscapedOutputTest.java) · [Unit LlmChatGuardrailEscapedOutputSplitTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailEscapedOutputSplitTest.java) · [HTTP LlmChatPolicyHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatPolicyHttpTest.java)

### G07

**Monitor-only failures** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Compare latency, provider failure, allowed traffic, would-block decisions and diagnostic content while monitoring. A monitored hit does not show that enforcing the same rule will withhold the output.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [audit.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/audit.rs) · [chain.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/chain.rs) · [guardrail-monitor-mode test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-monitor-mode-e2e.test.ts) · [guardrail-monitor-provider-failure test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-monitor-provider-failure-e2e.test.ts) · [guardrail-monitor-full-output-scan test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-monitor-full-output-scan-e2e.test.ts) · [guardrail-monitor-telemetry test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-monitor-telemetry-e2e.test.ts)
- Clever JVM — [LlmChatGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) · [LlmProtocolGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProtocolGuardrails.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1230)
- Controlled fixtures — [Unit LlmChatGuardrailsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailsTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### G08

**Held stream limits** · Difference · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

**[Later evidence](evidence.md)**

- [PR 552 · PresidioPipelineTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/PresidioPipelineTest.java) The optional two-service path verifies per-entity policy, authorization and bounded buffering before releasing revised output. Shared deadlines differ from per-call timeouts.
- [PR 552 · LlmChatExtensionsHttpTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) Cached and streamed responses undergo renewed inspection. Cross-database tests use controlled HTTP endpoints, with no real Lakera account.

**Pinned comparison**

AISIX offers window-based handling on selected providers. Clever Chat enforcement holds up to 1 MiB and 4,096 normalized frames before release. Check the first content frame, withheld data, timeout and final marker.

**0.4.0 review · Retain design.** Enforcement must avoid releasing uninspected content. Document the holdback, size and latency tradeoff for streaming clients.

- AISIX OSS — [guardrail_stream.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/guardrail_stream.rs) · [held_content.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/held_content.rs) · [guardrail-window-stream-hold test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-window-stream-hold-e2e.test.ts) · [guardrail-buffer-cap-enforced-hit test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-buffer-cap-enforced-hit-e2e.test.ts) · [stream-output-raw-hold-cap test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/stream-output-raw-hold-cap-e2e.test.ts)
- Clever JVM — [LlmChatGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) · [OpenAiStreams](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiStreams.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1230)
- Controlled fixtures — [Unit LlmChatGuardrailEscapedStreamTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailEscapedStreamTest.java) · [HTTP LlmChatPolicyHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatPolicyHttpTest.java)

### G09

**Empty or textless payloads** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Test no eligible text, tool-only answers, empty deltas, binary content and a provider failure separately. Compare the recorded reason, actual dispatches, client status and billing outcome.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [guardrail_coverage.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/guardrail_coverage.rs) · [guardrail-textless-request test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-textless-request-e2e.test.ts) · [guardrail-textless-streamed-output test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-textless-streamed-output-e2e.test.ts) · [guardrail-bypass-reason test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-bypass-reason-e2e.test.ts)
- Clever JVM — [LlmProtocolGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProtocolGuardrails.java) · [LlmChatGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1288)
- Controlled fixtures — [Unit LlmProtocolGuardrailsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolGuardrailsTest.java) · [HTTP LlmChatPolicyHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatPolicyHttpTest.java)

### G10

**Messages and Responses bindings** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Clever binds these protocols explicitly and checks supplied history and deliverable text. Compare tool histories, reasoning fields, incremental output, monitor handling and the provider's inaccessible stored context.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [guardrail_coverage.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/guardrail_coverage.rs) · [messages-input-guardrail test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-input-guardrail-e2e.test.ts) · [messages-output-guardrail test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-output-guardrail-e2e.test.ts) · [messages-streaming-toolcall-guardrail test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-streaming-toolcall-guardrail-e2e.test.ts) · [responses-streaming-monitor-guardrail test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-streaming-monitor-guardrail-e2e.test.ts)
- Clever JVM — [LlmProtocolGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProtocolGuardrails.java) · [LlmGuardrailBindings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmGuardrailBindings.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1288)
- Controlled fixtures — [Unit LlmProtocolGuardrailsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolGuardrailsTest.java) · [Unit LlmGuardrailBindingsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmGuardrailBindingsTest.java) · [HTTP LlmChatPolicyHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatPolicyHttpTest.java)

### G11

**Legacy, Gemini and rerank surfaces** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Compare the separate normalized text projections and hook stages, including multiple alternatives and structured documents. A Chat binding alone does not enable all other protocols.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [guardrail_coverage.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/guardrail_coverage.rs) · [completions-output-guardrail test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/completions-output-guardrail-e2e.test.ts) · [guardrail-enforced-hits-llm-family test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-enforced-hits-llm-family-e2e.test.ts) · [guardrail-phase-applicability test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-phase-applicability-e2e.test.ts)
- Clever JVM — [LlmProtocolGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProtocolGuardrails.java) · [LlmGuardrailBindings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmGuardrailBindings.java) · [OpenAiRerank](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiRerank.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1288)
- Controlled fixtures — [Unit LlmProtocolGuardrailsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolGuardrailsTest.java) · [HTTP OpenAiRerankContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java) · [HTTP GeminiGenerateHttpContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/GeminiGenerateHttpContractTest.java)

### G12

**Asynchronous resources and media** · Difference · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

AISIX tracks guardrail applicability for file operations and audio transcripts. Clever's named LLM text bindings do not expose equivalent separate files or transcription surfaces at this revision. Inventory retained media separately.

**0.4.0 review · Close gap.** Inventory required detectors or media hooks and add controlled positive, negative and unsupported-content cases before enabling those policies.

- AISIX OSS — [guardrail_coverage.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/guardrail_coverage.rs) · [files-guardrail-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/files-guardrail-scope-e2e.test.ts) · [audio-unscannable-transcript test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-unscannable-transcript-e2e.test.ts) · [guardrail-phase-applicability test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-phase-applicability-e2e.test.ts)
- Clever JVM — [LlmGuardrailBindings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmGuardrailBindings.java) · [LlmProtocolGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProtocolGuardrails.java) · [OpenAiAudioUpload](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiAudioUpload.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1288)
- Controlled fixtures — [Unit LlmGuardrailBindingsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmGuardrailBindingsTest.java) · [Unit OpenAiAudioUploadTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiAudioUploadTest.java)

### G13

**Passthrough text and SSE** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Verify strict JSON or plain text, split SSE deltas, invalid UTF-8 and unsupported payloads. Clever's matching enforcing rewrite becomes a block on a wire-preserving surface. Header, query and binary policy remain separate.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [passthrough_route.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/passthrough_route.rs) · [passthrough-guardrail test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-guardrail-e2e.test.ts) · [passthrough-scan-coverage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-scan-coverage-e2e.test.ts) · [passthrough-chat-media-guardrail test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-chat-media-guardrail-e2e.test.ts) · [passthrough-responses-media-guardrail test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-responses-media-guardrail-e2e.test.ts)
- Clever JVM — [LlmPassthrough](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPassthrough.java) · [LlmProtocolGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProtocolGuardrails.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1288)
- Controlled fixtures — [HTTP LlmPassthroughHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmPassthroughHttpTest.java) · [Unit LlmProtocolGuardrailsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolGuardrailsTest.java)

### G14

**Bindings during configuration change** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

**[Later evidence](evidence.md)**

- [PR 552 · LlmChatExtensionsHttpTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) Cached and streamed responses undergo renewed inspection. Cross-database tests use controlled HTTP endpoints, with no real Lakera account.

**Pinned comparison**

Compare disabled rules, unbound definitions, changing exclusions, reconfiguration during streams and refresh on multiple replicas. Verify which rule definitions were applied before interpreting a policy metric.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [index.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/index.rs) · [chain.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/chain.rs) · [guardrail-applied-set test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-applied-set-e2e.test.ts) · [guardrail-disabled-bypass test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-disabled-bypass-e2e.test.ts) · [guardrail-index-invalidation test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-index-invalidation-e2e.test.ts) · [guardrail-unattached-notice test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-unattached-notice-e2e.test.ts)
- Clever JVM — [LlmGuardrailBindings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmGuardrailBindings.java) · [JdbcLlmRouteSnapshot](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmRouteSnapshot.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1240)
- Controlled fixtures — [Unit LlmGuardrailBindingsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmGuardrailBindingsTest.java) · [Unit JdbcLlmRouteSnapshotTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/persistence/jdbc/JdbcLlmRouteSnapshotTest.java) · [HTTP LlmChatPolicyHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatPolicyHttpTest.java)

## External inspectors and extension hooks

### X01

**Bedrock ApplyGuardrail** · Difference · P1 · [#467](https://github.com/funky-eyes/clever/issues/467)

**[Later evidence](evidence.md)**

- [PR 552 · LlmScreeningService.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LlmScreeningService.java) Named inspectors add bounded service-specific configuration and credential binding for Chat. This does not enable matching selectors elsewhere.
- [PR 552 · LlmScreeningClient.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LlmScreeningClient.java) Bedrock accepts static signing inputs or a bearer. Azure Shield and Text Moderation limit the inspected chunks and evaluate decisions separately. Live service behavior remains unverified.
- [PR 552 · LlmScreeningWireTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmScreeningWireTest.java) Synthetic requests exercise all dedicated selectors, masking, interruption, explicit block decisions and the separately deployed extension protocol.
- [PR 552 · llm-aisix-external-guardrails.md](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/docs/llm-aisix-external-guardrails.md) Distinguish signed and bearer credentials, selected fields, timeouts, handling of ambiguous masks and the remaining real service acceptance work.

**Pinned comparison**

AISIX exposes a Bedrock guardrail ID, version and region, including replacement and failure handling. Clever's Bedrock inference adapter does not add that dedicated inspector. A generic external hook needs independent policy and response tests.

**0.4.0 review · Close gap.** Exercise ApplyGuardrail ID, version and region on a controlled service. Test pass, block, replacement, malformed success and timeout independently.

- AISIX OSS — [bedrock.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/bedrock.rs) · [bedrock-anonymize-mask test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/bedrock-anonymize-mask-e2e.test.ts) · [bedrock-guardrail-failure-tag test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/bedrock-guardrail-failure-tag-e2e.test.ts)
- Clever JVM — [LlmExternalChatInspector](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) · [BedrockLlm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/BedrockLlm.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-external-guardrails.md)
- Controlled fixtures — [Unit LlmExternalChatInspectorTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExternalChatInspectorTest.java) · [HTTP BedrockLlmTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/BedrockLlmTest.java)

### X02

**Azure Prompt Shield** · Difference · P1 · [#467](https://github.com/funky-eyes/clever/issues/467)

**[Later evidence](evidence.md)**

- [PR 552 · LlmScreeningService.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LlmScreeningService.java) Named inspectors add bounded service-specific configuration and credential binding for Chat. This does not enable matching selectors elsewhere.
- [PR 552 · LlmScreeningClient.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LlmScreeningClient.java) Bedrock accepts static signing inputs or a bearer. Azure Shield and Text Moderation limit the inspected chunks and evaluate decisions separately. Live service behavior remains unverified.
- [PR 552 · LlmScreeningWireTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmScreeningWireTest.java) Synthetic requests exercise all dedicated selectors, masking, interruption, explicit block decisions and the separately deployed extension protocol.
- [PR 552 · llm-aisix-external-guardrails.md](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/docs/llm-aisix-external-guardrails.md) Distinguish signed and bearer credentials, selected fields, timeouts, handling of ambiguous masks and the remaining real service acceptance work.

**Pinned comparison**

AISIX supports a subscription-key shieldPrompt operation. Clever's Azure inference provider has no matching Prompt Shield selector here. Check prompt and document coverage, chunking, failures and output policy before substituting a service.

**0.4.0 review · Close gap.** Verify prompt and document chunking, shieldPrompt authentication and a denial within a later chunk before exposing the inspected text.

- AISIX OSS — [prompt_shield.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/prompt_shield.rs) · [build.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/build.rs) · [guardrail.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs)
- Clever JVM — [LlmExternalChatInspector](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) · [AzureOpenAi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AzureOpenAi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-external-guardrails.md)
- Controlled fixtures — [Unit LlmExternalChatInspectorTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExternalChatInspectorTest.java) · [HTTP AzureOpenAiTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiTest.java)

### X03

**Azure Text Moderation** · Difference · P1 · [#467](https://github.com/funky-eyes/clever/issues/467)

**[Later evidence](evidence.md)**

- [PR 552 · LlmScreeningService.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LlmScreeningService.java) Named inspectors add bounded service-specific configuration and credential binding for Chat. This does not enable matching selectors elsewhere.
- [PR 552 · LlmScreeningClient.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LlmScreeningClient.java) Bedrock accepts static signing inputs or a bearer. Azure Shield and Text Moderation limit the inspected chunks and evaluate decisions separately. Live service behavior remains unverified.
- [PR 552 · LlmScreeningWireTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmScreeningWireTest.java) Synthetic requests exercise all dedicated selectors, masking, interruption, explicit block decisions and the separately deployed extension protocol.
- [PR 552 · llm-aisix-external-guardrails.md](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/docs/llm-aisix-external-guardrails.md) Distinguish signed and bearer credentials, selected fields, timeouts, handling of ambiguous masks and the remaining real service acceptance work.

**Pinned comparison**

AISIX has a separate Azure analyze operation, category severities and blocklist handling. The pinned Clever inspector choices do not contain this selector. Validate the actual service verdict and per-direction behavior separately.

**0.4.0 review · Close gap.** Specify moderation severity and blocklist handling for each direction. Reject incomplete or ambiguous service results according to the configured failure policy.

- AISIX OSS — [text_moderation.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/text_moderation.rs) · [build.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/build.rs) · [guardrail.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs)
- Clever JVM — [LlmExternalChatInspector](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-external-guardrails.md)
- Controlled fixtures — [Unit LlmExternalChatInspectorTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExternalChatInspectorTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### X04

**Aliyun Text Moderation Plus** · Difference · P1 · [#467](https://github.com/funky-eyes/clever/issues/467)

**[Later evidence](evidence.md)**

- [PR 552 · LlmScreeningService.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LlmScreeningService.java) Named inspectors add bounded service-specific configuration and credential binding for Chat. This does not enable matching selectors elsewhere.
- [PR 552 · AliyunInspection.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/AliyunInspection.java) TextModerationPlus and MultiModalGuard share bounded request handling. Output segments requiring ambiguous redaction are blocked.
- [PR 552 · LlmScreeningWireTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmScreeningWireTest.java) Synthetic requests exercise all dedicated selectors, masking, interruption, explicit block decisions and the separately deployed extension protocol.
- [PR 552 · llm-aisix-external-guardrails.md](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/docs/llm-aisix-external-guardrails.md) Distinguish signed and bearer credentials, selected fields, timeouts, handling of ambiguous masks and the remaining real service acceptance work.

**Pinned comparison**

AISIX submits signed moderation requests with a risk threshold and independent failure controls. Clever's Aliyun SLS exporter handles usage delivery. It provides no Aliyun content decision.

**0.4.0 review · Close gap.** Check the signed Text Moderation Plus request and risk mapping. Validate the error and timeout policy without sending any real caller content.

- AISIX OSS — [aliyun.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/aliyun.rs) · [guardrail-aliyun test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-aliyun-e2e.test.ts) · [guardrail-aliyun-body-code test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-aliyun-body-code-e2e.test.ts) · [guardrail-aliyun-request-id test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-aliyun-request-id-e2e.test.ts)
- Clever JVM — [LlmExternalChatInspector](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) · [LlmSlsUsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSlsUsageExporter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-external-guardrails.md)
- Controlled fixtures — [Unit LlmExternalChatInspectorTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExternalChatInspectorTest.java) · [Unit LlmSlsUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSlsUsageExporterTest.java)

### X05

**Aliyun AI Guardrail** · Difference · P1 · [#467](https://github.com/funky-eyes/clever/issues/467)

**[Later evidence](evidence.md)**

- [PR 552 · LlmScreeningService.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LlmScreeningService.java) Named inspectors add bounded service-specific configuration and credential binding for Chat. This does not enable matching selectors elsewhere.
- [PR 552 · AliyunInspection.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/AliyunInspection.java) TextModerationPlus and MultiModalGuard share bounded request handling. Output segments requiring ambiguous redaction are blocked.
- [PR 552 · LlmScreeningWireTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmScreeningWireTest.java) Synthetic requests exercise all dedicated selectors, masking, interruption, explicit block decisions and the separately deployed extension protocol.
- [PR 552 · llm-aisix-external-guardrails.md](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/docs/llm-aisix-external-guardrails.md) Distinguish signed and bearer credentials, selected fields, timeouts, handling of ambiguous masks and the remaining real service acceptance work.

**Pinned comparison**

AISIX maps MultiModalGuard suggestions to a block or replacement and supports selected service levels. Clever has no dedicated MultiModalGuard selector in this snapshot. Check desensitization and output handling before enabling an alternative.

**0.4.0 review · Close gap.** Check the MultiModalGuard service level, block and replacement responses. Confirm protected fields stay local when the inspection mode excludes them.

- AISIX OSS — [aliyun_ai_guardrail.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/aliyun_ai_guardrail.rs) · [guardrail-aliyun-ai-guardrail test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-aliyun-ai-guardrail-e2e.test.ts)
- Clever JVM — [LlmExternalChatInspector](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-external-guardrails.md)
- Controlled fixtures — [Unit LlmExternalChatInspectorTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExternalChatInspectorTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### X06

**Service failure and response size** · Unverified · P1 · [#467](https://github.com/funky-eyes/clever/issues/467)

**[Later evidence](evidence.md)**

- [PR 552 · LlmScreeningService.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LlmScreeningService.java) Named inspectors add bounded service-specific configuration and credential binding for Chat. This does not enable matching selectors elsewhere.
- [PR 552 · LlmScreeningClient.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LlmScreeningClient.java) Bedrock accepts static signing inputs or a bearer. Azure Shield and Text Moderation limit the inspected chunks and evaluate decisions separately. Live service behavior remains unverified.
- [PR 552 · LakeraMask.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LakeraMask.java) Opt-in masking requires unambiguous attribution of the affected text fields. Invalid or overlapping spans and tool matches block release.
- [PR 552 · LlmScreeningWireTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmScreeningWireTest.java) Synthetic requests exercise all dedicated selectors, masking, interruption, explicit block decisions and the separately deployed extension protocol.
- [PR 552 · PresidioPipelineTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/PresidioPipelineTest.java) The optional two-service path verifies per-entity policy, authorization and bounded buffering before releasing revised output. Shared deadlines differ from per-call timeouts.
- [PR 552 · llm-aisix-external-guardrails.md](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/docs/llm-aisix-external-guardrails.md) Distinguish signed and bearer credentials, selected fields, timeouts, handling of ambiguous masks and the remaining real service acceptance work.

**Pinned comparison**

Check each configured inspector's authentication, chunk size, cumulative deadline, application errors returned with HTTP success, missing or duplicate response fields and fail-open or fail-closed policy independently.

**0.4.0 review · Environment check.** Exercise a controlled contract first. Real service compatibility remains open until the named account and deployment are authorized and tested.

- AISIX OSS — [call_error.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/call_error.rs) · [too_large.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/too_large.rs) · [chunk.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/chunk.rs) · [guardrail-call-failure-cause test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-call-failure-cause-e2e.test.ts) · [guardrail-monitor-provider-failure test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-monitor-provider-failure-e2e.test.ts)
- Clever JVM — [LlmExternalChatInspector](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) · [LlmChatGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-external-guardrails.md)
- Controlled fixtures — [Unit LlmExternalChatInspectorTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExternalChatInspectorTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### X07

**Extension lifecycle and verdicts** · Difference · P1 · [#452](https://github.com/funky-eyes/clever/issues/452)

**[Later evidence](evidence.md)**

- [PR 552 · LlmScreeningWireTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmScreeningWireTest.java) Synthetic requests exercise all dedicated selectors, masking, interruption, explicit block decisions and the separately deployed extension protocol.
- [PR 552 · llm-aisix-custom-guardrail.md](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/docs/llm-aisix-custom-guardrail.md) The custom service receives selected segments. Its authorized HTTP execution does not supply an embedded ES-module runtime or the AISIX helper APIs.
- [PR 552 · llm-registry.md](https://github.com/funky-eyes/clever/blob/68ce68ec5c1459ee7b522db32e6b22609aa2f45a/docs/llm-registry.md) The merged guide lists the text surfaces and rule limits for external review, including the separation between deployment configuration and encrypted alias credentials.

**Pinned comparison**

AISIX loads an ES module with optional input and output hooks and segment-level decisions. Clever has HTTP plugin snapshots and named inspectors. There is no matching embedded ES-module lifecycle at this revision.

**0.4.0 review · Close gap.** Define the supported extension contract, inputs and failure behavior before migrating a script. A general HTTP plugin cannot substitute for untested hook stages.

- AISIX OSS — [custom.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/custom.rs) · [build.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/build.rs) · [guardrail-custom-script test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-custom-script-e2e.test.ts) · [guardrail-custom-verdict-diagnostics test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-custom-verdict-diagnostics-e2e.test.ts)
- Clever JVM — [LlmHttpPluginSnapshot](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHttpPluginSnapshot.java) · [LlmExternalChatInspector](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-custom-guardrail.md)
- Controlled fixtures — [Unit LlmHttpPluginSnapshotTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHttpPluginSnapshotTest.java) · [DB LlmHttpPluginCrossDatabaseTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHttpPluginCrossDatabaseTest.java)

### X08

**Execution limits and model helpers** · Difference · P1 · [#452](https://github.com/funky-eyes/clever/issues/452)

**[Later evidence](evidence.md)**

- [PR 552 · LlmScreeningWireTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmScreeningWireTest.java) Synthetic requests exercise all dedicated selectors, masking, interruption, explicit block decisions and the separately deployed extension protocol.
- [PR 552 · llm-aisix-custom-guardrail.md](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/docs/llm-aisix-custom-guardrail.md) The custom service receives selected segments. Its authorized HTTP execution does not supply an embedded ES-module runtime or the AISIX helper APIs.

**Pinned comparison**

The AISIX script runtime provides bounded execution and model helpers. Clever's separate HTTP hook and authorized semantic probe expose different data and failure contracts. Rebuild any custom model dependency explicitly.

**0.4.0 review · Close gap.** Define the supported extension contract, inputs and failure behavior before migrating a script. A general HTTP plugin cannot substitute for untested hook stages.

- AISIX OSS — [custom.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/custom.rs) · [guardrail-custom-script-model test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-custom-script-model-e2e.test.ts) · [guardrail-custom-streamed-output test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-custom-streamed-output-e2e.test.ts)
- Clever JVM — [LlmHttpPluginSnapshot](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHttpPluginSnapshot.java) · [LlmSemanticProbe](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticProbe.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-custom-guardrail.md)
- Controlled fixtures — [DB LlmHttpPluginCrossDatabaseTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHttpPluginCrossDatabaseTest.java) · [HTTP LlmChatGuardrailEscapedSemanticHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailEscapedSemanticHttpTest.java)

### X09

**Runtime scope of an extension** · Unverified · P1 · [#452](https://github.com/funky-eyes/clever/issues/452) · [#445](https://github.com/funky-eyes/clever/issues/445)

**[Later evidence](evidence.md)**

- [PR 552 · LlmChatExtensionsHttpTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) Cached and streamed responses undergo renewed inspection. Cross-database tests use controlled HTTP endpoints, with no real Lakera account.
- [PR 552 · llm-aisix-custom-guardrail.md](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/docs/llm-aisix-custom-guardrail.md) The custom service receives selected segments. Its authorized HTTP execution does not supply an embedded ES-module runtime or the AISIX helper APIs.

**Pinned comparison**

Compare which hooks can observe an actual Chat, translated request, cached answer or streamed response. Check decisions, persisted version, deadline, denial status and zero delivery after a block. A registered HTTP endpoint alone gives no parity assurance.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [custom.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/custom.rs) · [chain.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/chain.rs) · [guardrail-custom-script test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-custom-script-e2e.test.ts) · [guardrail-custom-streamed-output test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-custom-streamed-output-e2e.test.ts)
- Clever JVM — [LlmHttpPluginSnapshot](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHttpPluginSnapshot.java) · [LlmProtocolGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProtocolGuardrails.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-custom-guardrail.md)
- Controlled fixtures — [Unit LlmHttpPluginSnapshotTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHttpPluginSnapshotTest.java) · [DB LlmHttpPluginCrossDatabaseTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHttpPluginCrossDatabaseTest.java) · [Unit LlmProtocolGuardrailsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolGuardrailsTest.java)

## Cache behavior and replay

### K01

**Cache key partitioning** · Unverified · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

**[Later evidence](evidence.md)**

- [PR 547 · LlmChatExtensionsHttpTest.java](https://github.com/funky-eyes/clever/blob/2818605984e0c0e33dbdc17f7c07aafb6bc5ac41/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) The HTTP fixture covers the extended reply forms across two pools, isolation from other callers and replicas with default settings, and the ordinary default. Do not transfer this evidence to semantic matching or every AISIX response shape.
- [PR 551 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) Check both physical generation rounds, final caller usage and uncertain spend. The cache covers completed buffered Chat retrievals with a caller-scoped exact key and positive TTL. A hit must recheck authorization without another generation charge.
- [PR 551 · llm-headroom.test.mjs](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/console/src/main/frontend/tests/llm-headroom.test.mjs) The console preserves each opt-in field and prevents invalid combinations. Validate any external policy writer and every serving replica separately.
- [PR 551 · llm-registry.md](https://github.com/funky-eyes/clever/blob/5e50ef9405db4e7edef173b599ec31aa6fc89caa/docs/llm-registry.md) The merged reference explains when operators can opt into estimating missing usage, caller-scoped retrieval caching and a byte limit on turn identifiers.

**Pinned comparison**

Compare normalization of omitted and explicit request parameters, request metadata, provider and policy versions, caller partitions and disabled policies. Reuse requires the same authorized request semantics.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/key.rs) · [cache.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/cache.rs) · [cache-fingerprint-collision test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-fingerprint-collision-e2e.test.ts) · [cache-env-namespace test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-env-namespace-e2e.test.ts) · [cache-edges-model-and-disabled test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-edges-model-and-disabled-e2e.test.ts)
- Clever JVM — [LlmExactChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java) · [LlmSharedChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSharedChatCache.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1322)
- Controlled fixtures — [Unit LlmExactChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExactChatCacheTest.java) · [DB LlmJdbcChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmJdbcChatCacheTest.java)

### K02

**Streaming exclusion** · Verified · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

In the compared Chat policy a streaming request is ineligible for buffered answer reuse. Check both a prewarmed entry followed by a stream and the reverse order before changing this rule.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [cache.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/cache.rs) · [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [cache-streaming-not-cached test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-streaming-not-cached-e2e.test.ts)
- Clever JVM — [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [LlmExactChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java) · [LlmSemanticChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticChatCache.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1322)
- Controlled fixtures — [Unit LlmExactChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExactChatCacheTest.java) · [Unit LlmSemanticChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSemanticChatCacheTest.java) · [HTTP LlmChatPolicyHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatPolicyHttpTest.java)

### K03

**Exact answer shapes and TTL** · Unverified · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

**[Later evidence](evidence.md)**

- [PR 547 · LlmExactChatCache.java](https://github.com/funky-eyes/clever/blob/04cc6ef59a6146607b0be6e23ed96bb2c8720024/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java) A separate opt-in permits a single empty stop, a nonblank refusal with null content and stop, or nonblank length text in the caller-scoped exact cache. It does not grant permission to replay tool calls, mixed refusals or multiple choices.
- [PR 547 · LlmChatExtensionsHttpTest.java](https://github.com/funky-eyes/clever/blob/2818605984e0c0e33dbdc17f7c07aafb6bc5ac41/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) The HTTP fixture covers the extended reply forms across two pools, isolation from other callers and replicas with default settings, and the ordinary default. Do not transfer this evidence to semantic matching or every AISIX response shape.

**Pinned comparison**

Compare short answers, refusals, tool calls, multiple choices, a JSON object and typed text. Revalidate earlier observations against both pinned revisions before using old traffic counts.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [memory.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/memory.rs) · [cache.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/cache.rs) · [cache-ttl-eviction test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-ttl-eviction-e2e.test.ts) · [cache-scenarios test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-scenarios-e2e.test.ts)
- Clever JVM — [LlmExactChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java) · [LlmCacheControl](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCacheControl.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-cache-responses.md)
- Controlled fixtures — [Unit LlmExactChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExactChatCacheTest.java) · [HTTP LlmChatPolicyHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatPolicyHttpTest.java)

### K04

**Embedding failures and eviction** · Unverified · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

Check vector normalization and dimensions, ties, near-threshold neighbors, stale entries and large candidate sets. Compare an unavailable or malformed embedding response with an empty index and with a cache miss.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [semantic.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/semantic.rs) · [semantic_redis.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/semantic_redis.rs) · [cache-semantic test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-semantic-e2e.test.ts) · [cache-semantic-redis test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-semantic-redis-e2e.test.ts)
- Clever JVM — [LlmSemanticChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticChatCache.java) · [LlmSemanticProbe](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticProbe.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1467)
- Controlled fixtures — [Unit LlmSemanticChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSemanticChatCacheTest.java) · [DB LlmJdbcChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmJdbcChatCacheTest.java)

### K05

**Backend outage and refresh** · Difference · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

AISIX has Redis-specific outage and index behavior. Clever supports a JDBC cache and separate authorized route snapshots. A miss in optional cache storage does not determine whether authentication, budgets or accounting can still admit the request.

**0.4.0 review · Retain design.** Keep tenant and policy-aware isolation and supported cache backends. Migrate cache settings explicitly and start cold where storage formats differ.

- AISIX OSS — [redis.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/redis.rs) · [semantic_redis.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/semantic_redis.rs) · [cache-policy-backend test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-policy-backend-e2e.test.ts) · [cache-redis-outage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-redis-outage-e2e.test.ts)
- Clever JVM — [LlmJdbcChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmJdbcChatCache.java) · [LlmSharedChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSharedChatCache.java) · [JdbcLlmRouteSnapshot](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmRouteSnapshot.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1349)
- Controlled fixtures — [DB LlmJdbcChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmJdbcChatCacheTest.java) · [HTTP LlmDatabaseOutageHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmDatabaseOutageHttpTest.java)

### K06

**Cache hits and usage counters** · Unverified · P1 · [#447](https://github.com/funky-eyes/clever/issues/447) · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 544 · OpenAiApi.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) Stored Responses can compress eligible text explicitly sent by the caller without exposing provider-held history or enabling retrieval on a stored turn. Compare cache eligibility and missing-round usage separately. Do not infer paid settlement or release acceptance.
- [PR 548 · OpenAiApi.java](https://github.com/funky-eyes/clever/blob/a33fa9dcaf76f191d038fdacd1f1eb0d5e121a32/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) Exact and semantic Chat hits can now emit optional savings metadata after the final reply check. Recheck disabled, revoked, blocked and aborted replies before migrating. A cache hit does not add a provider generation charge.
- [PR 548 · LlmUsageObjectEventsTest.java](https://github.com/funky-eyes/clever/blob/b56005215f309e6c7922048349674cadb882ea2f/core/src/test/java/icu/funkye/clever/llm/LlmUsageObjectEventsTest.java) Controlled fixtures compare zero, unavailable and known counts and check cancellation and queue saturation. Replay metadata must remain separate from provider spend and omit responses, user identifiers and tool arguments.
- [PR 551 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) Check both physical generation rounds, final caller usage and uncertain spend. The cache covers completed buffered Chat retrievals with a caller-scoped exact key and positive TTL. A hit must recheck authorization without another generation charge.
- [PR 552 · LlmChatExtensionsHttpTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) Cached and streamed responses undergo renewed inspection. Cross-database tests use controlled HTTP endpoints, with no real Lakera account.

**Pinned comparison**

Compare hit and hit-blocked records, original provider usage, saved tokens, billed embedding attempts, latency and caller attribution. Return the cached answer only after checking the current caller and guardrail policy.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [cache.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/cache.rs) · [cache-hit-attribution-1571 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-hit-attribution-1571-e2e.test.ts) · [cache-hit-reported-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-hit-reported-usage-e2e.test.ts) · [cache-hit-latency-floor test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-hit-latency-floor-e2e.test.ts) · [usage-cache-counters test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/usage-cache-counters-e2e.test.ts)
- Clever JVM — [LlmUsageAttempt](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageAttempt.java) · [LlmUsageAttribution](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageAttribution.java) · [LlmSemanticProbe](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticProbe.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1023)
- Controlled fixtures — [Unit LlmUsageAttributionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageAttributionTest.java) · [DB LlmUsageContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageContractTest.java) · [HTTP LlmChatPolicyHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatPolicyHttpTest.java)

## Target selection, classifiers and ensembles

### D01

**Ordered fallback** · Verified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

For an ordered tier with eligible targets and no special routing override, both begin with the first configured target. Target eligibility, exclusions, unavailable targets and retry limits remain separate.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs) · [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/routing.rs) · [routing-strategies test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/routing-strategies-e2e.test.ts) · [routing-priority-edit test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/routing-priority-edit-e2e.test.ts)
- Clever JVM — [LlmTargetSelection](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java) · [LlmRoutingOptions](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRoutingOptions.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [Unit LlmRoutingOptionsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRoutingOptionsTest.java) · [HTTP LlmAdvancedRoutingHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAdvancedRoutingHttpTest.java)

### D02

**Smooth weighted rotation** · Verified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Both expose smooth weighted round robin within an eligible tier. Verify proportions on each replica independently. A membership change or a model revision can change subsequent ordering.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs) · [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/routing.rs) · [weighted-routing-distribution test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/weighted-routing-distribution-e2e.test.ts)
- Clever JVM — [LlmTargetSelection](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java) · [LlmRoutingOptions](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRoutingOptions.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [HTTP LlmAdvancedRoutingHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAdvancedRoutingHttpTest.java) · [Unit LlmRoutingOptionsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRoutingOptionsTest.java)

### D03

**Consistent-hash selection** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX describes a weighted Ketama ring with a ring walk on failure. Clever uses weighted rendezvous hashing and scopes the identity to the caller and model. The same affinity value need not select the same target.

**0.4.0 review · Retain design.** Preserve explicit target scope and existing session assignment. Publish key translation and plan for redistribution during migration.

- AISIX OSS — [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs) · [session_affinity.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/session_affinity.rs) · [consistent-hash-routing test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/consistent-hash-routing-e2e.test.ts)
- Clever JVM — [LlmTargetSelection](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java) · [LlmRoutingOptions](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRoutingOptions.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [Unit LlmRoutingOptionsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRoutingOptionsTest.java) · [HTTP LlmAdvancedRoutingHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAdvancedRoutingHttpTest.java)

### D04

**Price ranking** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX ranks the sum of input and output unit prices and places missing prices last. Clever estimates the current workload, excludes missing prices and requires comparable currencies. A cheaper target can change with the requested output limit.

**0.4.0 review · Retain design.** Keep workload-based pricing and exclusion of missing prices. Populate comparable prices for every eligible target and compare representative input and output limits before switching.

- AISIX OSS — [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs) · [pricing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/pricing.rs) · [cost-aware-routing test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cost-aware-routing-e2e.test.ts)
- Clever JVM — [LlmTargetSelection](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java) · [LlmPriceSnapshot](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPriceSnapshot.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [Unit LlmMetricTargetSelectionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmMetricTargetSelectionTest.java) · [HTTP LlmAdvancedRoutingHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAdvancedRoutingHttpTest.java)

### D05

**Latency without samples** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX puts targets without observations first so they get a sample. Clever sorts missing latency after measured latency. Check cold deployment behavior, sample expiry and time to first streamed content.

**0.4.0 review · Retain design.** Preserve the current sampling and load formulas pending measured changes. Compare cold starts, unequal weights and tail latency with representative traffic.

- AISIX OSS — [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs) · [latency-aware-routing test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/latency-aware-routing-e2e.test.ts)
- Clever JVM — [LlmTargetSelection](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java) · [LlmLocalRoutingSignals](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalRoutingSignals.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [Unit LlmMetricTargetSelectionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmMetricTargetSelectionTest.java) · [Unit LlmLocalRoutingSignalsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalRoutingSignalsTest.java)

### D06

**Load weighting** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX divides in-flight requests by target weight. Clever adds one to the observed count before dividing. Idle targets with unequal weights can therefore be ordered differently. Observations are local and can change between attempts.

**0.4.0 review · Retain design.** Preserve the current sampling and load formulas pending measured changes. Compare cold starts, unequal weights and tail latency with representative traffic.

- AISIX OSS — [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs) · [least-busy-routing test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/least-busy-routing-e2e.test.ts) · [least-busy-passthrough-endpoints test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/least-busy-passthrough-endpoints-e2e.test.ts)
- Clever JVM — [LlmTargetSelection](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java) · [LlmLocalRoutingSignals](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalRoutingSignals.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [Unit LlmMetricTargetSelectionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmMetricTargetSelectionTest.java) · [Unit LlmLocalRoutingSignalsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalRoutingSignalsTest.java)

### D07

**Passive cooldown and recovery** · Unverified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Compare eligible failures, throttling, ignored background statuses, cooldown duration, recovery probes and version changes. Verify behavior explicitly when all eligible targets are unavailable.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [cooldown.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/cooldown.rs) · [attempt.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/attempt.rs) · [cooldown-contract test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cooldown-contract-e2e.test.ts) · [cooldown-opt-in test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cooldown-opt-in-e2e.test.ts) · [retry-on-429-vs-background-ignore test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/retry-on-429-vs-background-ignore-e2e.test.ts)
- Clever JVM — [LlmHealthPolicy](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHealthPolicy.java) · [LlmLocalHealthStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalHealthStore.java) · [JdbcLlmHealthStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmHealthStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L170)
- Controlled fixtures — [HTTP LlmCooldownHttpSnapshotTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmCooldownHttpSnapshotTest.java) · [DB LlmCooldownHttpCrossDatabaseTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmCooldownHttpCrossDatabaseTest.java) · [Unit LlmLocalHealthStoreTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalHealthStoreTest.java)

### D08

**Retry delay and cancellation** · Unverified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Compare per-target retry delays, fallback after a buffered timeout, controller cancellation and the transition to a committed stream. A request can have multiple admitted attempts even when it delivers only one answer.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [attempt.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/attempt.rs) · [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/routing.rs) · [retry-backoff test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/retry-backoff-e2e.test.ts) · [timeout-fallback test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/timeout-fallback-e2e.test.ts) · [fallback-on-statuses test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/fallback-on-statuses-e2e.test.ts)
- Clever JVM — [LlmRetryPolicy](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRetryPolicy.java) · [LlmTargetTimeouts](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmTargetTimeouts.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [Unit LlmRetryPolicyTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRetryPolicyTest.java) · [HTTP LlmTargetTimeoutHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmTargetTimeoutHttpTest.java)

### D09

**Semantic examples and thresholds** · Unverified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX describes maximum cosine across route examples with route-specific thresholds. Clever embeds the latest user text with the configured examples. Match the model, normalization, defaults, missing text and equality boundary before comparing target IDs.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [semantic.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/semantic.rs) · [semantic.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/semantic.rs) · [semantic-routing test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/semantic-routing-e2e.test.ts)
- Clever JVM — [LlmSemanticRouting](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticRouting.java) · [LlmSemanticProbe](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticProbe.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1487)
- Controlled fixtures — [Unit LlmSemanticRoutingTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSemanticRoutingTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### D10

**Semantic session affinity** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX provides semantic session affinity with a TTL. Clever's semantic policy chooses a single candidate ahead of ordinary affinity. The standard Chat affinity header does not configure an equivalent semantic decision lifetime.

**0.4.0 review · Close gap.** Provide an explicit semantic affinity or streaming ensemble mode only with bounded state, validated cancellation and reconciled internal billing.

- AISIX OSS — [semantic.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/semantic.rs) · [semantic.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/semantic.rs) · [semantic-session-affinity test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/semantic-session-affinity-e2e.test.ts)
- Clever JVM — [LlmSemanticRouting](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticRouting.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1487)
- Controlled fixtures — [Unit LlmSemanticRoutingTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSemanticRoutingTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### D11

**Classifier families** · Verified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Both expose JEV and Gemini Decision classifier families. The comparison is limited to the selector names and decision paths. Verify model references, confidence, timeouts, fallback policy and per-call costs separately.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [semantic.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/semantic.rs) · [semantic.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/semantic.rs) · [semantic-routing test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/semantic-routing-e2e.test.ts) · [export-classifier-model-ref test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/export-classifier-model-ref-e2e.test.ts)
- Clever JVM — [LlmNativeClassifier](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmNativeClassifier.java) · [LlmSemanticRouting](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticRouting.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1512)
- Controlled fixtures — [Unit LlmSemanticRoutingTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSemanticRoutingTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### D12

**Panel and judge membership** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX refers to models with a timeout and minimum responses. Clever configures one or two panel providers and a distinct judge in the alias target set. Verify the quorum, role separation and eligible target registrations.

**0.4.0 review · Retain design.** Keep explicit quorum, distinct judge and bounded panel size. Rebuild membership from authorized providers before enabling the mode.

- AISIX OSS — [ensemble.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/ensemble.rs) · [ensemble.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/ensemble.rs) · [ensemble-failed-subcall-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ensemble-failed-subcall-usage-e2e.test.ts)
- Clever JVM — [LlmChatEnsemble](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatEnsemble.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1520)
- Controlled fixtures — [Unit LlmChatEnsembleTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatEnsembleTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### D13

**Streaming ensemble** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449) · [#446](https://github.com/funky-eyes/clever/issues/446)

AISIX has a streaming judge response with usage. Clever's ensemble accepts a buffered single plain-text turn. Streams, media, tools and multi-message histories are rejected before panel dispatch.

**0.4.0 review · Close gap.** Provide an explicit semantic affinity or streaming ensemble mode only with bounded state, validated cancellation and reconciled internal billing.

- AISIX OSS — [ensemble.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/ensemble.rs) · [ensemble-stream-options-panel test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ensemble-stream-options-panel-e2e.test.ts) · [ensemble-stream-multi-usage-frame-617 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ensemble-stream-multi-usage-frame-617-e2e.test.ts)
- Clever JVM — [LlmChatEnsemble](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatEnsemble.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1520)
- Controlled fixtures — [Unit LlmChatEnsembleTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatEnsembleTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### D14

**Internal calls and attribution** · Unverified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449) · [#446](https://github.com/funky-eyes/clever/issues/446)

Reconcile successful panel calls, failed subcalls, judge, classifier and embedding probes separately. Compare early termination, missing usage, cancellation and whether the final visible counts include internal work.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [ensemble.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/ensemble.rs) · [semantic.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/semantic.rs) · [ensemble-cancel-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ensemble-cancel-usage-e2e.test.ts) · [ensemble-failed-subcall-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ensemble-failed-subcall-usage-e2e.test.ts) · [ensemble-usage-estimation-796 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ensemble-usage-estimation-796-e2e.test.ts) · [internal-call-usage-2075 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/internal-call-usage-2075-e2e.test.ts)
- Clever JVM — [LlmChatEnsemble](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatEnsemble.java) · [LlmSemanticProbe](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticProbe.java) · [LlmUsageAttempt](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageAttempt.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1023)
- Controlled fixtures — [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) · [DB LlmUsageContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageContractTest.java)
