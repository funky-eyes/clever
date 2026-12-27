# Historical topics

[All checks](checks.md) · [Review criteria](README.md)

## Providers and video

### P01

**Count versus billed tokens** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both expose a separate token count. AISIX emits zero-token usage. Clever stores a COUNT attempt without billed counts. The returned estimate must stay outside generated-token totals.

**0.4.0 review · Retain design.** Keep generation and count estimates separate. Map missing counts and zero deliberately in downstream usage reports.

- AISIX OSS — [count_tokens.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/count_tokens.rs) · [anthropic-count-tokens test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/anthropic-count-tokens-e2e.test.ts)
- Clever JVM — [AnthropicMessages](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicMessages.java) · [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1015)
- Controlled fixtures — [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java)

### P02

**Count and non-null error** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both check an in-band error before trusting an input token count. A non-null error paired with a number is no longer a successful Clever count. Compare public status and error details separately.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [count_tokens.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/count_tokens.rs) · [wire.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-anthropic/src/wire.rs)
- Clever JVM — [AnthropicMessages](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicMessages.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1015)
- Controlled fixtures — [Unit AnthropicMessagesTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicMessagesTest.java) · [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java)

### P03

**Contradictory native Responses envelopes** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever rejects a completed payload or terminal event carrying a non-null error and preserves an explicit null. Equivalent handling across AISIX native adapters needs paired buffered and SSE cases.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [responses.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses.rs)
- Clever JVM — [OpenAiResponses](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponses.java) · [OpenAiResponseEvents](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponseEvents.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L787)
- Controlled fixtures — [Unit OpenAiResponsesTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesTest.java) · [HTTP OpenAiResponsesNativeLiteTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesNativeLiteTest.java)

### P04

**Azure Responses dispatch** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · LlmResponsesSurface.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/LlmResponsesSurface.java) Explicit Azure native Responses is available on eligible stateless targets. Automatic Azure routing still selects Chat. A stored continuation or encrypted history needs separate support.
- [PR 546 · AzureOpenAiResponsesTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiResponsesTest.java) Controlled JSON and SSE cases exercise deployment selection, API keys and simulated Entra tokens. Recheck the configured credential before dispatch. No real Microsoft account or provider invoice was exercised.

**Pinned comparison**

AISIX uses Azure v1 Responses natively. This Clever revision sends the translated request to Azure Chat. Check both the deployment path and the request format when moving an alias.

**0.4.0 review · Close gap.** Recheck the later explicit Azure native mode against the deployment, Entra and API key cases. Keep automatic routing and stored continuations separate.

- AISIX OSS — [responses.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses.rs) · [responses-azure-native test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-azure-native-e2e.test.ts)
- Clever JVM — [LlmResponsesSurface](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmResponsesSurface.java) · [AzureOpenAi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AzureOpenAi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L900)
- Controlled fixtures — [HTTP OpenAiResponsesCloudBridgeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesCloudBridgeContractTest.java)

### P05

**Native System One and Decisions** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · SystemOne.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/SystemOne.java) Both caller formats can reach native text-only System One targets on TypeSafe, Microsoft Foundry and OpenRouter. Check question names and positions, typed choices and missing answers. This does not establish arbitrary option or multimodal parity.
- [PR 546 · OpenAiDecisionsHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsHttpTest.java) The HTTP fixture distinguishes configured native providers from the OpenAI Decisions route. Inspect validation and metering on a mixed error reply before mapping the status to downstream policy.

**Pinned comparison**

AISIX selects TypeSafe, Azure Foundry or OpenRouter for native System One. Clever accepts both public formats and converts System One to its Decisions upstream. A common public route does not imply identical provider requests.

**0.4.0 review · Close gap.** Check both public formats against each selected native System One provider. Preserve question order and reject missing results before reporting usage.

- AISIX OSS — [decisions.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/decisions.rs) · [decisions_convert.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/decisions_convert.rs) · [decisions test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/decisions-e2e.test.ts)
- Clever JVM — [OpenAiDecisions](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiDecisions.java) · [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [LlmRegistry](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L712)
- Controlled fixtures — [Unit OpenAiDecisionsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsTest.java) · [HTTP OpenAiDecisionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsHttpTest.java)

### P06

**Cohere rerank provider paths** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both support the Foundry Cohere v2 rerank path and the Bedrock Cohere 3.5 InvokeModel path. Choose azure-cohere or bedrock in Clever. Priority support is provider-specific.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [rerank.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/rerank.rs) · [cohere-provider-routes test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cohere-provider-routes-e2e.test.ts)
- Clever JVM — [AzureCohere](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AzureCohere.java) · [BedrockLlm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/BedrockLlm.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L674)
- Controlled fixtures — [HTTP OpenAiRerankContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java)

### P07

**Cohere embedding encoding on Foundry** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · AzureCohere.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/AzureCohere.java) Foundry Cohere sends the requested float or Base64 embedding encoding upstream. Only text inputs are accepted, with at most 96 texts per request. The result envelope must match the selected encoding.
- [PR 546 · OpenAiRerankContractTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java) The loopback receiver checks the single embedding_types selection and rejects conflicting options. Check the actual provider before changing client-side decoding or reporting billed units.

**Pinned comparison**

AISIX can request native Base64 vectors. Clever obtains floats and can emit Base64 to the caller. Validate provider-side encoding separately from serialized caller values.

**0.4.0 review · Close gap.** Verify the requested encoding reaches Foundry, the result matches that encoding and conflicting selections fail before dispatch.

- AISIX OSS — [cohere.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-azure-openai/src/cohere.rs) · [cohere-provider-routes test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cohere-provider-routes-e2e.test.ts)
- Clever JVM — [AzureCohere](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AzureCohere.java) · [OpenAiEmbeddings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiEmbeddings.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L640)
- Controlled fixtures — [Unit OpenAiEmbeddingsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiEmbeddingsTest.java) · [HTTP OpenAiRerankContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java)

### P08

**Video providers and task handles** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiVideoJobs.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) An explicit trusted HTTPS origin can enable a 302 redirect after the ownership and deployment checks. The bounded MP4 proxy remains the default. A redirect exposes the asset location to its recipient. The Sora-specific case remains outside these four adapters.

**Pinned comparison**

AISIX also dispatches to OpenAI and signs handles. Clever uses team-owned task records for Zhipu, Runway, Wan and Seedance and checks registration versions. Handles are gateway-specific.

**0.4.0 review · Retain design.** Keep owner-bound video handles. For a legacy Sora dependency require explicit product scope review and a supported provider before adding a migration target.

- AISIX OSS — [videos.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs) · [job_ids.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/job_ids.rs) · [videos-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-providers-e2e.test.ts)
- Clever JVM — [OpenAiVideoJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) · [LlmRegistry](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1602)
- Controlled fixtures — [HTTP OpenAiVideoHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java)

### P09

**Wan dimensions** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiVideoHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) The fixture checks Zhipu PROCESSING on submission and polling, contradictory errors and explicit redirects. Confirm dimensions and unknown states against each adapter. The local results do not verify a hosted model or live asset lifetime.

**Pinned comparison**

AISIX passes the supplied pixel size to DashScope. On wan2.7-t2v Clever converts 1104x832 to 720P and 4:3. Check the selected family and resolution on the actual service.

**0.4.0 review · Environment check.** Confirm actual supported dimensions and generated output with the chosen vendor before altering resolution conversion.

- AISIX OSS — [videos.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs) · [videos test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-e2e.test.ts)
- Clever JVM — [WanVideoWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/WanVideoWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1602)
- Controlled fixtures — [Unit OpenAiVideoHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java)

### P10

**Seedance dimensions and state** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiVideoHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) The fixture checks Zhipu PROCESSING on submission and polling, contradictory errors and explicit redirects. Confirm dimensions and unknown states against each adapter. The local results do not verify a hosted model or live asset lifetime.

**Pinned comparison**

AISIX validates size syntax but omits size from the Ark payload. Clever derives resolution and ratio, enforces model-family limits and checks task ID and successful output URL.

**0.4.0 review · Environment check.** Confirm actual supported dimensions and generated output with the chosen vendor before altering resolution conversion.

- AISIX OSS — [videos.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs) · [videos-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-providers-e2e.test.ts)
- Clever JVM — [SeedanceVideoWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/SeedanceVideoWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1602)
- Controlled fixtures — [Unit OpenAiVideoHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) · [HTTP OpenAiVideoHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java)

### P11

**Zhipu submission** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiVideoHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) The fixture checks Zhipu PROCESSING on submission and polling, contradictory errors and explicit redirects. Confirm dimensions and unknown states against each adapter. The local results do not verify a hosted model or live asset lifetime.

**Pinned comparison**

AISIX maps PROCESSING directly to in_progress. Clever reports queued on submission and in_progress on the next poll. Terminal failures carry sanitized diagnostics.

**0.4.0 review · Close gap.** Retest the later submission mapping for PROCESSING, an immediate poll, a terminal result and a contradictory in-band error.

- AISIX OSS — [videos.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs) · [videos-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-providers-e2e.test.ts)
- Clever JVM — [OpenAiVideoWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1602)
- Controlled fixtures — [Unit OpenAiVideoJobsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoJobsTest.java) · [HTTP OpenAiVideoHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java)

### P12

**Runway unknown states** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiVideoHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) The fixture checks Zhipu PROCESSING on submission and polling, contradictory errors and explicit redirects. Confirm dimensions and unknown states against each adapter. The local results do not verify a hosted model or live asset lifetime.

**Pinned comparison**

PENDING and THROTTLED map to queued. An unknown state maps to failed in AISIX and is an invalid reply in Clever. A completed Clever task requires an asset URL.

**0.4.0 review · Retain design.** An unknown provider state does not establish job failure. Return a bounded error until a documented state is recognized.

- AISIX OSS — [videos.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs) · [videos-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-providers-e2e.test.ts)
- Clever JVM — [RunwayVideoWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/RunwayVideoWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1602)
- Controlled fixtures — [Unit RunwayVideoWireTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/RunwayVideoWireTest.java)

### P13

**Video content delivery** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiVideoJobs.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) An explicit trusted HTTPS origin can enable a 302 redirect after the ownership and deployment checks. The bounded MP4 proxy remains the default. A redirect exposes the asset location to its recipient. The Sora-specific case remains outside these four adapters.
- [PR 546 · OpenAiVideoHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) The fixture checks Zhipu PROCESSING on submission and polling, contradictory errors and explicit redirects. Confirm dimensions and unknown states against each adapter. The local results do not verify a hosted model or live asset lifetime.

**Pinned comparison**

AISIX redirects four signed-asset providers and proxies Sora content. Clever defaults to a bounded MP4 proxy without disclosing the provider URL or credentials.

**0.4.0 review · Retain design.** Preserve bounded delivery by default. Review the later redirect option only for clients permitted to receive signed asset locations.

- AISIX OSS — [videos.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs) · [videos test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-e2e.test.ts) · [videos-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-providers-e2e.test.ts) · [videos-sora-content-proxy test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-sora-content-proxy-e2e.test.ts)
- Clever JVM — [OpenAiVideoJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1602)
- Controlled fixtures — [HTTP OpenAiVideoHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) · [SDK or smoke smoke_llm_video_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_video_jobs.py)

## Headroom

### P14

**Activation and affinity** · Difference · P1 · [#444](https://github.com/funky-eyes/clever/issues/444)

**[Later evidence](evidence.md)**

- [PR 544 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The merged version adds opt-in affinity, cumulative provider usage and retrieval on two stateless Responses bridge paths. Controlled relay, receipt, timeout and quota tests do not establish live routing. Recheck mixed application tools, protocol guardrails, unsupported media and the selected usage mode before switching.

**Pinned comparison**

AISIX installs Headroom as a guardrail with retrieval enabled by default. Clever uses headroom on a Chat policy and requires ccr_retrieval=true. Live multi-replica affinity is unverified.

**0.4.0 review · Environment check.** Keep retrieval opt-in. Confirm the load balancer uses the configured affinity header with real sidecar replicas before relying on turn continuity.

- AISIX OSS — [headroom.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/headroom.rs) · [guardrail.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs) · [headroom test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts)
- Clever JVM — [LlmHeadroom](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java) · [LlmManagementApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmManagementApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1200)
- Controlled fixtures — [HTTP LlmHeadroomHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomHttpTest.java)

### P15

**Initial sidecar projection** · Verified · P1 · [#444](https://github.com/funky-eyes/clever/issues/444)

**[Later evidence](evidence.md)**

- [PR 544 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The merged version adds opt-in affinity, cumulative provider usage and retrieval on two stateless Responses bridge paths. Controlled relay, receipt, timeout and quota tests do not establish live routing. Recheck mixed application tools, protocol guardrails, unsupported media and the selected usage mode before switching.
- [PR 544 · OpenAiApi.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) Stored Responses can compress eligible text explicitly sent by the caller without exposing provider-held history or enabling retrieval on a stored turn. Compare cache eligibility and missing-round usage separately. Do not infer paid settlement or release acceptance.

**Pinned comparison**

Both protect ineligible history during initial compression. Review the continuation separately. Tool arguments can reach the relay. Treat the destination as approved for the selected content.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [transcript.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/headroom/transcript.rs) · [headroom test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts)
- Clever JVM — [LlmHeadroomTranscript](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTranscript.java) · [LlmHeadroomTurn](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTurn.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1200)
- Controlled fixtures — [Unit LlmHeadroomTranscriptTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomTranscriptTest.java) · [HTTP LlmHeadroomContinuationHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java)

### P16

**Retrieval eligibility** · Difference · P1 · [#444](https://github.com/funky-eyes/clever/issues/444)

**[Later evidence](evidence.md)**

- [PR 544 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The merged version adds opt-in affinity, cumulative provider usage and retrieval on two stateless Responses bridge paths. Controlled relay, receipt, timeout and quota tests do not establish live routing. Recheck mixed application tools, protocol guardrails, unsupported media and the selected usage mode before switching.
- [PR 544 · OpenAiApi.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) Stored Responses can compress eligible text explicitly sent by the caller without exposing provider-held history or enabling retrieval on a stored turn. Compare cache eligibility and missing-round usage separately. Do not infer paid settlement or release acceptance.
- [PR 551 · llm-registry.md](https://github.com/funky-eyes/clever/blob/5e50ef9405db4e7edef173b599ec31aa6fc89caa/docs/llm-registry.md) The merged reference explains when operators can opt into estimating missing usage, caller-scoped retrieval caching and a byte limit on turn identifiers.

**Pinned comparison**

Both disable retrieval during streaming. AISIX also exercises translated Responses retrieval. Clever limits retrieval on this path to a native stateless target at this revision.

**0.4.0 review · Close gap.** Recheck the opt-in modes at the later Headroom revision against the target wire, including omitted usage, failure and per-round budgets. Keep default behavior explicit.

- AISIX OSS — [headroom.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/headroom.rs) · [responses_bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses_bridge.rs) · [headroom test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts)
- Clever JVM — [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [LlmHeadroom](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1200)
- Controlled fixtures — [HTTP LlmHeadroomContinuationHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java)

### P17

**Usage across provider rounds** · Difference · P1 · [#444](https://github.com/funky-eyes/clever/issues/444)

**[Later evidence](evidence.md)**

- [PR 544 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The merged version adds opt-in affinity, cumulative provider usage and retrieval on two stateless Responses bridge paths. Controlled relay, receipt, timeout and quota tests do not establish live routing. Recheck mixed application tools, protocol guardrails, unsupported media and the selected usage mode before switching.
- [PR 544 · OpenAiApi.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) Stored Responses can compress eligible text explicitly sent by the caller without exposing provider-held history or enabling retrieval on a stored turn. Compare cache eligibility and missing-round usage separately. Do not infer paid settlement or release acceptance.
- [PR 551 · LlmHeadroom.java](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java) Reversible retrieval now has separate switches for a 128-byte UTF-8 turn ID, estimating absent counts and caching a completed retrieval. Existing policies keep their previous behavior. Upgrade every replica before enabling them.
- [PR 551 · LlmHeadroomEstimates.java](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomEstimates.java) Estimate only missing components when explicitly authorized. Preserve explicit zeroes. A missing total can be derived exactly when both components are present. An estimate does not establish the provider bill or waive a token quota.
- [PR 551 · LlmHeadroomUsageTest.java](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomUsageTest.java) Exercise partial counts, invalid numbers, nested calls and the retrieval policy prerequisites with synthetic inputs. Ordinary nested calls must not inherit the surrounding estimate.
- [PR 551 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) Check both physical generation rounds, final caller usage and uncertain spend. The cache covers completed buffered Chat retrievals with a caller-scoped exact key and positive TTL. A hit must recheck authorization without another generation charge.
- [PR 551 · llm-headroom.test.mjs](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/console/src/main/frontend/tests/llm-headroom.test.mjs) The console preserves each opt-in field and prevents invalid combinations. Validate any external policy writer and every serving replica separately.
- [PR 551 · llm-registry.md](https://github.com/funky-eyes/clever/blob/5e50ef9405db4e7edef173b599ec31aa6fc89caa/docs/llm-registry.md) The merged reference explains when operators can opt into estimating missing usage, caller-scoped retrieval caching and a byte limit on turn identifiers.

**Pinned comparison**

AISIX adds earlier provider usage to the final visible counts. Clever returns final-round usage by default and records each admitted attempt independently. Reconcile the complete request in the ledger.

**0.4.0 review · Close gap.** Recheck the opt-in modes at the later Headroom revision against the target wire, including omitted usage, failure and per-round budgets. Keep default behavior explicit.

- AISIX OSS — [headroom.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/headroom.rs) · [headroom test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts)
- Clever JVM — [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [LlmUsageAttempt](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageAttempt.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1200)
- Controlled fixtures — [HTTP LlmHeadroomContinuationHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java)

### P18

**Application tools during retrieval** · Verified · P1 · [#444](https://github.com/funky-eyes/clever/issues/444)

**[Later evidence](evidence.md)**

- [PR 544 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The merged version adds opt-in affinity, cumulative provider usage and retrieval on two stateless Responses bridge paths. Controlled relay, receipt, timeout and quota tests do not establish live routing. Recheck mixed application tools, protocol guardrails, unsupported media and the selected usage mode before switching.
- [PR 545 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/6a4f8d5078def73494b8d8a20c56f00a03323a0e/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The stream fixture now awaits asynchronous settlement before checking all four provider attempts. This is a test synchronization change. The real compression service remains unverified.

**Pinned comparison**

On buffered Chat and native Messages both can redrive the model after retrieval while application tools remain available. Clever checks the receipt. Responses has a narrower mixed-call contract.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [headroom.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/headroom.rs) · [headroom test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts)
- Clever JVM — [LlmHeadroomTurn](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTurn.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1200)
- Controlled fixtures — [HTTP LlmHeadroomContinuationHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java)

### P19

**Timeout and relay errors** · Difference · P1 · [#444](https://github.com/funky-eyes/clever/issues/444)

**[Later evidence](evidence.md)**

- [PR 544 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The merged version adds opt-in affinity, cumulative provider usage and retrieval on two stateless Responses bridge paths. Controlled relay, receipt, timeout and quota tests do not establish live routing. Recheck mixed application tools, protocol guardrails, unsupported media and the selected usage mode before switching.
- [PR 544 · LlmHeadroom.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java) Controlled load balancing exercises turn affinity with an opt-in header. Validate routing at deployment. A sidecar must use a compatible identifier length. Compare the UTF-8 and UTF-16 boundaries before accepting multi-byte identifiers.
- [PR 545 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/6a4f8d5078def73494b8d8a20c56f00a03323a0e/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The stream fixture now awaits asynchronous settlement before checking all four provider attempts. This is a test synchronization change. The real compression service remains unverified.

**Pinned comparison**

AISIX separates provider deadlines on reversible turns. Clever bounds the sidecar by the remaining request budget. An initial compression failure can fall back when enabled. Relay failure withholds internal content.

**0.4.0 review · Close gap.** Recheck the opt-in modes at the later Headroom revision against the target wire, including omitted usage, failure and per-round budgets. Keep default behavior explicit.

- AISIX OSS — [headroom.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/headroom.rs) · [headroom test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts)
- Clever JVM — [LlmHeadroom](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1200)
- Controlled fixtures — [HTTP LlmHeadroomContinuationHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java)

### P20

**Throttle and quota denial** · Difference · P1 · [#444](https://github.com/funky-eyes/clever/issues/444)

**[Later evidence](evidence.md)**

- [PR 544 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The merged version adds opt-in affinity, cumulative provider usage and retrieval on two stateless Responses bridge paths. Controlled relay, receipt, timeout and quota tests do not establish live routing. Recheck mixed application tools, protocol guardrails, unsupported media and the selected usage mode before switching.
- [PR 544 · LlmHeadroom.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java) Controlled load balancing exercises turn affinity with an opt-in header. Validate routing at deployment. A sidecar must use a compatible identifier length. Compare the UTF-8 and UTF-16 boundaries before accepting multi-byte identifiers.
- [PR 545 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/6a4f8d5078def73494b8d8a20c56f00a03323a0e/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The stream fixture now awaits asynchronous settlement before checking all four provider attempts. This is a test synchronization change. The real compression service remains unverified.

**Pinned comparison**

An initial provider 429 stops before relay in both fixtures. Clever sanitizes provider details. Quota refusal uses quota_exceeded in Clever and rate_limit_exceeded in AISIX.

**0.4.0 review · Retain design.** Preserve the gateway's safe quota error contract and map error codes explicitly for clients.

- AISIX OSS — [headroom.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/headroom.rs) · [headroom test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/headroom-e2e.test.ts)
- Clever JVM — [LlmHeadroomTurn](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTurn.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1200)
- Controlled fixtures — [HTTP LlmHeadroomContinuationHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java)

### P21

**Turn identifier and redrive bound** · Difference · P1 · [#444](https://github.com/funky-eyes/clever/issues/444)

**[Later evidence](evidence.md)**

- [PR 544 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The merged version adds opt-in affinity, cumulative provider usage and retrieval on two stateless Responses bridge paths. Controlled relay, receipt, timeout and quota tests do not establish live routing. Recheck mixed application tools, protocol guardrails, unsupported media and the selected usage mode before switching.
- [PR 544 · LlmHeadroom.java](https://github.com/funky-eyes/clever/blob/ef7f00a912295da02b94213aec02be77ee756709/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java) Controlled load balancing exercises turn affinity with an opt-in header. Validate routing at deployment. A sidecar must use a compatible identifier length. Compare the UTF-8 and UTF-16 boundaries before accepting multi-byte identifiers.
- [PR 545 · LlmHeadroomContinuationHttpTest.java](https://github.com/funky-eyes/clever/blob/6a4f8d5078def73494b8d8a20c56f00a03323a0e/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) The stream fixture now awaits asynchronous settlement before checking all four provider attempts. This is a test synchronization change. The real compression service remains unverified.
- [PR 551 · LlmHeadroom.java](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java) Reversible retrieval now has separate switches for a 128-byte UTF-8 turn ID, estimating absent counts and caching a completed retrieval. Existing policies keep their previous behavior. Upgrade every replica before enabling them.
- [PR 551 · LlmHeadroomHttpTest.java](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomHttpTest.java) Compare the optional byte limit with the historical limit on controlled UTF-8 turn identifiers. This does not establish live cross-replica affinity.
- [PR 551 · llm-headroom.test.mjs](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/console/src/main/frontend/tests/llm-headroom.test.mjs) The console preserves each opt-in field and prevents invalid combinations. Validate any external policy writer and every serving replica separately.
- [PR 551 · llm-registry.md](https://github.com/funky-eyes/clever/blob/5e50ef9405db4e7edef173b599ec31aa6fc89caa/docs/llm-registry.md) The merged reference explains when operators can opt into estimating missing usage, caller-scoped retrieval caching and a byte limit on turn identifiers.

**Pinned comparison**

Both limit continuation to eight rounds after the first request. The 128-unit identifier bound counts UTF-8 bytes in AISIX and UTF-16 units in Clever. Short ASCII identifiers fit both.

**0.4.0 review · Close gap.** Agree a wire-level identifier bound with the sidecar and test multi-byte IDs on both sides before accepting them.

- AISIX OSS — [headroom.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/headroom.rs)
- Clever JVM — [LlmHeadroomTurn](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomTurn.java) · [LlmHeadroom](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHeadroom.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1200)
- Controlled fixtures — [HTTP LlmHeadroomContinuationHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomContinuationHttpTest.java) · [HTTP LlmHeadroomHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomHttpTest.java)

## Cache and inspection

### C01

**Cache scope and policy selection** · Difference · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

AISIX selects the first enabled match and scopes by API key or environment. Clever defaults to the caller and permits explicit reuse within one team and alias. Keep tenant, target and policy versions isolated.

**0.4.0 review · Retain design.** Keep tenant and policy-aware isolation and supported cache backends. Migrate cache settings explicitly and start cold where storage formats differ.

- AISIX OSS — [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [cache_policy.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/cache_policy.rs) · [cache-env-namespace test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-env-namespace-e2e.test.ts)
- Clever JVM — [LlmRegistry](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java) · [LlmExactChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1322)
- Controlled fixtures — [Unit LlmExactChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExactChatCacheTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### C02

**Expiration and invalidation** · Verified · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

The common positive TTL range is 1 to 604800 seconds. AISIX uses purge_generation and Clever advances the policy version to invalidate both layers. Clever zero disables exact reuse.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [cache_policy.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/cache_policy.rs) · [cache-ttl-eviction test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-ttl-eviction-e2e.test.ts)
- Clever JVM — [LlmManagementApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmManagementApi.java) · [LlmExactChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1322)
- Controlled fixtures — [Unit LlmExactChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExactChatCacheTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### C03

**Shared storage and failure** · Difference · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

AISIX has a Redis backend with search requirements for semantic matches. Clever supports memory and bounded JDBC exact and semantic storage. Database outage behavior also depends on grant and admission availability.

**0.4.0 review · Retain design.** Keep tenant and policy-aware isolation and supported cache backends. Migrate cache settings explicitly and start cold where storage formats differ.

- AISIX OSS — [redis.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/redis.rs) · [semantic_redis.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/semantic_redis.rs) · [cache-redis-outage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-redis-outage-e2e.test.ts)
- Clever JVM — [LlmJdbcChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmJdbcChatCache.java) · [LlmExactChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1349)
- Controlled fixtures — [Unit LlmJdbcChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmJdbcChatCacheTest.java) · [DB LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### C04

**Request cache directives** · Difference · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

Bare no-cache skips reads and bare no-store suppresses writes. Clever bypasses both cache layers on ambiguous arguments. AISIX checks bare comma-separated tokens.

**0.4.0 review · Retain design.** Honor caller and provider directives conservatively. Verify bypass, refresh and storage independently when calculating any reduction in hit rate.

- AISIX OSS — [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [cache-policy test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-policy-e2e.test.ts)
- Clever JVM — [LlmCacheControl](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCacheControl.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1322)
- Controlled fixtures — [Unit LlmCacheHeadersTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmCacheHeadersTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### C05

**Exact completion gate** · Difference · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

**[Later evidence](evidence.md)**

- [PR 547 · LlmExactChatCache.java](https://github.com/funky-eyes/clever/blob/04cc6ef59a6146607b0be6e23ed96bb2c8720024/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java) A separate opt-in permits a single empty stop, a nonblank refusal with null content and stop, or nonblank length text in the caller-scoped exact cache. It does not grant permission to replay tool calls, mixed refusals or multiple choices.
- [PR 547 · LlmChatExtensionsHttpTest.java](https://github.com/funky-eyes/clever/blob/2818605984e0c0e33dbdc17f7c07aafb6bc5ac41/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) The HTTP fixture covers the extended reply forms across two pools, isolation from other callers and replicas with default settings, and the ordinary default. Do not transfer this evidence to semantic matching or every AISIX response shape.

**Pinned comparison**

AISIX accepts some refusals and shortened or empty replies. Clever defaults to a single nonempty assistant response ending in stop. Text blocks and JSON object responses each need their own setting.

**0.4.0 review · Retain design.** Keep conservative defaults. If enabling the later caller-scoped exact reply option, verify refusal, empty stop and length responses across replicas and confirm they never seed semantic matching.

- AISIX OSS — [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/key.rs) · [cache-scenarios test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-scenarios-e2e.test.ts)
- Clever JVM — [LlmExactChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1322)
- Controlled fixtures — [Unit LlmExactChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExactChatCacheTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### C06

**Embedding request and history** · Difference · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

Clever defaults to one unprefixed user prompt. The include_user_role and include_history options affect the embedding transcript. Revalidate candidate partitions and length bounds before sharing vectors.

**0.4.0 review · Retain design.** Bound saved history and search cost. Rebuild embeddings when the transcript or storage format changes and measure recall.

- AISIX OSS — [semantic.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/semantic.rs) · [cache-semantic test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-semantic-e2e.test.ts)
- Clever JVM — [LlmSemanticChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticChatCache.java) · [LlmSemanticProbe](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticProbe.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1467)
- Controlled fixtures — [Unit LlmSemanticChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSemanticChatCacheTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### C07

**Threshold of one** · Unverified · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

Clever requires matching normalized coordinates at threshold 1. Shared coordinates have finite precision. Paired AISIX memory and Redis checks for near-identical vectors remain open.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [semantic.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/semantic.rs) · [similarity.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/similarity.rs)
- Clever JVM — [LlmSemanticChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticChatCache.java) · [LlmJdbcChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmJdbcChatCache.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1467)
- Controlled fixtures — [Unit LlmSemanticChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSemanticChatCacheTest.java) · [Unit LlmJdbcChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmJdbcChatCacheTest.java)

### C08

**Semantic eviction** · Difference · P1 · [#447](https://github.com/funky-eyes/clever/issues/447)

AISIX has a per-policy memory capacity with oldest-first eviction. Clever bounds the local index by namespace and globally and ranks a bounded set of shared candidates.

**0.4.0 review · Retain design.** Bound saved history and search cost. Rebuild embeddings when the transcript or storage format changes and measure recall.

- AISIX OSS — [semantic.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/semantic.rs) · [cache_policy.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/cache_policy.rs) · [cache-ttl-eviction test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-ttl-eviction-e2e.test.ts)
- Clever JVM — [LlmSemanticChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSemanticChatCache.java) · [LlmJdbcChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmJdbcChatCache.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1467)
- Controlled fixtures — [Unit LlmSemanticChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSemanticChatCacheTest.java) · [Unit LlmJdbcChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmJdbcChatCacheTest.java)

### C09

**Output checks on a hit** · Difference · P1 · [#447](https://github.com/funky-eyes/clever/issues/447) · [#445](https://github.com/funky-eyes/clever/issues/445)

Both inspect cached output. AISIX records cache attribution before the check. Clever revalidates the caller and route and does not charge a fresh generation. Authorized semantic inspection may itself consume an embedding call.

**0.4.0 review · Retain design.** Keep authorization and payload inspection before delivery. Reconcile inspection calls separately from fresh generations.

- AISIX OSS — [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [cache-hit-output-guardrail test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-hit-output-guardrail-e2e.test.ts)
- Clever JVM — [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [LlmChatGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1322)
- Controlled fixtures — [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### C10

**Guardrail binding and exclusion** · Difference · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

**[Later evidence](evidence.md)**

- [PR 552 · llm-registry.md](https://github.com/funky-eyes/clever/blob/68ce68ec5c1459ee7b522db32e6b22609aa2f45a/docs/llm-registry.md) The merged guide lists the text surfaces and rule limits for external review, including the separation between deployment configuration and encrypted alias credentials.

**Pinned comparison**

Clever resolves explicit surfaces and deployment, model, tag, team, caller, MCP, virtual-server and passthrough selectors. Its definition exclusions and specificity do not accept an AISIX attachment document unchanged.

**0.4.0 review · Close gap.** Map attachment order and exclusions explicitly and test overlapping policies. A silent scope change can remove required inspection.

- AISIX OSS — [guardrail.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/guardrail.rs) · [guardrail_attachment schema](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail_attachment.schema.json) · [guardrail-applied-set test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-applied-set-e2e.test.ts)
- Clever JVM — [LlmGuardrailBindings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmGuardrailBindings.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1240)
- Controlled fixtures — [Unit LlmGuardrailBindingsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmGuardrailBindingsTest.java) · [HTTP LlmChatPolicyHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatPolicyHttpTest.java)

### C11

**Tool argument inspection** · Verified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Both inspect serialized tool arguments in history and output. Clever fixtures check pre-dispatch rejection and suppression after one buffered or streamed provider call including JSON escapes.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [tool_calls.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/tool_calls.rs) · [guardrail-scan-no-tool-call-ids test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-scan-no-tool-call-ids-e2e.test.ts)
- Clever JVM — [LlmChatGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1230)
- Controlled fixtures — [HTTP LlmChatGuardrailToolHistoryHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailToolHistoryHttpTest.java) · [HTTP LlmChatGuardrailToolArgumentsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatGuardrailToolArgumentsHttpTest.java)

### C12

**Realtime text** · Difference · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Both can withhold blocked text. A Clever realtime binding uses local rules on each complete text event and decoded views. Chat bindings do not opt in. No guarantee covers phrases divided among distinct messages.

**0.4.0 review · Retain design.** Keep explicit local text bindings and the separate binary policy. Require deployment review where unsupported content or cross-message inspection is mandatory.

- AISIX OSS — [realtime.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime.rs) · [realtime-ws test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/realtime-ws-e2e.test.ts)
- Clever JVM — [LlmGuardrailBindings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmGuardrailBindings.java) · [LlmRealtime](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtime.java) · [LlmRealtimeWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtimeWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1616)
- Controlled fixtures — [WebSocket LlmRealtimeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java) · [WebSocket LlmRealtimeSocketTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeSocketTest.java)

### C13

**Fun-ASR commands and transcripts** · Difference · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Clever requires an explicit fun_asr binding for local checks, refuses a denied start before connecting and retains reported duration on a blocked result. AISIX resolves a per-task chain. Live recognition remains open.

**0.4.0 review · Retain design.** Keep explicit local text bindings and the separate binary policy. Require deployment review where unsupported content or cross-message inspection is mandatory.

- AISIX OSS — [fun_asr.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime/fun_asr.rs) · [fun-asr test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/fun-asr-e2e.test.ts)
- Clever JVM — [LlmFunAsr](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmFunAsr.java) · [LlmFunAsrWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmFunAsrWire.java) · [LlmProtocolGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProtocolGuardrails.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1630)
- Controlled fixtures — [WebSocket LlmRealtimeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java) · [Unit LlmRealtimeWireTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeWireTest.java)

### C14

**Binary WebSocket messages** · Difference · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

AISIX relays binary frames. Clever defaults to WebSocket 1003 and requires an explicit target selection. Treat opaque data as uninspected in both directions.

**0.4.0 review · Retain design.** Keep explicit local text bindings and the separate binary policy. Require deployment review where unsupported content or cross-message inspection is mandatory.

- AISIX OSS — [realtime.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime.rs) · [realtime-ws test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/realtime-ws-e2e.test.ts)
- Clever JVM — [LlmRealtimeBinaryPolicy](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtimeBinaryPolicy.java) · [LlmRealtime](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtime.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1616)
- Controlled fixtures — [Unit LlmRealtimeBinaryPolicyTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeBinaryPolicyTest.java) · [WebSocket LlmRealtimeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java)

### C15

**Custom content decisions** · Difference · P1 · [#452](https://github.com/funky-eyes/clever/issues/452)

AISIX offers in-process scripts with hooks and time and memory limits. A generic Clever HTTP plugin is a different contract. Keep operator code and per-service credentials isolated.

**0.4.0 review · Close gap.** Define the supported extension contract, inputs and failure behavior before migrating a script. A general HTTP plugin cannot substitute for untested hook stages.

- AISIX OSS — [custom.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/custom.rs) · [guardrail-custom-script test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-custom-script-e2e.test.ts) · [guardrail-custom-streamed-output test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-custom-streamed-output-e2e.test.ts)
- Clever JVM — [LlmHttpPluginSnapshot](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHttpPluginSnapshot.java) · [LlmChatGuardrails](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmChatGuardrails.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1240)
- Controlled fixtures — [Unit LlmHttpPluginSnapshotTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHttpPluginSnapshotTest.java) · [DB LlmHttpPluginCrossDatabaseTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmHttpPluginCrossDatabaseTest.java)

### C16

**Lakera endpoint and masking** · Difference · P1 · [#467](https://github.com/funky-eyes/clever/issues/467)

Clever supports input, output or both with independent credentials. The default block action and fixed endpoint differ from AISIX segment masks and destination options.

**0.4.0 review · Close gap.** Verify precise Lakera masking and destination requirements. Test both directions and ensure that a changed destination cannot inherit an unrelated credential.

- AISIX OSS — [lakera.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/lakera.rs) · [guardrail-lakera test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-lakera-e2e.test.ts)
- Clever JVM — [LlmExternalChatInspector](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1419)
- Controlled fixtures — [Unit LlmExternalChatInspectorTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExternalChatInspectorTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### C17

**OpenAI Moderation** · Difference · P1 · [#467](https://github.com/funky-eyes/clever/issues/467)

AISIX permits category thresholds, a model, an endpoint and output checks. This Clever revision uses a fixed service and model, blocks on flagged input and excludes output checks.

**0.4.0 review · Close gap.** Decide which category thresholds, destinations and response checks are required. Verify redaction and failure behavior before adding any new disclosure path.

- AISIX OSS — [openai_moderation.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/openai_moderation.rs) · [guardrail-openai-moderation test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-openai-moderation-e2e.test.ts)
- Clever JVM — [LlmExternalChatInspector](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1390)
- Controlled fixtures — [Unit LlmExternalChatInspectorTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExternalChatInspectorTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### C18

**Presidio** · Difference · P1 · [#467](https://github.com/funky-eyes/clever/issues/467)

AISIX configures Analyzer and Anonymizer URLs, operator and entity rules. Clever uses the Analyzer response to apply local handling. Compare score thresholds, entity names, spans and direction before migration.

**0.4.0 review · Close gap.** Compare Analyzer spans and score thresholds with anonymization results, including non-ASCII offsets and overlapping entities. Keep output handling explicit.

- AISIX OSS — [presidio.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/presidio.rs) · [guardrail-presidio test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/guardrail-presidio-e2e.test.ts)
- Clever JVM — [LlmExternalChatInspector](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1361)
- Controlled fixtures — [Unit LlmExternalChatInspectorTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExternalChatInspectorTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### C19

**Dedicated screening services** · Difference · P1 · [#467](https://github.com/funky-eyes/clever/issues/467)

**[Later evidence](evidence.md)**

- [PR 552 · LlmScreeningService.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LlmScreeningService.java) Named inspectors add bounded service-specific configuration and credential binding for Chat. This does not enable matching selectors elsewhere.
- [PR 552 · LlmScreeningClient.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/main/java/icu/funkye/clever/llm/LlmScreeningClient.java) Bedrock accepts static signing inputs or a bearer. Azure Shield and Text Moderation limit the inspected chunks and evaluate decisions separately. Live service behavior remains unverified.
- [PR 552 · LlmScreeningWireTest.java](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/core/src/test/java/icu/funkye/clever/llm/LlmScreeningWireTest.java) Synthetic requests exercise all dedicated selectors, masking, interruption, explicit block decisions and the separately deployed extension protocol.
- [PR 552 · llm-aisix-external-guardrails.md](https://github.com/funky-eyes/clever/blob/b81e57f3f2b7b56615dd7382b628eaaf1347043e/docs/llm-aisix-external-guardrails.md) Distinguish signed and bearer credentials, selected fields, timeouts, handling of ambiguous masks and the remaining real service acceptance work.
- [PR 552 · llm-registry.md](https://github.com/funky-eyes/clever/blob/68ce68ec5c1459ee7b522db32e6b22609aa2f45a/docs/llm-registry.md) The merged guide lists the text surfaces and rule limits for external review, including the separation between deployment configuration and encrypted alias credentials.

**Pinned comparison**

Five AISIX service selectors need individual integrations. At this revision the Clever Chat selector covers Presidio, OpenAI Moderation and Lakera. Live Bedrock, Azure and Aliyun calls remain unverified.

**0.4.0 review · Close gap.** Map the five outstanding service selectors individually. An inference provider or log exporter cannot validate a moderation rule.

- AISIX OSS — [build.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/build.rs) · [bedrock.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/bedrock.rs) · [prompt_shield.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/prompt_shield.rs) · [text_moderation.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/text_moderation.rs) · [aliyun.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/aliyun.rs) · [aliyun_ai_guardrail.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-guardrails/src/aliyun_ai_guardrail.rs)
- Clever JVM — [LlmExternalChatInspector](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExternalChatInspector.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1361)
- Controlled fixtures — [Unit LlmExternalChatInspectorTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExternalChatInspectorTest.java)

## Routing, local policy and identity

### R01

**Logical conditions** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX combines nested nodes with missing-value semantics. Clever uses scoped exact matches at this revision. Check negated leaves, group negation and missing dimensions before migrating a rule.

**0.4.0 review · Close gap.** Model each required policy expression and trusted claim source explicitly, preserving existing authorization precedence. Test missing values and overlapping rules.

- AISIX OSS — [policy_conditions.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/policy_conditions.rs) · [export-ratelimit-conditions test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/export-ratelimit-conditions-e2e.test.ts)
- Clever JVM — [LlmQuotaPolicy](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmQuotaPolicy.java) · [LlmQuotaManagementApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmQuotaManagementApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1150)
- Controlled fixtures — [Unit LlmQuotaPolicyTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmQuotaPolicyTest.java) · [HTTP LlmConditionalQuotaHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmConditionalQuotaHttpTest.java)

### R02

**Missing grouping dimensions** · Verified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Both skip rules when a required grouping value is missing. Clever canonicalizes up to eight dimensions and maps api_key to caller. An empty group uses the team bucket.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [policy_conditions.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/policy_conditions.rs) · [rate_limit_policy schema](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/rate_limit_policy.schema.json) · [multidim-ratelimit-policy test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/multidim-ratelimit-policy-e2e.test.ts)
- Clever JVM — [LlmQuotaPolicy](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmQuotaPolicy.java) · [LlmLocalQuotaAdmission](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalQuotaAdmission.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1150)
- Controlled fixtures — [Unit LlmLocalQuotaAdmissionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalQuotaAdmissionTest.java) · [DB LlmConditionalQuotaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmConditionalQuotaContractTest.java)

### R03

**Tag source for grouping** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX uses effective cost tags including JWT claims. Clever reads account and provider values for quota tags at this revision. Do not substitute an arbitrary request routing header for a trusted dimension.

**0.4.0 review · Close gap.** Model each required policy expression and trusted claim source explicitly, preserving existing authorization precedence. Test missing values and overlapping rules.

- AISIX OSS — [policy_conditions.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/policy_conditions.rs) · [jwt.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jwt.rs) · [jwt-tag-claims test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jwt-tag-claims-e2e.test.ts)
- Clever JVM — [LlmQuotaPolicy](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmQuotaPolicy.java) · [LlmBudgetTags](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmBudgetTags.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1150)
- Controlled fixtures — [Unit LlmQuotaPolicyTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmQuotaPolicyTest.java) · [Unit LlmBudgetTagMatchingTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmBudgetTagMatchingTest.java)

### R04

**Schedules spanning midnight** · Verified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

An overnight suspension belongs to the local start day and excludes the end instant on the following day. Configure the timezone explicitly. Clever rejects equal endpoints.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [rate_limit_policy.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/rate_limit_policy.rs)
- Clever JVM — [LlmQuotaPolicy](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmQuotaPolicy.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1150)
- Controlled fixtures — [Unit LlmQuotaPolicyTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmQuotaPolicyTest.java)

### R05

**Per-replica request windows** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Per-instance rate limiting is the accepted deployment boundary. AISIX supports sliding windows for minutes, hours and days. This revision uses fixed request windows. Validate each replica and the load-balancer distribution independently.

**0.4.0 review · Retain design.** Preserve the intentional per-replica enforcement boundary. Size limits per serving replica and communicate the effect of rolling changes and failure.

- AISIX OSS — [window.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-ratelimit/src/window.rs) · [local.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-ratelimit/src/store/local.rs) · [ratelimit-sliding-window test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ratelimit-sliding-window-e2e.test.ts)
- Clever JVM — [LlmLocalQuotaAdmission](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalQuotaAdmission.java) · [LlmQuotaPolicy](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmQuotaPolicy.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1138)
- Controlled fixtures — [Unit LlmLocalQuotaAdmissionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalQuotaAdmissionTest.java) · [Unit LlmReplicaQuotaAdmissionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmReplicaQuotaAdmissionTest.java)

### R06

**Targets and priority** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Both prefer higher priority tiers and support smooth weighted round robin. AISIX references model IDs or aliases. Clever stores provider and target model pairs with at most two fallbacks.

**0.4.0 review · Retain design.** Preserve explicit target scope and existing session assignment. Publish key translation and plan for redistribution during migration.

- AISIX OSS — [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs) · [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/routing.rs) · [weighted-routing-distribution test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/weighted-routing-distribution-e2e.test.ts)
- Clever JVM — [LlmTargetSelection](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java) · [LlmRegistry](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [HTTP LlmAdvancedRoutingHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAdvancedRoutingHttpTest.java) · [Unit LlmRoutingOptionsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRoutingOptionsTest.java)

### R07

**Affinity defaults** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX defaults to the routing header then API key ID and uses a ring. Clever uses weighted rendezvous. Its Chat default uses caller and session identity and can rotate without a session. Equivalent placement remains unverified.

**0.4.0 review · Retain design.** Preserve explicit target scope and existing session assignment. Publish key translation and plan for redistribution during migration.

- AISIX OSS — [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs) · [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/routing.rs) · [consistent-hash-routing test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/consistent-hash-routing-e2e.test.ts)
- Clever JVM — [LlmTargetSelection](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmTargetSelection.java) · [LlmRoutingOptions](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRoutingOptions.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [Unit LlmRoutingOptionsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRoutingOptionsTest.java) · [HTTP LlmAdvancedRoutingHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAdvancedRoutingHttpTest.java)

### R08

**Requested routing tags** · Verified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

A matching tag selects overlapping targets. A nonempty unmatched set selects default targets only. Untagged groups keep all candidates. This result concerns routing selection alone.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/routing.rs) · [tag-routing test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/tag-routing-e2e.test.ts)
- Clever JVM — [LlmRoutingTags](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRoutingTags.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [HTTP LlmRegistryContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRegistryContractTest.java)

### R09

**Retry precedence and limits** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Both can override group retry counts at the target. Clever defaults to retrying 429 and enforces a bounded status list, delay, attempt budget and Retry-After ceiling.

**0.4.0 review · Retain design.** Keep bounded retries and probes. Translate precedence and timeout settings explicitly to avoid unexpected duplicate requests.

- AISIX OSS — [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs) · [fallback-on-statuses test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/fallback-on-statuses-e2e.test.ts)
- Clever JVM — [LlmRetryPolicy](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRetryPolicy.java) · [LlmRoutingOptions](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRoutingOptions.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [Unit LlmRetryPolicyTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRetryPolicyTest.java) · [HTTP LlmTargetTimeoutHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmTargetTimeoutHttpTest.java)

### R10

**Active health probes** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

AISIX permits configured probe prompts, caps, stale ages and ignored statuses. Clever background checks apply to a concrete team OpenAI Chat primary. Check update, removal and peer visibility separately.

**0.4.0 review · Retain design.** Keep bounded retries and probes. Translate precedence and timeout settings explicitly to avoid unexpected duplicate requests.

- AISIX OSS — [model.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/model.rs) · [background.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/background.rs) · [background-health test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/background-health-e2e.test.ts)
- Clever JVM — [LlmBackgroundHealth](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmBackgroundHealth.java) · [LlmHealthPolicy](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmHealthPolicy.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L179)
- Controlled fixtures — [HTTP LlmBackgroundHealthHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmBackgroundHealthHttpTest.java)

### R11

**Effort mapping precedence** · Verified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Both use an exact match before the wildcard for a present effort value. Empty key addresses omission and a null result removes a mapped value. Live model acceptance is a separate question.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [model.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/model.rs) · [effort_mapping.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/effort_mapping.rs) · [effort-mapping test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/effort-mapping-e2e.test.ts)
- Clever JVM — [LlmEffortMapping](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmEffortMapping.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [Unit LlmEffortMappingTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmEffortMappingTest.java)

### R12

**Direct subjects and claim rules** · Verified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

An explicit subject binding precedes ordered claim mappings. Clever checks string equality or membership in an array. Check the exact team caller and disabled direct bindings.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [claim_mapping.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/claim_mapping.rs) · [jwt.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jwt.rs) · [claim-mapping test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/claim-mapping-e2e.test.ts)
- Clever JVM — [LlmOidcCallers](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/auth/LlmOidcCallers.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L410)
- Controlled fixtures — [Unit LlmOidcCallerContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/auth/LlmOidcCallerContractTest.java)

### R13

**OIDC attribution tags** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

An AISIX tag_claims mapping can override effective cost tags. Clever subject resolution alone does not configure tag extraction. Check the issuer and source of every attributed tag.

**0.4.0 review · Close gap.** Model each required policy expression and trusted claim source explicitly, preserving existing authorization precedence. Test missing values and overlapping rules.

- AISIX OSS — [oidc_provider schema](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/oidc_provider.schema.json) · [jwt.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jwt.rs) · [jwt-tag-claims test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jwt-tag-claims-e2e.test.ts)
- Clever JVM — [LlmOidcCallers](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/auth/LlmOidcCallers.java) · [LlmUsageIdentity](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/auth/LlmUsageIdentity.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L410)
- Controlled fixtures — [Unit LlmOidcCallerContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/auth/LlmOidcCallerContractTest.java)

## Usage and telemetry

### T01

**Estimated usage** · Difference · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 551 · LlmHeadroomEstimates.java](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/core/src/main/java/icu/funkye/clever/llm/LlmHeadroomEstimates.java) Estimate only missing components when explicitly authorized. Preserve explicit zeroes. A missing total can be derived exactly when both components are present. An estimate does not establish the provider bill or waive a token quota.
- [PR 551 · LlmHeadroomUsageTest.java](https://github.com/funky-eyes/clever/blob/b2ebc9bb65f5aecc7c83d0f391c5206ef6345126/core/src/test/java/icu/funkye/clever/llm/LlmHeadroomUsageTest.java) Exercise partial counts, invalid numbers, nested calls and the retrieval policy prerequisites with synthetic inputs. Ordinary nested calls must not inherit the surrounding estimate.

**Pinned comparison**

AISIX can exclude estimated tokens from token windows only. Requests, concurrency and the usage event still count. Clever applies estimates to active token quotas and records estimated or estimated_incomplete. Approximate tokens do not replace financial holds after dispatch.

**0.4.0 review · Close gap.** Keep quota charging as the default. If an exemption is enabled, release the reserved token once for an estimated attempt. Retain the request, concurrency lifecycle, monetary policy and exported event in both accounting paths.

- AISIX OSS — [usage_accounting schema](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/usage_accounting.schema.json) · [limiter.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-ratelimit/src/limiter.rs) · [quota.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/quota.rs) · [usage.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/usage.rs) · [ratelimit-exclude-estimated-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/ratelimit-exclude-estimated-usage-e2e.test.ts)
- Clever JVM — [LlmLocalQuotaAdmission](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalQuotaAdmission.java) · [JdbcLlmUsageStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmUsageStore.java) · [LlmUsageAttempt](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageAttempt.java) · [LlmLocalBudgetAdmission](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmLocalBudgetAdmission.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1023)
- Controlled fixtures — [Unit LlmLocalQuotaAdmissionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmLocalQuotaAdmissionTest.java) · [DB LlmUsageContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageContractTest.java) · [HTTP OpenAiMultiChoiceStreamTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiMultiChoiceStreamTest.java)

### T02

**Event times and dimensions** · Difference · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

AISIX timestamps completion and reports latency in milliseconds. Clever object exports use the attempt start, nanosecond durations and audio milliseconds. Match request IDs and attempts before comparing totals.

**0.4.0 review · Retain design.** Keep units and timing fields explicit and document conversion between attempt start, duration and completion time.

- AISIX OSS — [usage.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/usage.rs) · [usage-occurred-at-millis test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/usage-occurred-at-millis-e2e.test.ts) · [per-attempt-telemetry test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/per-attempt-telemetry-e2e.test.ts)
- Clever JVM — [LlmS3UsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmS3UsageExporter.java) · [JdbcLlmUsageStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmUsageStore.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1075)
- Controlled fixtures — [Unit LlmS3UsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmS3UsageExporterTest.java) · [DB LlmUsageContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageContractTest.java)

### T03

**Attribution of people** · Difference · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

Clever derives optional team-scoped pseudonyms for verified identities and omits identities from ordinary object exports. AISIX events can include member and team IDs.

**0.4.0 review · Retain design.** Keep bounded metadata and caller privacy. Require a separate data handling decision before adding payload or identity capture.

- AISIX OSS — [usage.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/usage.rs) · [usage-member-attribution test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/usage-member-attribution-e2e.test.ts)
- Clever JVM — [LlmUsageIdentity](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/auth/LlmUsageIdentity.java) · [LlmS3UsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmS3UsageExporter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1023)
- Controlled fixtures — [Unit LlmUsageIdentityTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/auth/LlmUsageIdentityTest.java) · [HTTP LlmAttributionHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAttributionHttpTest.java)

### T04

**Cache savings** · Difference · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 548 · OpenAiApi.java](https://github.com/funky-eyes/clever/blob/a33fa9dcaf76f191d038fdacd1f1eb0d5e121a32/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) Exact and semantic Chat hits can now emit optional savings metadata after the final reply check. Recheck disabled, revoked, blocked and aborted replies before migrating. A cache hit does not add a provider generation charge.
- [PR 548 · LlmUsageObjectEventsTest.java](https://github.com/funky-eyes/clever/blob/b56005215f309e6c7922048349674cadb882ea2f/core/src/test/java/icu/funkye/clever/llm/LlmUsageObjectEventsTest.java) Controlled fixtures compare zero, unavailable and known counts and check cancellation and queue saturation. Replay metadata must remain separate from provider spend and omit responses, user identifiers and tool arguments.

**Pinned comparison**

AISIX can report cache layer and saved tokens. Clever replays original usage with a new response ID. Generation counters and billing must exclude that replay.

**0.4.0 review · Close gap.** Emit only attributable cache savings from a response that passed the last permission check. Exclude replayed usage from billing and reject invented token counts when no saved usage is available.

- AISIX OSS — [usage.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/usage.rs) · [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [cache-hit-attribution-1571 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-hit-attribution-1571-e2e.test.ts)
- Clever JVM — [LlmExactChatCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java) · [LlmS3UsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmS3UsageExporter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1322)
- Controlled fixtures — [Unit LlmExactChatCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmExactChatCacheTest.java) · [HTTP LlmChatExtensionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java)

### T05

**Batch and fine-tuning work** · Difference · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 548 · JdbcLlmJobStore.java](https://github.com/funky-eyes/clever/blob/a33fa9dcaf76f191d038fdacd1f1eb0d5e121a32/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmJobStore.java) Optional terminal summaries follow the successful initial insert or terminal update. The committed winner publishes the first terminal transition. This boundary does not establish remote receipt, batch output ownership or per-line attribution.
- [PR 548 · LlmUsageObjectJobsTest.java](https://github.com/funky-eyes/clever/blob/b56005215f309e6c7922048349674cadb882ea2f/core/src/test/java/icu/funkye/clever/llm/LlmUsageObjectJobsTest.java) Verify batch and fine-tuning projections, mixed queue isolation and omitted counts with the controlled receiver. A terminal summary contains no batch output or training file. Keep it separate from synchronous usage and paid reconciliation.

**Pinned comparison**

AISIX can attribute individual output lines to the creator. Clever stores a terminal batch summary and trained tokens separately. Missing counts remain absent and invalid totals fail projection.

**0.4.0 review · Close gap.** Verify one committed terminal event per job. Compare its aggregate counts with per-line attribution separately. Never replay synchronous usage, expose payloads or infer missing cost from the job summary.

- AISIX OSS — [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs)
- Clever JVM — [OpenAiJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java) · [OpenAiBatchJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiBatchJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [Unit OpenAiBatchJobsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiBatchJobsTest.java) · [HTTP AzureOpenAiJobsContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiJobsContractTest.java)

### T06

**Delivery and loss** · Difference · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 548 · LlmUsageObjectFormat.java](https://github.com/funky-eyes/clever/blob/a33fa9dcaf76f191d038fdacd1f1eb0d5e121a32/core/src/main/java/icu/funkye/clever/llm/LlmUsageObjectFormat.java) Object delivery can retry HTTP 429, 500, 502, 503 or 504 at most twice within the original two-second budget. The default is no retry. An ambiguous Retry-After or unconfirmed write still needs operator reconciliation.
- [PR 548 · LlmUsageObjectRetryTest.java](https://github.com/funky-eyes/clever/blob/b56005215f309e6c7922048349674cadb882ea2f/core/src/test/java/icu/funkye/clever/llm/LlmUsageObjectRetryTest.java) The controlled receiver checks create-only retries with the original key and body, request signing, deadline exhaustion and event counters. Datadog and SLS retain their existing delivery rules. A failed upload does not rerun inference or modify the ledger.

**Pinned comparison**

AISIX exporters support transient retries. Each Clever JDBC usage exporter has a bounded queue, drains batches of up to 64 attempts and can lose records on overflow or upload failure. Inspect delivery counters separately from the ledger.

**0.4.0 review · Close gap.** Check queue overflow, transient errors, retries and shutdown per destination. An ambiguous upload must not lead to duplicate billable usage.

- AISIX OSS — [pipeline.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/pipeline.rs) · [otlp_http_sink.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/otlp_http_sink.rs) · [exporter-pipeline-control-runtime-901 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/exporter-pipeline-control-runtime-901-e2e.test.ts)
- Clever JVM — [LlmUsageExportWorker](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageExportWorker.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1075)
- Controlled fixtures — [HTTP LlmDatadogUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmDatadogUsageExporterTest.java)

### T07

**Datadog Logs** · Difference · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

Both send gzipped JSON arrays with DD-API-KEY. AISIX can select content and tags. Clever emits bounded metadata with service and attempt-start time. Do not expect prompt or response capture.

**0.4.0 review · Retain design.** Keep bounded metadata and caller privacy. Require a separate data handling decision before adding payload or identity capture.

- AISIX OSS — [datadog.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/datadog.rs) · [datadog-exporter test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/datadog-exporter-e2e.test.ts)
- Clever JVM — [LlmDatadogUsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmDatadogUsageExporter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1033)
- Controlled fixtures — [HTTP LlmDatadogUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmDatadogUsageExporterTest.java)

### T08

**Aliyun SLS** · Difference · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

Both sign PutLogs protobuf. AISIX uses LZ4 block compression. Clever uses gzip and reports raw size. Verify the destination region, signature and token policy independently.

**0.4.0 review · Environment check.** Verify destination-supported encoding, region and identity policy before advertising service interoperability. No live cloud account was used.

- AISIX OSS — [sls.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/sls.rs) · [aliyun-sls-exporter test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/aliyun-sls-exporter-e2e.test.ts)
- Clever JVM — [LlmSlsUsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSlsUsageExporter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1041)
- Controlled fixtures — [Unit LlmSlsUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSlsUsageExporterTest.java)

### T09

**GCS and Azure destinations** · Verified · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 548 · LlmCloudIdentityTest.java](https://github.com/funky-eyes/clever/blob/b56005215f309e6c7922048349674cadb882ea2f/core/src/test/java/icu/funkye/clever/llm/LlmCloudIdentityTest.java) Native GCS can obtain a metadata token in the shared upload budget. Fixtures reject custom origins with cloud identity, mixed credentials and unusable metadata. Azure and custom endpoint credentials remain separate. No live cloud identity was tested.

**Pinned comparison**

Both support explicit object upload destinations. Clever requires HTTPS origins and separates the GCS upload host from the OAuth issuer. Live object reads, writes and IAM remain unverified.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [object_store.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/object_store.rs) · [observability_exporter.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/observability_exporter.rs)
- Clever JVM — [LlmObjectUsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmObjectUsageExporter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1059)
- Controlled fixtures — [Unit LlmObjectUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmObjectUsageExporterTest.java)

### T10

**Object credentials** · Difference · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

**[Later evidence](evidence.md)**

- [PR 548 · LlmAwsIdentityTest.java](https://github.com/funky-eyes/clever/blob/a33fa9dcaf76f191d038fdacd1f1eb0d5e121a32/core/src/test/java/icu/funkye/clever/llm/LlmAwsIdentityTest.java) Native S3 can select a bounded workload identity source. Fixtures exercise projected token renewal, regional STS, task and pod identities and IMDSv2. Verify actual trust policy, region and object permissions separately.
- [PR 548 · LlmCloudIdentityTest.java](https://github.com/funky-eyes/clever/blob/b56005215f309e6c7922048349674cadb882ea2f/core/src/test/java/icu/funkye/clever/llm/LlmCloudIdentityTest.java) Native GCS can obtain a metadata token in the shared upload budget. Fixtures reject custom origins with cloud identity, mixed credentials and unusable metadata. Azure and custom endpoint credentials remain separate. No live cloud identity was tested.

**Pinned comparison**

AISIX cloud identity applies to native S3 or GCS and excludes custom endpoints. This Clever revision requires explicit object credentials. GCS and Azure endpoint selection is separate from credential selection.

**0.4.0 review · Environment check.** Verify destination-supported encoding, region and identity policy before advertising service interoperability. No live cloud account was used.

- AISIX OSS — [object_store.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/object_store.rs) · [observability_exporter.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/observability_exporter.rs)
- Clever JVM — [LlmObjectUsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmObjectUsageExporter.java) · [LlmS3UsageExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmS3UsageExporter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1059)
- Controlled fixtures — [Unit LlmObjectUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmObjectUsageExporterTest.java) · [Unit LlmS3UsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmS3UsageExporterTest.java)

### T11

**Traces and stream outcomes** · Difference · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

AISIX has configurable OTLP content and sampling. Clever exports bounded GenAI and attempt metadata including first-content timing and stream outcome. Check flush, overflow and shutdown independently.

**0.4.0 review · Retain design.** Keep bounded metadata and caller privacy. Require a separate data handling decision before adding payload or identity capture.

- AISIX OSS — [otlp_http_sink.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/otlp_http_sink.rs) · [observability_exporter.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/observability_exporter.rs) · [trace-hierarchy test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/trace-hierarchy-e2e.test.ts)
- Clever JVM — [TelemetrySettings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/observability/TelemetrySettings.java) · [LlmUsageAttempt](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmUsageAttempt.java) · [OtlpHttpTraceExporter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1075)
- Controlled fixtures — [Unit OtlpHttpTraceExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/observability/OtlpHttpTraceExporterTest.java) · [Unit LlmAttemptDiagnosticsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmAttemptDiagnosticsTest.java)

### T12

**Request and attempt metrics** · Difference · P2 · [#446](https://github.com/funky-eyes/clever/issues/446)

AISIX permits label selection. Clever separates request and attempt counters with fixed terminal dimensions. Review exporter loss, delivery and failure metrics before aggregating.

**0.4.0 review · Retain design.** Preserve bounded metric labels and publish a mapping for existing dashboards before switching alerts.

- AISIX OSS — [metrics.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/metrics.rs) · [metric_labels.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/metric_labels.rs) · [metric-label-selection test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/metric-label-selection-e2e.test.ts)
- Clever JVM — [PlatformRuntimeMetrics](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/observability/PlatformRuntimeMetrics.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1075)
- Controlled fixtures — [Unit LlmUsageContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmUsageContractTest.java) · [Unit LlmDatadogUsageExporterTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmDatadogUsageExporterTest.java)
