# Provider, video and Headroom evidence for 0.4.0

This source comparison supports #443, #450 and #444. The snapshots are [AISIX OSS 3061a56](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3) and [Clever fcf36c044](https://github.com/funky-eyes/clever/tree/fcf36c044b72f229c039e159432e1573790f9f3b). Each test reference identifies an existing fixture. This review did not run either implementation or contact a live provider or Headroom deployment. The findings apply only to these snapshots.

## Changes after the pinned comparison

Use [#450](https://github.com/funky-eyes/clever/issues/450) for the provider and video rows and [#444](https://github.com/funky-eyes/clever/issues/444) for Headroom. Both are P1. The labels describe the specific comparison at the pinned revisions. Verified means agreement on the stated behavior in source or fixture expectations. Runtime interoperability remains unverified.

The following regressions have separate Clever unit and loopback HTTP evidence in this tree.

The [translated Chat formats](llm-registry.md#structured-output) follow the pinned [Gemini conversion](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/gemini/request.rs#L603-L625) and [Converse conversion](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-bedrock/src/bridge.rs#L3574-L3618) for selected targets. [The Claude cases](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/provider-structured-output-e2e.test.ts#L297-L368) require Messages for a buffered response and Converse for streaming. Clever also rejects otherwise plausible Bedrock Converse or Anthropic Chat replies carrying a non-null error. [Vertex HTTP](../core/src/test/java/icu/funkye/clever/llm/VertexLlmTest.java) and [Bedrock HTTP](../core/src/test/java/icu/funkye/clever/llm/BedrockBatchHttpTest.java) cover JSON and SSE. The Bedrock fixture also exercises [Titan input splitting](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-bedrock/src/bridge.rs#L1353-L1400). Clever puts each signed call through admission and settlement and limits the request to nine physical attempts. This does not establish live supplier compatibility.

- Rows 2 and 5. A non-null top-level error invalidates an otherwise valid count or decision. An explicit null is allowed. Both Decisions entry points dispatch to the same provider route. The [count test](../core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java) and [decision test](../core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsHttpTest.java) check HTTP 502, sanitized details and unsuccessful metered attempts.
- Row 5. [SystemOneTest](../core/src/test/java/icu/funkye/clever/llm/SystemOneTest.java) and [OpenAiDecisionsHttpTest](../core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsHttpTest.java) now cover native TypeSafe, Microsoft Foundry and OpenRouter System One targets for both caller routes. The [pinned conversion](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/decisions_convert.rs#L547-L651) uses position keys for unnamed or repeated questions. Clever restores typed choice values and enforces complete answers and reported usage. Requests are text only. Foundry registrations use the resource origin. OpenRouter is restricted to its documented API prefix.
- Row 7. Foundry Cohere now requests the caller's float or Base64 encoding natively. The [pinned bridge](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-azure-openai/src/cohere.rs#L51-L164) also resolves an optional one-element `embedding_types` array. Clever rejects conflicting options, non-text inputs and unsupported targets before dispatch. [HTTP tests](../core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java) verify exact wire selection and failed-attempt accounting. The 96-text limit and default `search_document` remain.
- Row 7. Clever rejects any top-level error member, even null, before projecting native embeddings. This applies the existing Clever embedding rule. [Codec tests](../core/src/test/java/icu/funkye/clever/llm/OpenAiEmbeddingsTest.java) cover Vertex, Bedrock Titan, Bedrock Cohere and Azure Cohere. [Gateway HTTP fixtures](../core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java) cover both Cohere routes.
- Row 4. The [Azure fixture](../core/src/test/java/icu/funkye/clever/llm/AzureOpenAiResponsesTest.java) now exercises explicit stateless native dispatch to `/openai/v1/responses`, with JSON and SSE function calls, API key and Entra authentication, denial on key rotation during exchange and usage settlement. Default automatic routing retains Azure Chat. Stored continuation and encrypted reasoning parity remain outside this evidence.
- Row 11. [Zhipu submission and polling](../core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) both map `PROCESSING` to `in_progress`. All four adapters reject contradictory non-null top-level errors on a queued, active or completed result.
- Row 12. [Runway HTTP coverage](llm-provider-matrix.md#who-can-download-a-completed-video) includes a throttled task, an unknown state, a subsequent successful poll and two uncertain submission outcomes. The latter retain request quota after dispatch. Live provider charges remain unverified.
- Row 13. [The content route](../core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) can return HTTP 302 when an operator explicitly permits an exact HTTPS origin already trusted for that adapter. It rechecks the grant, provider and credential after polling. It keeps the bounded MP4 proxy as the default. [Loopback tests](../core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) cover Wan, Seedance, Runway and Zhipu in both modes. See [operator controls](CONFIGURATION.md#video-asset-delivery).
- Row 15. The [initial compression request](../core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTranscript.java) now includes eligible text, structural identifiers, names and placeholders. It omits protected message text and tool arguments. [Projection cases](../core/src/test/java/icu/funkye/clever/llm/LlmHeadroomTranscriptTest.java) and [CCR HTTP cases](../core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) check this boundary. The response relay can still include model-generated content and arguments. Configure a trusted recipient.
- Rows 14, 16, 17 and 19. The [current Headroom comparison](llm-aisix-parity.md#headroom-compression-and-ccr) covers optional per-turn routing keys, marker-free stored Responses compression, opt-in retrieval on two Responses bridges, opt-in usage totals and separate provider attempt timers within the request deadline. The rows below retain the original pinned snapshots.

The [historical mapping](llm-aisix-matrix/previous.md) preserves each numbered finding. Use the [provider and video checks](llm-aisix-matrix/checks-1-baseline.md#p01), [Headroom checks](llm-aisix-matrix/checks-1-baseline.md#p14) and [revision log](llm-aisix-matrix/evidence.md) to identify follow-up evidence and remaining work.

## Provider and protocol checks

This matrix describes the current tree against the pinned AISIX cases. The numbered findings below it preserve the original comparison. A linked fixture identifies a reproducible check. Live accounts, prices, provider retention and model availability remain unverified here.

| Operation and AISIX case | Current Clever scope | Evidence and limits |
| --- | --- | --- |
| [Azure native Responses](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-azure-native-e2e.test.ts#L267-L332) | Native stateless JSON/SSE, deployment in `model`, declared functions, effort, inline and downloaded images. The default Azure automatic surface uses Chat. | [Azure HTTP](../core/src/test/java/icu/funkye/clever/llm/AzureOpenAiResponsesTest.java), [TLS image fetch](../core/src/test/java/icu/funkye/clever/upstream/ApacheRemoteMediaClientTest.java), [SDK script](../scripts/smoke_llm_azure.py). The [request parser](../core/src/main/java/icu/funkye/clever/llm/OpenAiResponses.java) consumes client metadata, prompt cache keys and encrypted-reasoning inclusion hints locally. Native Lite tools require the official OpenAI origin. Azure stored continuation and encrypted history replay are unsupported. |
| [Chat media](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-media-parts-native-providers-e2e.test.ts#L356-L452), [Messages](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-cross-provider-extras-e2e.test.ts#L106-L121) and [Gemini](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-native-e2e.test.ts#L222-L275) | OpenAI-compatible and Azure Chat accept separate audio aliases. Native Anthropic and translated Messages have distinct option sets. Native Google generation preserves multiple candidates and thought signatures. | [Protocol matrix](llm-protocol-matrix.md#other-exercised-paths) and [media contracts](llm-responses-contract.md#media-contracts). Gemini translated through Chat accepts one candidate and excludes media and thought signatures. |
| [Embeddings](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/embeddings-native-providers-e2e.test.ts#L105-L168) and [rerank](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/rerank-e2e.test.ts#L209-L331) | [Embeddings](../core/src/main/java/icu/funkye/clever/llm/OpenAiEmbeddings.java) accept text and homogeneous token arrays, subject to the selected provider. [Azure Cohere](../core/src/main/java/icu/funkye/clever/llm/AzureCohere.java) accepts up to 96 texts and requests the selected float or Base64 encoding upstream. | [Rerank](../core/src/main/java/icu/funkye/clever/llm/OpenAiRerank.java) accepts text documents and Jina text objects. Image documents and multimodal embedding parts are outside these contracts. [Foundry and Bedrock fixtures](../core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java). |
| [System One and Decisions](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/decisions-e2e.test.ts#L460-L512) | Both caller formats can reach an OpenAI Decisions target or a text-only System One target on TypeSafe, Microsoft Foundry or OpenRouter. | [Translation and error checks](../core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsHttpTest.java). Review [System One conversion](../core/src/main/java/icu/funkye/clever/llm/SystemOne.java) before migrating question keys and typed answers. |
| [Audio streams](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-stream-relay-e2e.test.ts#L160-L262) and [Files, Batch and fine-tuning](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts#L263-L384) | Azure and compatible audio routes cover streamed transcription, binary speech and cancellation. Job access requires a current grant for a team-owned handle. | [Azure media](../core/src/test/java/icu/funkye/clever/llm/AzureOpenAiMediaContractTest.java) and [Azure jobs](../core/src/test/java/icu/funkye/clever/llm/AzureOpenAiJobsContractTest.java). Azure Batch accepts text Chat and excludes Embeddings. See [job limits](llm-provider-matrix.md). |
| [Video providers](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-providers-e2e.test.ts#L310-L406) | Zhipu, Runway, Wan and Seedance support text prompts, status and guarded content. The proxy keeps URLs private by default. Direct redirects require operator approval. | [HTTP and ownership](../core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java), [Runway codec](../core/src/test/java/icu/funkye/clever/llm/RunwayVideoWireTest.java) and [SDK script](../scripts/smoke_llm_video_jobs.py). Unknown Runway states are rejected. [The retired Sora route](llm-provider-matrix.md) is excluded. |

### 1. Anthropic token counting

**Confirmed difference**

Use an `anthropic` Chat alias and `POST /v1/messages/count_tokens`. The Clever beta fixture uses `?beta=true` for thinking history.

Both send the count request separately. AISIX emits zero-token usage events. Clever records a `COUNT` attempt with null billed token counts even when the response reports 17 input tokens. Exclude this number from generated-token totals.

The same provider payload and invoice have not been reconciled across the gateways.

- **AISIX** [count_tokens.rs 35-49](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/count_tokens.rs#L35-L49) · [count_tokens.rs 162-195](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/count_tokens.rs#L162-L195) · [anthropic-count-tokens-e2e.test.ts 127-138](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/anthropic-count-tokens-e2e.test.ts#L127-L138)
- **Clever** [OpenAiApi.java 305-306](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L305-L306) · [OpenAiChatAdapter.java 884-931](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java#L884-L931) · [AnthropicMessages.java 111-121](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/AnthropicMessages.java#L111-L121)
- **Clever fixtures** [LlmProtocolMatrixHttpTest#countsNativeBetaHistoryButRejectsItOnStableAndChatRoutes 128-164](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java#L128-L164)

### 2. Mixed count and error in a 200 response

**Confirmed difference**

Use the same count route. A synthetic response of `{"input_tokens":17,"error":{"type":"api_error","message":"private"}}` is sufficient.

AISIX checks for an in-band failure before marking a target healthy. Clever at the pinned revision extracts the integer and reports success. The test fixture covers malformed counts and unknown fields but omits this combination.

Source finding. Verify HTTP status, sanitized error body, request count and recorded outcome before claiming a fix. Do not infer identical status translation across gateways.

- **AISIX** [count_tokens.rs 1018-1031](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/count_tokens.rs#L1018-L1031) · [bridge.rs 1043-1056](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/bridge.rs#L1043-L1056) · [bridge.rs 1096-1106](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/bridge.rs#L1096-L1106) · [wire.rs 2201-2212](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-anthropic/src/wire.rs#L2201-L2212)
- **Clever** [AnthropicMessages.java 115-121](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/AnthropicMessages.java#L115-L121) · [OpenAiChatAdapter.java 924-931](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java#L924-L931) · [OpenAiChatAdapter.java 814-828](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java#L814-L828)
- **Clever fixtures** [AnthropicMessagesTest#tokenCountUsesItsOwnRequestAndResponseShapes 20-45](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/AnthropicMessagesTest.java#L20-L45) · [LlmProtocolMatrixHttpTest#respond 176-195](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java#L176-L195)

### 3. Native Responses error handling

**Unverified**

Choose adapter `openai`, capability `responses`, and `POST /v1/responses`. Check both JSON and `stream=true`.

Clever rejects a non-null `error` on a completed response and on the outer completion event. A null error remains valid. The SSE failure frame carries `upstream_error` and no successful terminal usage. A genuine `response.failed` uses a sanitized failure. The AISIX helpers explicitly classify `error`, `response.failed` and a failed response object.

The cited AISIX classifiers alone do not establish what every adapter does with contradictory completed envelopes.

- **AISIX** [responses.rs 3515-3544](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses.rs#L3515-L3544)
- **Clever** [OpenAiResponses.java 309-337](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiResponses.java#L309-L337) · [OpenAiResponses.java 388-392](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiResponses.java#L388-L392) · [OpenAiResponseEvents.java 71-92](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiResponseEvents.java#L71-L92) · [OpenAiResponseEvents.java 375-388](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiResponseEvents.java#L375-L388)
- **Clever fixtures** [OpenAiResponsesTest#aCompletedResponseCarryingAnErrorIsNotASuccess 204-265](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesTest.java#L204-L265) · [OpenAiResponsesNativeLiteTest#sendsOriginalValidatedDeclarationsAndValidatesNativeToolOutputOverHttp 193-280](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesNativeLiteTest.java#L193-L280) · [OpenAiResponsesNativeLiteTest#relaysModernNativeFunctionEventsOverHttpAndSanitizesUnknownEvents 425-501](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesNativeLiteTest.java#L425-L501)

### 4. Azure Responses dispatch

**Confirmed difference**

For a Clever `azure-openai` target use `responses_bridge` or `responses_auto`. Configure a deployment, base URL and Azure API version.

The AISIX Azure fixture sends native calls to `/openai/v1/responses`. Clever permits a native Responses surface only on `openai`. Its Azure bridge fixture uses `/openai/deployments/deployment/chat/completions?api-version=2024-10-21`.

A passing bridge fixture cannot establish native encrypted reasoning or native Azure continuation support.

- **AISIX** [responses.rs 1365-1370](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses.rs#L1365-L1370) · [responses-azure-native-e2e.test.ts 200-215](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-azure-native-e2e.test.ts#L200-L215) · [responses-azure-native-e2e.test.ts 250-278](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-azure-native-e2e.test.ts#L250-L278)
- **Clever** [LlmRegistry.java 436-473](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java#L436-L473) · [LlmResponsesSurface.java 37-50](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmResponsesSurface.java#L37-L50) · [OpenAiApi.java 1844-1858](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L1844-L1858)
- **Clever fixtures** [OpenAiResponsesCloudBridgeContractTest#bridgesCloudJsonAndNativeStreamsThroughAuthorizedResponsesAliases 124-170](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesCloudBridgeContractTest.java#L124-L170) · [OpenAiResponsesCloudBridgeContractTest#assertRequest 1045-1053](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesCloudBridgeContractTest.java#L1045-L1053)

### 5. Decisions and System One

**Unverified**

Use capability `decisions` on `openai`. `/v1/systemone` accepts named questions and `state`. `/v1/decisions` accepts ordered questions and `input`.

AISIX can choose TypeSafe, Azure Foundry or OpenRouter System One upstreams, or OpenAI Decisions. Clever converts the public System One format to the Decisions request and sends both formats to the configured `decisions` path. Count the semantic routing classifier as a separate capability.

The Clever evidence cited here covers the codec. Native TypeSafe and Foundry System One dispatch for these public routes has not been established.

- **AISIX** [decisions.rs 54-96](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/decisions.rs#L54-L96) · [decisions.rs 764-788](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/decisions.rs#L764-L788)
- **Clever** [OpenAiApi.java 296-297](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L296-L297) · [LlmRegistry.java 436-481](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java#L436-L481) · [OpenAiDecisions.java 39-73](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiDecisions.java#L39-L73) · [OpenAiChatAdapter.java 718-737](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java#L718-L737)
- **Clever fixtures** [OpenAiDecisionsTest#translatesAllThreeKindsAndMapsAnswersByKeyIncludingReorderedDistributionEntries 34-61](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsTest.java#L34-L61) · [OpenAiDecisionsTest#onlyAnExplicitRefusalCanOmitASystemOneKey 96-111](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsTest.java#L96-L111)

### 6. Cohere reranking on Foundry and Bedrock

**Verified**

AISIX uses `azure-openai` with `azure_cohere=true`. Clever uses `azure-cohere` for Foundry and `bedrock` with `cohere.rerank-v3-5:0` for AWS. Use capability `rerank`.

Both fixtures cover `/providers/cohere/v2/rerank` and `/model/cohere.rerank-v3-5:0/invoke`. Clever permits `priority` on Foundry and rejects it on Bedrock before dispatch. Its fixture checks the Foundry bearer header and Bedrock SigV4 header.

The AISIX fixture also covers Bedrock bearer authorization. The cited Clever test verifies the signed path only. Real identities and model access remain unverified.

- **AISIX** [rerank.rs 490-508](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/rerank.rs#L490-L508) · [cohere-provider-routes-e2e.test.ts 27-82](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cohere-provider-routes-e2e.test.ts#L27-L82) · [cohere-provider-routes-e2e.test.ts 154-165](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cohere-provider-routes-e2e.test.ts#L154-L165)
- **Clever** [AzureCohere.java 11-34](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/AzureCohere.java#L11-L34) · [OpenAiRerank.java 35-42](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiRerank.java#L35-L42) · [BedrockLlm.java 165-175](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/BedrockLlm.java#L165-L175)
- **Clever fixtures** [OpenAiRerankContractTest#validatesRealWireAndScopesBeforeUpstreamAndMetersEveryAdmittedAttempt 70-78](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java#L70-L78) · [OpenAiRerankContractTest#assertCloudAdapters 670-695](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java#L670-L695)

### 7. Foundry embedding encoding

**Confirmed difference**

Use Clever `azure-cohere`, capability `embeddings`, and text `input`. Specify `encoding_format=base64` for a Base64 response.

AISIX selects a native float or Base64 encoding and checks for conflicting parameters. Clever always requests float vectors on this wire, accepts up to 96 text inputs and defaults `input_type` to `search_document`. The HTTP fixture verifies Base64 output to the caller.

Caller output equality cannot establish identical vendor payloads or costs. Semantic cache behavior is outside this fixture.

- **AISIX** [cohere.rs 51-110](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-azure-openai/src/cohere.rs#L51-L110) · [cohere-provider-routes-e2e.test.ts 187-196](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cohere-provider-routes-e2e.test.ts#L187-L196)
- **Clever** [AzureCohere.java 36-72](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/AzureCohere.java#L36-L72) · [OpenAiChatAdapter.java 1434-1463](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java#L1434-L1463)
- **Clever fixtures** [OpenAiRerankContractTest#assertCloudAdapters 697-730](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java#L697-L730)

## Video submission, follow-up and content

### 8. Video providers and task handles

**Confirmed difference**

Register a `video` alias for `alibaba`, `volcengine`, `runwayml` or `zhipuai`. Submit with `POST /v1/videos`. Keep the returned public ID for `GET /v1/videos/{id}`.

AISIX also has an OpenAI video branch. Its signed IDs reference an owner and allow the original key or another key in that team. Clever resolves a team-scoped binding and checks the model, provider, provider version and provider model. The fixture observes 404 for a foreign or raw ID, 403 for a missing grant and 409 after provider rotation. AISIX folds model denial to 404.

Do not transfer public handles between gateways. Live provider inventory and retention policies remain unverified.

- **AISIX** [videos.rs 548-571](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L548-L571) · [videos.rs 2100-2126](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L2100-L2126) · [job_ids.rs 138-145](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/job_ids.rs#L138-L145) · [job_ids.rs 368-388](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/job_ids.rs#L368-L388)
- **Clever** [OpenAiApi.java 248-251](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L248-L251) · [LlmRegistry.java 447-451](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java#L447-L451) · [LlmRegistry.java 494-499](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java#L494-L499) · [OpenAiVideoJobs.java 193-220](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java#L193-L220) · [OpenAiVideoJobs.java 243-271](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java#L243-L271)
- **Clever fixtures** [OpenAiVideoHttpTest#keepsVideoBoundToTheOriginalGrantAndPersistedTerminalState 85-96](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java#L85-L96) · [OpenAiVideoHttpTest#keepsVideoBoundToTheOriginalGrantAndPersistedTerminalState 137-181](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java#L137-L181) · [OpenAiVideoHttpTest#submitsPollsAndDownloadsNativeVideoWithTheOriginalGrant 394-404](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java#L394-L404)

### 9. Wan dimensions

**Confirmed difference**

Choose `alibaba` and `wan2.7-t2v`. A fixture sets `seconds="12"` and `size="1104x832"`.

AISIX maps a supplied pixel size to the DashScope `WIDTH*HEIGHT` parameter and leaves Wan 2.7 tier conversion open. Clever maps this fixture to duration 12, resolution `720P` and ratio `4:3`. Older supported models use a different mapping. Clever adds `X-DashScope-Async` on submission.

The 2.7 example is codec evidence. The loopback provider uses a different model. Vendor acceptance of these dimensions remains unverified.

- **AISIX** [videos.rs 317-346](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L317-L346) · [videos.rs 659-669](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L659-L669)
- **Clever** [WanVideoWire.java 16-50](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/WanVideoWire.java#L16-L50) · [WanVideoWire.java 65-78](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/WanVideoWire.java#L65-L78) · [WanVideoWire.java 94-116](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/WanVideoWire.java#L94-L116)
- **Clever fixtures** [OpenAiVideoHttpTest#usesDocumentedWanAndSeedancePixelDimensionsAndPerModelLimits 437-457](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java#L437-L457)

### 10. Seedance dimensions and state

**Confirmed difference**

Choose `volcengine` with `doubao-seedance-2-5-260628` and test `3840x2160` at 25 seconds. Confirm the model family before selecting the resolution.

AISIX validates the size syntax then omits it from the Ark payload. Clever sends `resolution` and `ratio` from a fixed mapping and rejects the 4k fixture on the flash variant. A successful poll must match the task ID and supply an asset URL.

The 2.5 mapping is a codec fixture. Confirm deployment-specific limits and output availability with the service.

- **AISIX** [videos.rs 407-437](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L407-L437) · [videos.rs 804-832](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L804-L832)
- **Clever** [SeedanceVideoWire.java 15-43](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/SeedanceVideoWire.java#L15-L43) · [SeedanceVideoWire.java 52-68](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/SeedanceVideoWire.java#L52-L68) · [SeedanceVideoWire.java 82-96](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/SeedanceVideoWire.java#L82-L96) · [SeedanceVideoWire.java 116-128](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/SeedanceVideoWire.java#L116-L128)
- **Clever fixtures** [OpenAiVideoHttpTest#usesDocumentedWanAndSeedancePixelDimensionsAndPerModelLimits 459-474](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java#L459-L474) · [OpenAiVideoHttpTest#submitsPollsAndDownloadsNativeVideoWithTheOriginalGrant 351-377](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java#L351-L377)

### 11. Zhipu status mapping

**Confirmed difference**

Choose `zhipuai` and `cogvideox-3`. Use the public ID for polling.

AISIX maps `PROCESSING` to `in_progress` even on submit. Clever initially reports `queued`, then `in_progress` when polled. It checks the provider model, request ID and any returned task ID. Its `FAIL` result carries a generic error and remains terminal.

These are caller-visible states in the code and fixtures. The actual vendor queue state and retry time remain unknown.

- **AISIX** [videos.rs 149-158](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L149-L158) · [videos.rs 693-705](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L693-L705)
- **Clever** [OpenAiVideoWire.java 93-101](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoWire.java#L93-L101) · [OpenAiVideoWire.java 123-150](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoWire.java#L123-L150) · [OpenAiVideoJobs.java 269-271](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java#L269-L271)
- **Clever fixtures** [OpenAiVideoJobsTest#projectsOnlyAnObservationCorrelatedToThePinnedProviderJob 103-129](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoJobsTest.java#L103-L129) · [OpenAiVideoHttpTest#keepsVideoBoundToTheOriginalGrantAndPersistedTerminalState 137-181](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java#L137-L181)

### 12. Runway task status

**Confirmed difference**

Use `runwayml` and `gen4.5`, `veo3.1` or `veo3.1_fast`. Both calls use `X-Runway-Version` set to `2024-11-06`.

Both gateways map `PENDING` and `THROTTLED` to `queued`. AISIX maps an unknown status string to `failed`. Clever rejects it as an invalid provider reply and requires an output URL on `SUCCEEDED`.

The Clever fixture exercises the codec and header construction. Actual Runway generation, throttling and delivery have not been verified.

- **AISIX** [videos.rs 116-122](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L116-L122) · [videos.rs 174-187](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L174-L187) · [videos.rs 659-669](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L659-L669)
- **Clever** [RunwayVideoWire.java 15-42](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/RunwayVideoWire.java#L15-L42) · [RunwayVideoWire.java 55-93](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/RunwayVideoWire.java#L55-L93)
- **Clever fixtures** [RunwayVideoWireTest#usesDocumentedGenAndVeoLimitsAndVersionedBearerOnBothCalls 18-55](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/RunwayVideoWireTest.java#L18-L55) · [RunwayVideoWireTest#onlyProjectsKnownStatesForTheSelectedTask 57-86](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/RunwayVideoWireTest.java#L57-L86)

### 13. Video content delivery

**Confirmed difference**

Request `/v1/videos/{id}/content?variant=video`. Configure exact HTTPS origins in `CLEVER_LLM_VIDEO_ASSET_ORIGINS`. Seedance has no built-in asset origin in this revision.

AISIX redirects the four signed-URL providers with HTTP 302 and a Location header. Clever rechecks the binding and proxies MP4 bytes with HTTP 200. The loopback fixture rejects an HTTP downgrade and a redirect with 502. The asset request carries an MP4 Accept header and no provider credential.

Test approved asset origins and expiry before rollout. A returned signed URL may expire independently of the job handle.

- **AISIX** [videos.rs 918-937](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L918-L937) · [videos.rs 2273-2296](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L2273-L2296)
- **Clever** [OpenAiVideoJobs.java 69-72](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java#L69-L72) · [OpenAiVideoJobs.java 99-103](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java#L99-L103) · [OpenAiVideoJobs.java 296-329](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java#L296-L329) · [OpenAiVideoWire.java 163-198](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoWire.java#L163-L198) · [OpenAiVideoWire.java 209-236](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoWire.java#L209-L236)
- **Clever fixtures** [OpenAiVideoHttpTest#submitsPollsAndDownloadsNativeVideoWithTheOriginalGrant 276-285](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java#L276-L285) · [OpenAiVideoHttpTest#submitsPollsAndDownloadsNativeVideoWithTheOriginalGrant 367-404](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java#L367-L404)

## Headroom compression and CCR

### 14. Configuration and affinity

**Confirmed difference**

AISIX attaches an input guardrail of kind `headroom`. Clever uses `PUT /teams/{team}/llm/models/{id}/chat-policy` with a `headroom` object. Set `api_base`, `timeout_ms`, `fail_open` and `ccr_retrieval` explicitly. Map `api_key` to `credential`.

AISIX defaults `ccr_retrieval` to true. Clever defaults it to false. Both use `/v1/compress` and `/v1/compress/response`. Clever limits the timeout to 1–60,000 ms. Changing a credentialed endpoint requires an explicit replacement or clear.

A session affinity flag does not demonstrate replica affinity. Verify both halves reach the same Headroom instance before enabling retrieval.

- **AISIX** [guardrail.rs 1102-1119](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs#L1102-L1119) · [guardrail.schema.json 1942-1950](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L1942-L1950) · [headroom.rs 69-87](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom.rs#L69-L87) · [headroom-e2e.test.ts 114-123](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts#L114-L123)
- **Clever** [LlmManagementApi.java 1044-1047](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmManagementApi.java#L1044-L1047) · [LlmManagementApi.java 1295-1317](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmManagementApi.java#L1295-L1317) · [LlmHeadroom.java 31-78](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java#L31-L78) · [LlmHeadroom.java 148-158](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java#L148-L158) · [LlmHeadroomTranscript.java 100-113](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTranscript.java#L100-L113)
- **Clever fixtures** [LlmHeadroomHttpTest#exercise 418-435](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomHttpTest.java#L418-L435) · [LlmHeadroomContinuationHttpTest#Gateway 801-815](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java#L801-L815) · [LlmHeadroomContinuationHttpTest#redrivesWithEachWireAndBillsTheTwoCallsIndependently 66-87](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java#L66-L87)

### 15. What the compressor receives

**Confirmed difference**

Send a Chat history with an older compressible user message, system instruction, tool call, most recent tool result and latest user message. Inspect the initial `/v1/compress` request and the provider request separately.

AISIX replaces protected strings with placeholders, clears tool arguments and restores eligible text into the sidecar payload. At this Clever revision the original history is sent when eligible slots exist. Only eligible slots can be changed on the way back. Protected instructions and recent tool results can therefore reach the sidecar even if they cannot be compressed.

Treat the sidecar as a recipient of the full validated history at this revision. The existing Clever fixture checks selected fields and provider preservation. It lacks assertions that protected strings are absent from the initial compression request. Relay replies are separate.

- **AISIX** [transcript.rs 126-169](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom/transcript.rs#L126-L169) · [transcript.rs 515-538](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom/transcript.rs#L515-L538) · [transcript.rs 689-703](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom/transcript.rs#L689-L703) · [headroom-e2e.test.ts 872-891](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts#L872-L891)
- **Clever** [LlmHeadroom.java 124-131](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java#L124-L131) · [LlmHeadroomTranscript.java 41-96](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTranscript.java#L41-L96) · [LlmHeadroomTranscript.java 100-142](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTranscript.java#L100-L142)
- **Clever fixtures** [LlmHeadroomHttpTest#guardsAndProjectsOnlyEarlierTextForJsonAndSseAndFencesStalePolicies 62-76](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomHttpTest.java#L62-L76) · [LlmHeadroomHttpTest#exercise 424-448](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomHttpTest.java#L424-L448) · [LlmHeadroomTranscriptTest#responsesKeepsBothRecentParallelOutputsWhenProjectingTheChatView 63-90](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomTranscriptTest.java#L63-L90)

### 16. Retrieval eligibility

**Confirmed difference**

Set `ccr_retrieval=true` on a buffered compatible Chat, native Anthropic Messages without beta options, or native stateless Responses request. For Responses with tools set `parallel_tool_calls=false`.

Both exclude streaming requests from retrieval. The Clever fixture still compresses eligible SSE history without markers and sends one provider request. The AISIX fixture also exercises bridged Responses continuations. Clever gates Responses retrieval on a native target and excludes `responses_state` and media-bearing Responses from compression.

Do not use a successful native continuation to infer support on a translated route. The stateful exclusion here is a source check.

- **AISIX** [headroom.rs 317-341](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom.rs#L317-L341) · [transcript.rs 103-124](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom/transcript.rs#L103-L124) · [headroom-e2e.test.ts 478-499](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts#L478-L499) · [headroom-e2e.test.ts 819-830](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts#L819-L830)
- **Clever** [OpenAiApi.java 481-483](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L481-L483) · [OpenAiApi.java 562-569](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L562-L569) · [OpenAiApi.java 1041-1064](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L1041-L1064) · [LlmHeadroomTurn.java 23-46](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTurn.java#L23-L46)
- **Clever fixtures** [LlmHeadroomContinuationHttpTest#parallelResponsesToolsNeverEnableRetrieval 459-481](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java#L459-L481) · [LlmHeadroomContinuationHttpTest#streamingUsesOneMarkerFreeCallWithRetrievalEnabled 484-511](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java#L484-L511)

### 17. Usage returned to callers

**Confirmed difference**

For a two-round CCR request reconcile the public response with the per-request ledger. Check both attempts using the same Clever request ID.

With 3 retrieval and 7 final output tokens, the AISIX public fixture expects 10. The proxy adds prior usage after the lower-level gateway returns the final provider response. Clever returns 7 and records one request, two attempts and 10 output tokens. Use the ledger to report total provider work.

The fixture counts do not establish supplier billing, cache write prices or reconciliation across replicas.

- **AISIX** [headroom.rs 605-618](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom.rs#L605-L618) · [chat.rs 3648-3662](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L3648-L3662) · [headroom.rs 376-411](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/headroom.rs#L376-L411) · [messages.rs 2002](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/messages.rs#L2002) · [responses.rs 2403](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses.rs#L2403) · [headroom-fixture.ts 134-144](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/harness/headroom-fixture.ts#L134-L144) · [headroom-e2e.test.ts 339-346](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts#L339-L346)
- **Clever** [OpenAiApi.java 1724-1735](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L1724-L1735) · [OpenAiApi.java 1754-1761](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L1754-L1761)
- **Clever fixtures** [LlmHeadroomContinuationHttpTest#redrivesWithEachWireAndBillsTheTwoCallsIndependently 74-113](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java#L74-L113) · [LlmHeadroomContinuationHttpTest#redrivesWithEachWireAndBillsTheTwoCallsIndependently 137-147](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java#L137-L147)

### 18. Application tools and retrieval

**Verified**

Use declared application tools with buffered Chat or native Messages. Keep the retrieval tool name reserved.

Both fixtures replay the retrieval result and let the model plan the application call again. Clever rejects undeclared calls and checks each receipt against the expected retrieval. The mixed-call path is limited to Chat and Messages. Native Responses rejects mixed calls.

Do not execute the deferred application call from the internal provider reply. These fixtures do not run a live tool.

- **AISIX** [headroom.rs 620-652](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom.rs#L620-L652) · [headroom-e2e.test.ts 501-512](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts#L501-L512)
- **Clever** [LlmHeadroomTurn.java 114-145](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTurn.java#L114-L145) · [LlmHeadroomTurn.java 211-262](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTurn.java#L211-L262)
- **Clever fixtures** [LlmHeadroomContinuationHttpTest#replansApplicationCallsOnlyAfterRetrieval 156-193](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java#L156-L193) · [LlmHeadroomContinuationHttpTest#rejectsAnApplicationCallInjectedByTheRelay 266-282](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java#L266-L282) · [LlmHeadroomTurnTest#responsesStillRejectsMixedCalls 164-190](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomTurnTest.java#L164-L190)

### 19. Deadlines and relay failure

**Confirmed difference**

Choose a sidecar `timeout_ms` below the available request budget. Exercise a stalled response after HTTP headers. Use `fail_open=true` only when sending the original validated history is acceptable.

AISIX separates provider deadlines for reversible turns. Clever limits the sidecar by both the configured timeout and remaining request deadline. Initial compression can fall back when enabled. A failed relay withholds the internal response and returns HTTP 502. The fixture checks the Messages error type separately.

The timeout scenarios differ. A live request crossing proxies or a real sidecar may observe a shorter deadline.

- **AISIX** [headroom.rs 232-249](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom.rs#L232-L249) · [headroom.rs 378-391](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom.rs#L378-L391) · [headroom-e2e.test.ts 560-580](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts#L560-L580)
- **Clever** [LlmHeadroom.java 125-158](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java#L125-L158) · [LlmHeadroom.java 170-174](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java#L170-L174) · [OpenAiApi.java 1724-1757](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L1724-L1757)
- **Clever fixtures** [LlmHeadroomHttpTest#requestDeadlineInterruptsAuthorizationBeforeTheLongerCompressionTimeout 326-364](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomHttpTest.java#L326-L364) · [LlmHeadroomContinuationHttpTest#timesOutWhileTheRelayBodyIsStillPending 626-654](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java#L626-L654)

### 20. Throttling and quota admission

**Confirmed difference**

Test an initial provider 429 and a request that exhausts its quota before the next round separately.

The initial provider 429 stops after one call with no relay in both fixtures. The AISIX Chat fixture expects the provider message. Clever excludes private details. The quota fixtures return 429 after one provider call, with `rate_limit_exceeded` in AISIX and `quota_exceeded` in Clever.

Quota dimensions and storage differ across fixtures. These cases do not demonstrate equivalent policy evaluation or failover.

- **AISIX** [headroom.rs 120-125](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/headroom.rs#L120-L125) · [headroom.rs 650-653](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom.rs#L650-L653) · [headroom-e2e.test.ts 529-536](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts#L529-L536) · [headroom-e2e.test.ts 600-618](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts#L600-L618)
- **Clever** [OpenAiChatAdapter.java 1581-1590](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java#L1581-L1590) · [OpenAiApi.java 1724-1759](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L1724-L1759)
- **Clever fixtures** [LlmHeadroomContinuationHttpTest#providerRateLimitBeforeRedriveDoesNotRelayOrMakeAnotherAttempt 436-453](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java#L436-L453) · [LlmHeadroomContinuationHttpTest#rejectsContinuationAtQuotaWithoutAnotherDispatch 536-548](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java#L536-L548)

### 21. Continuation safety limits

**Confirmed difference**

Keep CCR turns within eight continuations. Prefer short ASCII `turn_id` values for interoperability.

Both enforce a ceiling of eight continuations after the initial call. AISIX measures its 128-unit turn ID ceiling in UTF-8 bytes. Clever uses 128 UTF-16 code units and rejects malformed Unicode. A string with 126 ASCII characters and one supplementary character fits only the Clever limit.

The encoding distinction is derived from source and a Clever fixture. No live sidecar negotiation was tested.

- **AISIX** [headroom.rs 19](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom.rs#L19) · [headroom.rs 348-356](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom.rs#L348-L356) · [headroom.rs 620-631](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom.rs#L620-L631)
- **Clever** [LlmHeadroom.java 242-253](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java#L242-L253) · [LlmHeadroom.java 283-291](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java#L283-L291) · [LlmHeadroomTurn.java 19-21](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTurn.java#L19-L21) · [LlmHeadroomTurn.java 114-128](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTurn.java#L114-L128)
- **Clever fixtures** [LlmHeadroomHttpTest#compressionRequiresAValidUnicodeTurnIdWithinTheExistingLengthLimit 155-195](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomHttpTest.java#L155-L195) · [LlmHeadroomContinuationHttpTest#holdsInternalRepliesOnInvalidRelayOrAtTheRoundLimit 600-613](https://github.com/funky-eyes/clever/blob/fcf36c044b72f229c039e159432e1573790f9f3b/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java#L600-L613)
