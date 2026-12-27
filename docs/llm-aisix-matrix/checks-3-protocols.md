# Responses, vectors, media and jobs

[All checks](checks.md) · [Review criteria](README.md)

## Responses and stored context

### F01

**Automatic selection and fallback** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX resolves native surfaces from the provider key. Clever distinguishes native, bridge and automatic aliases and can require a surface per target. A retry must still support the request's tool and media requirements.

**0.4.0 review · Retain design.** Preserve explicit adapter, capability and target selection. Translate each provider URL and surface declaration independently during migration.

- AISIX OSS — [responses.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses.rs) · [dispatch_plan.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/dispatch_plan.rs) · [responses-cross-provider test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-cross-provider-e2e.test.ts) · [provider-key-apis test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/provider-key-apis-e2e.test.ts)
- Clever JVM — [LlmResponsesSurface](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmResponsesSurface.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L833)
- Controlled fixtures — [HTTP OpenAiResponsesCloudBridgeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesCloudBridgeContractTest.java) · [Runtime smoke_llm_responses_bridge.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_responses_bridge.py)

### F02

**Additional tools and namespaces** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever's text-only native Lite path checks the official OpenAI origin, tool declaration, kind and namespace. Compare equivalent eligibility at the AISIX key and any name collisions when the bridge flattens a namespace.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [responses.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses.rs) · [responses_bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses_bridge.rs) · [responses-lite-tools-native-key test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-lite-tools-native-key-e2e.test.ts) · [responses-bridge-additional-tools test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-bridge-additional-tools-e2e.test.ts)
- Clever JVM — [OpenAiResponses](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponses.java) · [OpenAiResponsesBridgeTools](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesBridgeTools.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L833)
- Controlled fixtures — [Unit OpenAiResponsesNativeLiteTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesNativeLiteTest.java) · [Unit OpenAiResponsesChatBridgeTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesChatBridgeTest.java)

### F03

**Client tool search** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever allows supported client-executed search with paired call and result items and deferred declarations. Verify ordering, activated names, duplicate definitions and unsupported hosted search separately.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [responses_bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses_bridge.rs) · [responses-bridge-tool-search test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-bridge-tool-search-e2e.test.ts) · [responses-bridge-tool-parameters test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-bridge-tool-parameters-e2e.test.ts)
- Clever JVM — [OpenAiResponsesBridgeTools](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesBridgeTools.java) · [OpenAiResponses](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponses.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L833)
- Controlled fixtures — [Unit OpenAiResponsesNativeSearchTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesNativeSearchTest.java) · [Unit OpenAiResponsesChatBridgeTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesChatBridgeTest.java)

### F04

**Custom tool replies** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Check the mapping of custom input to Chat arguments, declaration matching, namespaces and restored output items in both buffered and streamed replies. CLI fixture references are scoped to the pinned harness.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [responses_bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses_bridge.rs) · [responses-bridge-custom-tool-reply test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-bridge-custom-tool-reply-e2e.test.ts) · [responses-bridge-codex-parity test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-bridge-codex-parity-e2e.test.ts)
- Clever JVM — [OpenAiResponsesChatBridge](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesChatBridge.java) · [OpenAiResponsesChatEvents](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesChatEvents.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L833)
- Controlled fixtures — [Unit OpenAiResponsesChatBridgeTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesChatBridgeTest.java) · [Runtime smoke_llm_codex_cli.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_codex_cli.py)

### F05

**Unknown fields and reasoning items** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Compare omitted, preserved and rejected fields one at a time. Include token limits, reasoning summaries, tool outputs, request metadata and missing or duplicate reply IDs. An accepted basic request is insufficient for replay equivalence.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [responses_bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses_bridge.rs) · [responses-bridge-unknown-fields test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-bridge-unknown-fields-e2e.test.ts) · [responses-bridge-request-parity test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-bridge-request-parity-e2e.test.ts) · [responses-bridge-reasoning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-bridge-reasoning-e2e.test.ts)
- Clever JVM — [OpenAiResponses](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponses.java) · [OpenAiResponsesChatBridge](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesChatBridge.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L833)
- Controlled fixtures — [Unit OpenAiResponsesTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesTest.java) · [Unit OpenAiResponsesChatBridgeTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesChatBridgeTest.java)

### F06

**Opaque state and key selection** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever binds continuation state to a caller, team, alias, provider and serving account version. Check changed credentials, replica changes and incompatible targets. A continuation ID and a reasoning-state envelope serve distinct purposes.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [responses.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses.rs) · [responses_affinity.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses_affinity.rs) · [responses-reasoning-state-envelope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-reasoning-state-envelope-e2e.test.ts) · [responses-context-affinity test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-context-affinity-e2e.test.ts)
- Clever JVM — [LlmResponsesAffinity](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmResponsesAffinity.java) · [OpenAiResponses](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponses.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L814)
- Controlled fixtures — [Unit LlmResponsesAffinityTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmResponsesAffinityTest.java) · [Runtime smoke_llm_responses_affinity.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_responses_affinity.py)

### F07

**Event order and cumulative usage** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Check item and part indices, deltas, final status, late error objects, completed output and token totals. A successful HTTP status alone does not establish successful completion.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [responses.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses.rs) · [responses-stream-reasoning-part-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-stream-reasoning-part-scope-e2e.test.ts) · [responses-streaming-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-streaming-usage-e2e.test.ts)
- Clever JVM — [OpenAiResponseEvents](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponseEvents.java) · [OpenAiResponsesChatEvents](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesChatEvents.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L787)
- Controlled fixtures — [Unit OpenAiResponsesTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesTest.java) · [Unit OpenAiResponsesChatBridgeTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesChatBridgeTest.java) · [SDK or smoke smoke_llm_responses.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_responses.py)

### F08

**Inline media eligibility** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever separates native and translated image, PDF and audio support. Compare inline document blocks, MIME checks, size limits, eligibility after a retry and media inside a tool result.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [responses_bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses_bridge.rs) · [chat-media-parts-native-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-media-parts-native-providers-e2e.test.ts) · [tool-result-media-cross-protocol test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/tool-result-media-cross-protocol-e2e.test.ts)
- Clever JVM — [OpenAiResponsesMedia](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesMedia.java) · [OpenAiResponsesChatBridge](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesChatBridge.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L890)
- Controlled fixtures — [HTTP OpenAiResponsesCloudBridgeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesCloudBridgeContractTest.java)

### F09

**Remote media fetch controls** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX tests provider-specific URL handling including redirects on selected paths. Clever Responses downloads require explicit host allowlists, reject query strings and redirects, and enforce limits before provider dispatch. Direct Chat URL forwarding has separate rules.

**0.4.0 review · Retain design.** Keep the explicit media allowlist and download bounds. Prepare accepted inline media or an approved host if the previous path used remote conversion.

- AISIX OSS — [remote_media.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-openai/src/remote_media.rs) · [responses_bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses_bridge.rs) · [chat-media-parts-native-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-media-parts-native-providers-e2e.test.ts)
- Clever JVM — [OpenAiResponsesMedia](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesMedia.java) · [ApacheRemoteMediaClient](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/upstream/ApacheRemoteMediaClient.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L878)
- Controlled fixtures — [HTTP ApacheRemoteMediaClientTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/upstream/ApacheRemoteMediaClientTest.java) · [HTTP OpenAiResponsesCloudBridgeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesCloudBridgeContractTest.java)

### F10

**Remote PDF and audio** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever separates file hosts from image hosts. Remote WAV or MP3 conversion is limited to eligible Vertex Gemini bridges. Compare filename and type checks, total download limits and supported model identifiers.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [remote_media.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-openai/src/remote_media.rs) · [responses_bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses_bridge.rs) · [chat-media-parts-native-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-media-parts-native-providers-e2e.test.ts)
- Clever JVM — [OpenAiResponsesMedia](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesMedia.java) · [ApacheRemoteMediaClient](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/upstream/ApacheRemoteMediaClient.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L884)
- Controlled fixtures — [HTTP ApacheRemoteMediaClientTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/upstream/ApacheRemoteMediaClientTest.java) · [HTTP OpenAiResponsesCloudBridgeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesCloudBridgeContractTest.java)

### F11

**Bound PDF handles** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

A Clever PDF handle must resolve to an authorized Files binding compatible with any stored conversation. Cross-team or mismatched provider references stop dispatch. Compare the AISIX lifetime and ownership contract before carrying IDs across deployments.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [responses_bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses_bridge.rs) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [batch-files-finetuning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts) · [jobs-owner-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jobs-owner-scope-e2e.test.ts)
- Clever JVM — [OpenAiResponsesFiles](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesFiles.java) · [OpenAiFiles](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFiles.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L890)
- Controlled fixtures — [HTTP OpenAiResponsesFilesHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesFilesHttpTest.java)

## Embeddings, ranking and decisions

### V01

**OpenAI vector encodings** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both support explicit float vectors and Base64 on the compatible embedding wire. Check omitted encoding, malformed vectors, dimensions and native-provider conversion independently.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [embeddings.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/embeddings.rs) · [embeddings test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/embeddings-e2e.test.ts) · [openai-embeddings-base64 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/openai-embeddings-base64-e2e.test.ts)
- Clever JVM — [OpenAiEmbeddings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiEmbeddings.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L640)
- Controlled fixtures — [Unit OpenAiEmbeddingsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiEmbeddingsTest.java) · [SDK or smoke smoke_llm_embeddings.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_embeddings.py)

### V02

**Batch shape and usage** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever supports bounded strings, token arrays and homogeneous batches. Compare missing prompt counts, repeated or missing indices, vector length, non-finite values and error logging before relying on a bulk import.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [embeddings.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/embeddings.rs) · [embeddings test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/embeddings-e2e.test.ts) · [embeddings-missing-prompt-tokens test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/embeddings-missing-prompt-tokens-e2e.test.ts) · [embedding-failure-log-redaction test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/embedding-failure-log-redaction-e2e.test.ts)
- Clever JVM — [OpenAiEmbeddings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiEmbeddings.java) · [LlmUsageEstimator](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageEstimator.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L640)
- Controlled fixtures — [Unit OpenAiEmbeddingsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiEmbeddingsTest.java) · [Unit LlmUsageEstimatorTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageEstimatorTest.java)

### V03

**Google zero index restoration** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both account for the Google compatible wire omitting the zero embedding index. This applies to the missing first index, with subsequent explicit indices still subject to validation.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [embeddings.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/embeddings.rs) · [gemini-openai-compat-embeddings test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-openai-compat-embeddings-e2e.test.ts)
- Clever JVM — [GoogleGemini](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GoogleGemini.java) · [OpenAiEmbeddings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiEmbeddings.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L640)
- Controlled fixtures — [Unit OpenAiEmbeddingsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiEmbeddingsTest.java) · [HTTP GeminiGenerateHttpContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/GeminiGenerateHttpContractTest.java)

### V04

**Titan batching** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 547 · BedrockTitanBatch.java](https://github.com/funky-eyes/clever/blob/04cc6ef59a6146607b0be6e23ed96bb2c8720024/core/src/main/java/icu/funkye/clever/llm/BedrockTitanBatch.java) Titan text batching now validates every item first, preserves input indices and reserves at most nine physical attempts including retries. Once any item succeeds, Clever cannot switch vector spaces or resend the completed prefix. A later failure leaves the successful calls chargeable.
- [PR 547 · BedrockBatchHttpTest.java](https://github.com/funky-eyes/clever/blob/2818605984e0c0e33dbdc17f7c07aafb6bc5ac41/core/src/test/java/icu/funkye/clever/llm/BedrockBatchHttpTest.java) Controlled HTTP covers binary Converse events, translated Claude schemas, conflicting success and error fields, ordered Titan invocations, per-item quota and registration checks, fallback and failure after partial success. Real Bedrock and cloud authorization remain unverified.

**Pinned comparison**

AISIX has a Titan batch case with one signed invocation per input. Clever's documented Titan subset takes one text input. Split input explicitly and account for the changed attempt count.

**0.4.0 review · Close gap.** Recheck the later Titan batch path with ordered inputs, duplicates, a partial failure and the physical attempt limit. Reconcile actual provider invocations and related charges separately.

- AISIX OSS — [embeddings.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/embeddings.rs) · [native.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-bedrock/src/native.rs) · [embeddings-native-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/embeddings-native-providers-e2e.test.ts)
- Clever JVM — [BedrockLlm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/BedrockLlm.java) · [OpenAiEmbeddings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiEmbeddings.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L925)
- Controlled fixtures — [HTTP BedrockLlmTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/BedrockLlmTest.java) · [Unit OpenAiEmbeddingsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiEmbeddingsTest.java)

### V05

**Vertex embedding models** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Verify model-specific batch limits, truncation policy, dimensions, input types, response ordering and usage. The Clever text embedding and Gemini embedding profiles have different accepted counts.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [embeddings.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/embeddings.rs) · [native.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-vertex/src/native.rs) · [embeddings-native-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/embeddings-native-providers-e2e.test.ts)
- Clever JVM — [VertexLlm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/VertexLlm.java) · [OpenAiEmbeddings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiEmbeddings.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L935)
- Controlled fixtures — [HTTP VertexLlmTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/VertexLlmTest.java) · [Unit OpenAiEmbeddingsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiEmbeddingsTest.java)

### V06

**Rerank document and option handling** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever accepts structured documents on Jina and provider-specific Cohere token limits, priority and relevance options. Check mixed documents, unsupported option rejection and index mapping before moving a request.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [rerank.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/rerank.rs) · [cohere.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-openai/src/cohere.rs) · [rerank test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/rerank-e2e.test.ts) · [cohere-upstream-urls test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cohere-upstream-urls-e2e.test.ts)
- Clever JVM — [OpenAiRerank](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiRerank.java) · [AzureCohere](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AzureCohere.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L674)
- Controlled fixtures — [HTTP OpenAiRerankContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java)

### V07

**Rerank metering** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450) · [#446](https://github.com/funky-eyes/clever/issues/446)

Compare canonical token totals and fallback to Cohere billed units with the separately configured passthrough parser. A document count or a missing token field cannot establish equal billing.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [rerank.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/rerank.rs) · [cohere-provider-routes test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cohere-provider-routes-e2e.test.ts) · [passthrough-rerank-dashscope-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-rerank-dashscope-usage-e2e.test.ts)
- Clever JVM — [OpenAiRerank](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiRerank.java) · [LlmPassthroughUsage](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPassthroughUsage.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L674)
- Controlled fixtures — [HTTP OpenAiRerankContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java) · [HTTP LlmPassthroughHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmPassthroughHttpTest.java)

### V08

**Decisions answer validation** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · SystemOne.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/SystemOne.java) Both caller formats can reach native text-only System One targets on TypeSafe, Microsoft Foundry and OpenRouter. Check question names and positions, typed choices and missing answers. This does not establish arbitrary option or multimodal parity.
- [PR 546 · OpenAiDecisionsHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsHttpTest.java) The HTTP fixture distinguishes configured native providers from the OpenAI Decisions route. Inspect validation and metering on a mixed error reply before mapping the status to downstream policy.

**Pinned comparison**

Clever checks result types, supplied options and expected keys. Compare ordered scores, duplicate questions, omissions, anomalous extra answers and non-null error objects on both caller formats.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [decisions.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/decisions.rs) · [decisions_convert.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/decisions_convert.rs) · [decisions test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/decisions-e2e.test.ts)
- Clever JVM — [OpenAiDecisions](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiDecisions.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L712)
- Controlled fixtures — [Unit OpenAiDecisionsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsTest.java) · [HTTP OpenAiDecisionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsHttpTest.java) · [SDK or smoke smoke_llm_decisions.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_decisions.py)

## Audio and images

### M01

**Incremental transcription** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both have an incremental transcription path on a compatible wire. Clever supports JSON or diarized JSON with a required final transcript. This row does not claim equivalent speaker timing or translated audio streams.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [audio.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/audio.rs) · [audio-stream-relay test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-stream-relay-e2e.test.ts) · [audio-streaming-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-streaming-usage-e2e.test.ts)
- Clever JVM — [OpenAiAudioUpload](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiAudioUpload.java) · [OpenAiStreams](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiStreams.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L746)
- Controlled fixtures — [HTTP AzureOpenAiMediaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiMediaContractTest.java) · [Unit OpenAiAudioUploadTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiAudioUploadTest.java) · [SDK or smoke smoke_llm_audio_upload.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_audio_upload.py)

### M02

**Translation and duration** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450) · [#446](https://github.com/funky-eyes/clever/issues/446)

Compare original multipart bytes and model rewriting, requested translation language, unsupported formats, elapsed media time and incomplete final usage. Metering by supplied duration and inferred container duration may differ.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [audio.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/audio.rs) · [unsized_audio.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/unsized_audio.rs) · [ebml.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/ebml.rs) · [audio-duration-cost-basis test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-duration-cost-basis-e2e.test.ts) · [audio-streaming-duration test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-streaming-duration-e2e.test.ts) · [audio-timeout test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-timeout-e2e.test.ts)
- Clever JVM — [OpenAiAudioUpload](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiAudioUpload.java) · [LlmMultipartForm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmMultipartForm.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L746)
- Controlled fixtures — [Unit OpenAiAudioUploadTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiAudioUploadTest.java) · [Unit LlmMultipartFormTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmMultipartFormTest.java) · [HTTP AzureOpenAiMediaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiMediaContractTest.java)

### M03

**Speech bytes and unreported tokens** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450) · [#446](https://github.com/funky-eyes/clever/issues/446)

Clever returns binary audio for supported formats and retains a provisional quota charge when token counts are absent. Compare provider media types, incremental delivery, cancellation and billing without a JSON trailer.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [audio.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/audio.rs) · [audio-images-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-images-usage-e2e.test.ts) · [audio-timeout test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-timeout-e2e.test.ts)
- Clever JVM — [OpenAiSpeech](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiSpeech.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L729)
- Controlled fixtures — [HTTP OpenAiSpeechContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiSpeechContractTest.java)

### M04

**Refuse image streaming** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both reject a streaming image generation request before dispatch on the compared operation. This row excludes image editing and partial image extensions.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [images.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/images.rs) · [images-generations test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/images-generations-e2e.test.ts)
- Clever JVM — [OpenAiImageGeneration](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiImageGeneration.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L750)
- Controlled fixtures — [HTTP OpenAiImageGenerationContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiImageGenerationContractTest.java)

### M05

**Image generation response shape** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX has a verbatim OpenAI response case. Clever validates one buffered Base64 image, rejects incompatible shapes and accounts only an accepted response. Check image counts, URLs and provider error envelopes before migrating.

**0.4.0 review · Retain design.** Keep strict image validation. Communicate the single-image and encoding requirements before accepting older payloads.

- AISIX OSS — [images.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/images.rs) · [images-generations test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/images-generations-e2e.test.ts) · [azure-openai-endpoints test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/azure-openai-endpoints-e2e.test.ts)
- Clever JVM — [OpenAiImageGeneration](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiImageGeneration.java) · [AzureOpenAi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AzureOpenAi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L750)
- Controlled fixtures — [HTTP OpenAiImageGenerationContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiImageGenerationContractTest.java) · [HTTP AzureOpenAiMediaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiMediaContractTest.java)

### M06

**Ordered edit uploads** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Check repeated image parts, optional masks, PNG and other supported signatures, byte limits, deployment model rewriting and handling of provider usage. Clever returns one buffered Base64 image.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [images_edits.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/images_edits.rs) · [images-edits test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/images-edits-e2e.test.ts)
- Clever JVM — [OpenAiImageEdit](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiImageEdit.java) · [LlmMultipartForm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmMultipartForm.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L768)
- Controlled fixtures — [HTTP OpenAiImageEditContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiImageEditContractTest.java) · [HTTP AzureOpenAiMediaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiMediaContractTest.java) · [SDK or smoke smoke_llm_image_edit.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_image_edit.py)

## Asynchronous resources

### J01

**Public resource handles** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX tests gateway-issued signed resource identifiers. Clever resolves public handles through persisted bindings and current authorizations. Existing identifiers cannot be assumed portable across the systems.

**0.4.0 review · Retain design.** Keep current grants and ownership checks. Recreate or map external handles through an authorized migration process.

- AISIX OSS — [job_ids.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/job_ids.rs) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [id_signing_key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/id_signing_key.rs) · [jobs-owner-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jobs-owner-scope-e2e.test.ts)
- Clever JVM — [OpenAiFilesWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFilesWire.java) · [OpenAiJobFiles](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobFiles.java) · [LlmFileStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmFileStore.java) · [LlmJobStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmJobStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1541)
- Controlled fixtures — [Unit OpenAiFilesWireTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiFilesWireTest.java) · [DB LlmFileStoreContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmFileStoreContractTest.java) · [DB LlmJobStoreContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmJobStoreContractTest.java)

### J02

**File collection visibility** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

The AISIX owner-scope fixture refuses the Files collection. Clever lists visible stored binding metadata and supports purpose filtering, ordering and pagination. A detail request can separately consult current provider state.

**0.4.0 review · Retain design.** Keep the separately authorized Clever extension and test the older request form. Flag clients that expect the AISIX rejection or absence.

- AISIX OSS — [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [jobs-owner-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jobs-owner-scope-e2e.test.ts)
- Clever JVM — [OpenAiFiles](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFiles.java) · [LlmFileStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmFileStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1541)
- Controlled fixtures — [HTTP AzureOpenAiMediaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiMediaContractTest.java) · [DB LlmFileStoreContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmFileStoreContractTest.java) · [SDK or smoke smoke_llm_files.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_files.py)

### J03

**Read, delete and expiry** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Compare creation ownership, current teammate access, expired metadata, other-team denial and eventual provider deletion. Confirm the required file grant again when an upload becomes a job input.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [job_ids.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/job_ids.rs) · [jobs-owner-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jobs-owner-scope-e2e.test.ts) · [files-guardrail-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/files-guardrail-scope-e2e.test.ts)
- Clever JVM — [OpenAiFiles](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFiles.java) · [LlmLocalFileStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalFileStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1541)
- Controlled fixtures — [Unit LlmLocalFileStoreTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalFileStoreTest.java) · [DB LlmFileStoreContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmFileStoreContractTest.java) · [SDK or smoke smoke_llm_files.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_files.py)

### J04

**Batch input eligibility** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever validates bounded JSONL input, supports text Chat batches and compatible-provider text embeddings, and distinguishes Azure dated and v1 paths. Compare record counts, endpoint versions and job model rewriting.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [batch-files-finetuning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts) · [azure-openai-realtime-jobs test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/azure-openai-realtime-jobs-e2e.test.ts)
- Clever JVM — [OpenAiBatchJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiBatchJobs.java) · [OpenAiJobJsonLines](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobJsonLines.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [Unit OpenAiBatchJobsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiBatchJobsTest.java) · [HTTP AzureOpenAiJobsContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiJobsContractTest.java) · [SDK or smoke smoke_llm_batch_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_batch_jobs.py)

### J05

**Fine-tuning data and polling** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever checks the training and optional validation bindings and supports a supervised subset. Compare model families, submitted options, pagination, cancellation, terminal transitions and trained token availability.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [batch-files-finetuning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts) · [jobs-owner-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jobs-owner-scope-e2e.test.ts)
- Clever JVM — [OpenAiFineTuningJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFineTuningJobs.java) · [OpenAiJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java) · [OpenAiJobJsonLines](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobJsonLines.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [Unit OpenAiFineTuningJobsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiFineTuningJobsTest.java) · [HTTP AzureOpenAiJobsContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiJobsContractTest.java) · [SDK or smoke smoke_llm_fine_tuning_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_fine_tuning_jobs.py)

### J06

**Fine-tuning events** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever additionally mounts the fine-tuning job events collection with job-scoped cursors. The AISIX typed proxy router at this revision has no equivalent events registration.

**0.4.0 review · Retain design.** Keep the separately authorized Clever extension and test the older request form. Flag clients that expect the AISIX rejection or absence.

- AISIX OSS — [lib.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [batch-files-finetuning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts)
- Clever JVM — [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [OpenAiJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java) · [OpenAiFineTuningJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFineTuningJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [Unit OpenAiFineTuningJobsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiFineTuningJobsTest.java) · [SDK or smoke smoke_llm_fine_tuning_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_fine_tuning_jobs.py)

### J07

**Result file ownership and outage** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450) · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 548 · JdbcLlmJobStore.java](https://github.com/funky-eyes/clever/blob/a33fa9dcaf76f191d038fdacd1f1eb0d5e121a32/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmJobStore.java) Optional terminal summaries follow the successful initial insert or terminal update. The committed winner publishes the first terminal transition. This boundary does not establish remote receipt, batch output ownership or per-line attribution.
- [PR 550 · LlmLocalJobStoreTest.java](https://github.com/funky-eyes/clever/blob/97d6919e28684161086a2a23c66cfd02f99650a9/core/src/test/java/icu/funkye/clever/llm/LlmLocalJobStoreTest.java) Run the terminal update during the simulated outage and keep the reservation unavailable until recovery. Observe application state and retry behavior separately from the H2 server lifecycle.
- [PR 550 · LlmLocalJobStoreTest.java](https://github.com/funky-eyes/clever/blob/e0e7fab8e7f28267e945fbda768fa364eac9374f/core/src/test/java/icu/funkye/clever/llm/LlmLocalJobStoreTest.java) The worker must reach an actual failed terminal update while the database is unavailable. This isolated store case and the HTTP outage fixture use different failure modes. Neither proves recovery under arbitrary outages.

**Pinned comparison**

Compare output-file binding creation, terminal records seen by a teammate, loss of a grant, database unavailability, cancellation races and repeat reads. Keep the creating identity distinct from the polling identity.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [jobs-owner-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jobs-owner-scope-e2e.test.ts)
- Clever JVM — [OpenAiJobFiles](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobFiles.java) · [LlmLocalJobStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalJobStore.java) · [LlmJobStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmJobStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [HTTP LlmJobDatabaseOutageHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmJobDatabaseOutageHttpTest.java) · [Unit LlmLocalJobStoreTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalJobStoreTest.java) · [DB LlmJobStoreContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmJobStoreContractTest.java)

### J08

**Sora compatibility boundary** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiVideoJobs.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) An explicit trusted HTTPS origin can enable a 302 redirect after the ownership and deployment checks. The bounded MP4 proxy remains the default. A redirect exposes the asset location to its recipient. The Sora-specific case remains outside these four adapters.

**Pinned comparison**

AISIX contains a Sora-specific video content case. Clever's video registry selects dedicated Zhipu, Wan, Seedance or Runway wires. No Sora provider acceptance is claimed or required for the controlled comparison.

**0.4.0 review · Retain design.** Keep owner-bound video handles. For a legacy Sora dependency require explicit product scope review and a supported provider before adding a migration target.

- AISIX OSS — [videos.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs) · [videos-sora-content-proxy test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-sora-content-proxy-e2e.test.ts)
- Clever JVM — [LlmRegistry](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java) · [OpenAiVideoWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoWire.java) · [OpenAiVideoJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1602)
- Controlled fixtures — [Unit OpenAiVideoJobsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoJobsTest.java) · [HTTP OpenAiVideoHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java)

### J09

**Video follow-up and metering** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450) · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiVideoJobs.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) An explicit trusted HTTPS origin can enable a 302 redirect after the ownership and deployment checks. The bounded MP4 proxy remains the default. A redirect exposes the asset location to its recipient. The Sora-specific case remains outside these four adapters.
- [PR 546 · OpenAiVideoHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) The fixture checks Zhipu PROCESSING on submission and polling, contradictory errors and explicit redirects. Confirm dimensions and unknown states against each adapter. The local results do not verify a hosted model or live asset lifetime.

**Pinned comparison**

Compare poll and content grants after a model or provider change, stale handles, pending jobs, failed content fetches and usage labels on denied follow-up requests. Use the same public task for repeated checks.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [videos.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs) · [video-followup-failure-labels test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/video-followup-failure-labels-e2e.test.ts) · [videos-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-providers-e2e.test.ts)
- Clever JVM — [OpenAiVideoJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) · [LlmLocalVideoStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalVideoStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1602)
- Controlled fixtures — [HTTP OpenAiVideoHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) · [Unit LlmLocalVideoStoreTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalVideoStoreTest.java) · [SDK or smoke smoke_llm_video_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_video_jobs.py)

## WebSocket behavior and passthrough

### W01

**Browser WebSocket authentication** · Verified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445) · [#450](https://github.com/funky-eyes/clever/issues/450)

Both support browser subprotocol authentication on the compared Realtime path. Only the Realtime protocol should be negotiated. Upstream provider credentials and caller credentials are separate.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [realtime.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime.rs) · [realtime-ws test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/realtime-ws-e2e.test.ts)
- Clever JVM — [LlmRealtime](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtime.java) · [LlmRealtimeWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtimeWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1616)
- Controlled fixtures — [WebSocket LlmRealtimeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java) · [Unit LlmRealtimeWireTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeWireTest.java) · [SDK or smoke smoke_llm_realtime.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_realtime.py)

### W02

**Competing credential sources** · Difference · P1 · [#445](https://github.com/funky-eyes/clever/issues/445) · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX has a case giving its own API key header precedence over Authorization. Clever documents a single credential source and its supported browser and bearer forms. Migrate clients to one explicit form.

**0.4.0 review · Retain design.** Keep one caller credential and reserved route precedence. Translate method, mount, identity and grants explicitly.

- AISIX OSS — [realtime.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime.rs) · [realtime-ws test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/realtime-ws-e2e.test.ts)
- Clever JVM — [LlmRealtime](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtime.java) · [LlmRealtimeWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtimeWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1616)
- Controlled fixtures — [WebSocket LlmRealtimeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java) · [Unit LlmRealtimeWireTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeWireTest.java)

### W03

**Handshake and connection close** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445) · [#450](https://github.com/funky-eyes/clever/issues/450)

Compare failed upstream handshakes, connection deadlines, public model substitution, fragmentation, client cancellation and close code translation. Verify the usage record and quota release on each termination path.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [realtime.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime.rs) · [realtime-refused-handshake test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/realtime-refused-handshake-e2e.test.ts) · [realtime-close test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/realtime-close-e2e.test.ts) · [realtime-model-echo test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/realtime-model-echo-e2e.test.ts)
- Clever JVM — [LlmRealtimeSocket](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtimeSocket.java) · [LlmRealtimeWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtimeWire.java) · [LlmRealtime](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtime.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1616)
- Controlled fixtures — [WebSocket LlmRealtimeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java) · [WebSocket LlmRealtimeSocketTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeSocketTest.java)

### W04

**Azure Realtime negotiation** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445) · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever selects a dated deployment route or the Azure v1 model query and uses a resource key or Entra exchange. Compare request query, beta selection, registration changes and denial timing against the configured AISIX key.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [realtime.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime.rs) · [endpoint.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-azure-openai/src/endpoint.rs) · [azure-openai-realtime-jobs test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/azure-openai-realtime-jobs-e2e.test.ts)
- Clever JVM — [LlmRealtime](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtime.java) · [AzureOpenAi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AzureOpenAi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1616)
- Controlled fixtures — [WebSocket LlmRealtimeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java) · [Unit AzureOpenAiTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiTest.java)

### W05

**Fun-ASR task and duration** · Unverified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445) · [#446](https://github.com/funky-eyes/clever/issues/446)

Compare task start, continue and finish events, binary audio transport, transcript delivery and provider-reported duration on error or disconnect. Duration pricing and text inspection are separate decisions.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [fun_asr.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime/fun_asr.rs) · [fun-asr test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/fun-asr-e2e.test.ts)
- Clever JVM — [LlmFunAsr](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmFunAsr.java) · [LlmFunAsrWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmFunAsrWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1630)
- Controlled fixtures — [WebSocket LlmRealtimeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java) · [Unit LlmRealtimeWireTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeWireTest.java)

### W06

**URL rewrites before typed dispatch** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450) · [#449](https://github.com/funky-eyes/clever/issues/449)

**[Later evidence](evidence.md)**

- [PR 549 · LlmUrlRewrites.java](https://github.com/funky-eyes/clever/blob/efb2d265efc6d69bc3ca4c89996b6e82d63a8079/core/src/main/java/icu/funkye/clever/llm/LlmUrlRewrites.java) A startup option now maps canonical paths on selected transport hosts to ten allowlisted typed operations or a registered mount. The first matching rule wins. Compare host specificity, anchor syntax and reserved path precedence before translating an AISIX route.
- [PR 549 · LlmUrlRewritesTest.java](https://github.com/funky-eyes/clever/blob/efb2d265efc6d69bc3ca4c89996b6e82d63a8079/core/src/test/java/icu/funkye/clever/llm/LlmUrlRewritesTest.java) Controlled tests require the effective path before snapshot and plugin selection, registered targets with compatible methods, bounded mount expansions and preservation of the original transport identity. Deployment proxy behavior still requires verification.
- [PR 549 · LlmPassthroughHttpTest.java](https://github.com/funky-eyes/clever/blob/efb2d265efc6d69bc3ca4c89996b6e82d63a8079/core/src/test/java/icu/funkye/clever/llm/LlmPassthroughHttpTest.java) The controlled HTTP fixture checks mounted path capture, inherited grants and method handling. A host rewrite cannot turn a client-provided URL into an upstream or create a new grant. Verify the intended passthrough precedence and revoked permissions on every replica.
- [PR 549 · LlmUrlRewrites.java](https://github.com/funky-eyes/clever/blob/4e431c9ba59579dc2909721efdd7c322e862158d/core/src/main/java/icu/funkye/clever/llm/LlmUrlRewrites.java) Keep the original request method, query, body and transport identity. Canonical aliases cannot replace registered routes, WebSockets, management or arbitrary external destinations. Restricted mounts keep their own grant and query policies. Distinguish this from AISIX host precedence.
- [PR 549 · LlmUrlRewritesTest.java](https://github.com/funky-eyes/clever/blob/4e431c9ba59579dc2909721efdd7c322e862158d/core/src/test/java/icu/funkye/clever/llm/LlmUrlRewritesTest.java) Check ordered matching, one-label wildcards, registered route precedence and failed startup for invalid rules. Before deployment, verify the reverse proxy preserves the intended authority and all replicas use the same configuration.

**Pinned comparison**

AISIX can rewrite a URL before host and typed routing. Clever's LLM registration has no equivalent pre-routing rewrite stage. Resolve rewritten paths and precedence explicitly when converting a route.

**0.4.0 review · Close gap.** List required rewrite rules and test precedence before switching. A simple mount cannot represent all pre-routing rewrites.

- AISIX OSS — [lib.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs) · [rewrite.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/rewrite.rs) · [url-rewrite-routing test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/url-rewrite-routing-e2e.test.ts)
- Clever JVM — [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [LlmPassthroughMatch](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPassthroughMatch.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1649)
- Controlled fixtures — [HTTP LlmPassthroughHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmPassthroughHttpTest.java)

### W07

**Host priority over typed paths** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450) · [#449](https://github.com/funky-eyes/clever/issues/449)

**[Later evidence](evidence.md)**

- [PR 549 · LlmUrlRewrites.java](https://github.com/funky-eyes/clever/blob/efb2d265efc6d69bc3ca4c89996b6e82d63a8079/core/src/main/java/icu/funkye/clever/llm/LlmUrlRewrites.java) A startup option now maps canonical paths on selected transport hosts to ten allowlisted typed operations or a registered mount. The first matching rule wins. Compare host specificity, anchor syntax and reserved path precedence before translating an AISIX route.
- [PR 549 · LlmUrlRewritesTest.java](https://github.com/funky-eyes/clever/blob/efb2d265efc6d69bc3ca4c89996b6e82d63a8079/core/src/test/java/icu/funkye/clever/llm/LlmUrlRewritesTest.java) Controlled tests require the effective path before snapshot and plugin selection, registered targets with compatible methods, bounded mount expansions and preservation of the original transport identity. Deployment proxy behavior still requires verification.
- [PR 549 · LlmPassthroughHttpTest.java](https://github.com/funky-eyes/clever/blob/efb2d265efc6d69bc3ca4c89996b6e82d63a8079/core/src/test/java/icu/funkye/clever/llm/LlmPassthroughHttpTest.java) The controlled HTTP fixture checks mounted path capture, inherited grants and method handling. A host rewrite cannot turn a client-provided URL into an upstream or create a new grant. Verify the intended passthrough precedence and revoked permissions on every replica.
- [PR 549 · LlmUrlRewrites.java](https://github.com/funky-eyes/clever/blob/4e431c9ba59579dc2909721efdd7c322e862158d/core/src/main/java/icu/funkye/clever/llm/LlmUrlRewrites.java) Keep the original request method, query, body and transport identity. Canonical aliases cannot replace registered routes, WebSockets, management or arbitrary external destinations. Restricted mounts keep their own grant and query policies. Distinguish this from AISIX host precedence.
- [PR 549 · LlmUrlRewritesTest.java](https://github.com/funky-eyes/clever/blob/4e431c9ba59579dc2909721efdd7c322e862158d/core/src/test/java/icu/funkye/clever/llm/LlmUrlRewritesTest.java) Check ordered matching, one-label wildcards, registered route precedence and failed startup for invalid rules. Before deployment, verify the reverse proxy preserves the intended authority and all replicas use the same configuration.

**Pinned comparison**

A matching AISIX passthrough host can override typed routes, including selected Gemini paths. Clever gives built-in and reserved paths precedence and considers mounted aliases at fallback.

**0.4.0 review · Retain design.** Keep one caller credential and reserved route precedence. Translate method, mount, identity and grants explicitly.

- AISIX OSS — [lib.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs) · [passthrough_route.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/passthrough_route.rs) · [passthrough-route test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-route-e2e.test.ts)
- Clever JVM — [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [LlmPassthroughMatch](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPassthroughMatch.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1649)
- Controlled fixtures — [HTTP LlmPassthroughHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmPassthroughHttpTest.java)

### W08

**Fixed method and alias** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 549 · LlmUrlRewrites.java](https://github.com/funky-eyes/clever/blob/efb2d265efc6d69bc3ca4c89996b6e82d63a8079/core/src/main/java/icu/funkye/clever/llm/LlmUrlRewrites.java) A startup option now maps canonical paths on selected transport hosts to ten allowlisted typed operations or a registered mount. The first matching rule wins. Compare host specificity, anchor syntax and reserved path precedence before translating an AISIX route.
- [PR 549 · LlmPassthroughHttpTest.java](https://github.com/funky-eyes/clever/blob/efb2d265efc6d69bc3ca4c89996b6e82d63a8079/core/src/test/java/icu/funkye/clever/llm/LlmPassthroughHttpTest.java) The controlled HTTP fixture checks mounted path capture, inherited grants and method handling. A host rewrite cannot turn a client-provided URL into an upstream or create a new grant. Verify the intended passthrough precedence and revoked permissions on every replica.
- [PR 549 · LlmUrlRewrites.java](https://github.com/funky-eyes/clever/blob/4e431c9ba59579dc2909721efdd7c322e862158d/core/src/main/java/icu/funkye/clever/llm/LlmUrlRewrites.java) Keep the original request method, query, body and transport identity. Canonical aliases cannot replace registered routes, WebSockets, management or arbitrary external destinations. Restricted mounts keep their own grant and query policies. Distinguish this from AISIX host precedence.

**Pinned comparison**

Clever exposes a fixed passthrough alias for one registered HTTP operation and supports GET, POST, PUT, PATCH or DELETE. The pinned AISIX router uses passthrough route matching. Translate the host, path prefix and method together.

**0.4.0 review · Retain design.** Keep one caller credential and reserved route precedence. Translate method, mount, identity and grants explicitly.

- AISIX OSS — [passthrough_route.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/passthrough_route.rs) · [passthrough_route.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/passthrough_route.rs) · [passthrough-route test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-route-e2e.test.ts)
- Clever JVM — [LlmPassthrough](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPassthrough.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1636)
- Controlled fixtures — [HTTP LlmPassthroughHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmPassthroughHttpTest.java) · [Runtime smoke_llm_passthrough.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_passthrough.py)

### W09

**Passthrough authentication and ACLs** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450) · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX exposes route-level identity and credential modes, anonymous key selection and source networks. Clever uses a granted alias and a managed compatible bearer provider. Rebuild caller authorization and quota scope instead of copying route credentials.

**0.4.0 review · Retain design.** Keep one caller credential and reserved route precedence. Translate method, mount, identity and grants explicitly.

- AISIX OSS — [passthrough_route.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/passthrough_route.rs) · [passthrough_route.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/passthrough_route.rs) · [passthrough-model-acl test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-model-acl-e2e.test.ts) · [passthrough-model-rate-limit test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-model-rate-limit-e2e.test.ts)
- Clever JVM — [LlmPassthrough](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPassthrough.java) · [LlmPassthroughWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPassthroughWire.java) · [LlmCallerAccess](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1636)
- Controlled fixtures — [HTTP LlmPassthroughHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmPassthroughHttpTest.java)

### W10

**Redirect and header handling** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Compare retained query parameters, path suffixes, selected headers, redirects and response forwarding. Check the longest matching prefix and host-qualified precedence under the caller's grants.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [passthrough_route.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/passthrough_route.rs) · [passthrough-redirect-boundary test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-redirect-boundary-e2e.test.ts) · [passthrough-route test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-route-e2e.test.ts)
- Clever JVM — [LlmPassthroughWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPassthroughWire.java) · [LlmPassthroughMatch](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPassthroughMatch.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1649)
- Controlled fixtures — [HTTP LlmPassthroughHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmPassthroughHttpTest.java) · [Runtime smoke_llm_passthrough.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_passthrough.py)

### W11

**Buffered passthrough metering** · Unverified · P1 · [#446](https://github.com/funky-eyes/clever/issues/446) · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever opts a selected operation into a bounded JSON parser for usage while retaining the byte relay. Compare payload truncation, model mapping, billed units, unsupported media types and failed responses.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [passthrough_route.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/passthrough_route.rs) · [passthrough-rerank-dashscope-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-rerank-dashscope-usage-e2e.test.ts) · [passthrough-usage-dimensions test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/passthrough-usage-dimensions-e2e.test.ts) · [token-usage-passthrough test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/token-usage-passthrough-e2e.test.ts)
- Clever JVM — [LlmPassthroughUsage](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPassthroughUsage.java) · [LlmPassthroughWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmPassthroughWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1667)
- Controlled fixtures — [HTTP LlmPassthroughHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmPassthroughHttpTest.java) · [Runtime smoke_llm_passthrough.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_passthrough.py)

### W12

**Gemini v1 shorthand** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiApi.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) The additional v1beta1 publisher route accepts a Google model action scoped to project and location. It rechecks publisher eligibility on cache hits and before dispatch. The separate v1 shorthand remains a documented difference.
- [PR 546 · VertexLlmTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/VertexLlmTest.java) The controlled HTTP fixture checks project and location mismatches, streaming and usage. Validate the actual model, project permission and SDK URL construction before switching a client.

**Pinned comparison**

Clever additionally registers the v1 model-action path. AISIX's typed Gemini entries use the short beta route and Vertex publisher route. Client URL selection changes which parser sees the request.

**0.4.0 review · Retain design.** Keep the separately authorized Clever extension and test the older request form. Flag clients that expect the AISIX rejection or absence.

- AISIX OSS — [lib.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs) · [gemini.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/gemini.rs) · [gemini-content test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-content-e2e.test.ts)
- Clever JVM — [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [GeminiGenerateContent](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GeminiGenerateContent.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1581)
- Controlled fixtures — [HTTP GeminiGenerateHttpContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/GeminiGenerateHttpContractTest.java)

### W13

**Own request explanations** · Difference · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

Clever can expose an own-request explanation endpoint when a usage store is present. No same-path handler appears in the pinned AISIX typed router. Verify ownership and retained diagnostics before enabling application links.

**0.4.0 review · Retain design.** Keep the separately authorized Clever extension and test the older request form. Flag clients that expect the AISIX rejection or absence.

- AISIX OSS — [lib.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs) · [request_id.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/request_id.rs) · [client-request-id test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/client-request-id-e2e.test.ts)
- Clever JVM — [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [LlmRequestExplanation](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRequestExplanation.java) · [LlmAsyncExplanationLookup](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmAsyncExplanationLookup.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1098)
- Controlled fixtures — [Unit LlmAsyncExplanationLookupTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAsyncExplanationLookupTest.java) · [HTTP LlmSecurityAuditHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSecurityAuditHttpTest.java)
