# Typed HTTP and WebSocket routes

[All checks](checks.md) · [Review criteria](README.md)

## Typed routes

### E01

**GET /v1/models** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Scoped model discovery. Compare wildcard visibility, timestamps and provider attribution separately.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 155](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L155) · [models.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/models.rs) · [models-list-model-group test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/models-list-model-group-e2e.test.ts)
- Clever JVM — [OpenAiApi · 273](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L273) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [LlmCallerAccess](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L302)
- Controlled fixtures — [HTTP LlmRegistryContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRegistryContractTest.java)

### E02

**POST /v1beta/models/*model_action** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

POST with generateContent or streamGenerateContent as a model action. Unrelated methods and actions can follow a different fallback.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 156](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L156) · [gemini.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/gemini.rs) · [gemini-content test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-content-e2e.test.ts)
- Clever JVM — [OpenAiApi · 279](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L279) · [GeminiGenerateContent](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GeminiGenerateContent.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1581)
- Controlled fixtures — [HTTP GeminiGenerateHttpContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/GeminiGenerateHttpContractTest.java) · [SDK or smoke smoke_llm_gemini.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_gemini.py)

### E03

**POST /v1/chat/completions** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Typed Chat registration for buffered and streamed requests. Inspect choices, tools and the selected provider separately.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 158](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L158) · [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [chat-completions-surface test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-completions-surface-e2e.test.ts)
- Clever JVM — [OpenAiApi · 283](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L283) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L436)
- Controlled fixtures — [Unit OpenAiChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatTest.java) · [SDK or smoke smoke_llm_openai_sdk.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_openai_sdk.py)

### E04

**POST /v1/completions** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Legacy text completions registration. Streaming support differs.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 159](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L159) · [completions.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/completions.rs) · [completions-legacy test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/completions-legacy-e2e.test.ts)
- Clever JVM — [OpenAiApi · 284](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L284) · [OpenAiTextCompletions](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiTextCompletions.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L772)
- Controlled fixtures — [Unit OpenAiTextCompletionsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiTextCompletionsTest.java) · [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java)

### E05

**POST /v1/embeddings** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · AzureCohere.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/AzureCohere.java) Foundry Cohere sends the requested float or Base64 embedding encoding upstream. Only text inputs are accepted, with at most 96 texts per request. The result envelope must match the selected encoding.
- [PR 546 · OpenAiRerankContractTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java) The loopback receiver checks the single embedding_types selection and rejects conflicting options. Check the actual provider before changing client-side decoding or reporting billed units.

**Pinned comparison**

Embeddings route. Vector representations and accepted inputs depend on the selected wire.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 160](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L160) · [embeddings.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/embeddings.rs) · [embeddings test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/embeddings-e2e.test.ts)
- Clever JVM — [OpenAiApi · 285](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L285) · [OpenAiEmbeddings](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiEmbeddings.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L640)
- Controlled fixtures — [Unit OpenAiEmbeddingsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiEmbeddingsTest.java) · [SDK or smoke smoke_llm_embeddings.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_embeddings.py)

### E06

**POST /v1/images/generations** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Image generation from a JSON body. Media types, sizes and usage have provider-specific limits.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 161](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L161) · [images.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/images.rs) · [images-generations test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/images-generations-e2e.test.ts)
- Clever JVM — [OpenAiApi · 294](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L294) · [OpenAiImageGeneration](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiImageGeneration.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L750)
- Controlled fixtures — [HTTP OpenAiImageGenerationContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiImageGenerationContractTest.java)

### E07

**POST /v1/images/edits** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Image editing with multipart input and masks. Verify the upload bound and actual edit result independently.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 162](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L162) · [images_edits.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/images_edits.rs) · [images-edits test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/images-edits-e2e.test.ts)
- Clever JVM — [OpenAiApi · 295](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L295) · [OpenAiImageEdit](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiImageEdit.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L768)
- Controlled fixtures — [HTTP OpenAiImageEditContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiImageEditContractTest.java) · [SDK or smoke smoke_llm_image_edit.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_image_edit.py)

### E08

**POST /v1/messages** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Anthropic Messages entry. Verify native, translated and beta-only options separately.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 163](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L163) · [messages.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/messages.rs) · [anthropic-upstream test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/anthropic-upstream-e2e.test.ts)
- Clever JVM — [OpenAiApi · 303](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L303) · [AnthropicMessages](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicMessages.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L981)
- Controlled fixtures — [Unit AnthropicMessagesTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicMessagesTest.java) · [SDK or smoke smoke_llm_anthropic.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_anthropic.py)

### E09

**POST /v1/messages/count_tokens** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Token estimation uses a distinct endpoint and does not represent a generation.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 165](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L165) · [count_tokens.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/count_tokens.rs) · [anthropic-count-tokens test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/anthropic-count-tokens-e2e.test.ts)
- Clever JVM — [OpenAiApi · 305](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L305) · [AnthropicMessages](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicMessages.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1015)
- Controlled fixtures — [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java)

### E10

**POST /v1/rerank** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Reranking route. Inspect structured documents and provider-specific request paths separately.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 168](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L168) · [rerank.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/rerank.rs) · [rerank test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/rerank-e2e.test.ts)
- Clever JVM — [OpenAiApi · 298](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L298) · [OpenAiRerank](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiRerank.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L674)
- Controlled fixtures — [HTTP OpenAiRerankContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java)

### E11

**POST /v1/systemone** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · SystemOne.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/SystemOne.java) Both caller formats can reach native text-only System One targets on TypeSafe, Microsoft Foundry and OpenRouter. Check question names and positions, typed choices and missing answers. This does not establish arbitrary option or multimodal parity.
- [PR 546 · OpenAiDecisionsHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsHttpTest.java) The HTTP fixture distinguishes configured native providers from the OpenAI Decisions route. Inspect validation and metering on a mixed error reply before mapping the status to downstream policy.

**Pinned comparison**

System One caller entry. This check does not establish a native System One provider.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 169](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L169) · [decisions.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/decisions.rs) · [decisions test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/decisions-e2e.test.ts)
- Clever JVM — [OpenAiApi · 297](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L297) · [OpenAiDecisions](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiDecisions.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L712)
- Controlled fixtures — [HTTP OpenAiDecisionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsHttpTest.java) · [SDK or smoke smoke_llm_decisions.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_decisions.py)

### E12

**POST /v1/decisions** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · SystemOne.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/SystemOne.java) Both caller formats can reach native text-only System One targets on TypeSafe, Microsoft Foundry and OpenRouter. Check question names and positions, typed choices and missing answers. This does not establish arbitrary option or multimodal parity.
- [PR 546 · OpenAiDecisionsHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsHttpTest.java) The HTTP fixture distinguishes configured native providers from the OpenAI Decisions route. Inspect validation and metering on a mixed error reply before mapping the status to downstream policy.

**Pinned comparison**

Decisions caller entry. The answer and missing-key rules depend on the response shape.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 170](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L170) · [decisions.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/decisions.rs) · [decisions test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/decisions-e2e.test.ts)
- Clever JVM — [OpenAiApi · 296](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L296) · [OpenAiDecisions](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiDecisions.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L712)
- Controlled fixtures — [HTTP OpenAiDecisionsHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiDecisionsHttpTest.java) · [SDK or smoke smoke_llm_decisions.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_decisions.py)

### E13

**POST /v1/responses** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · LlmResponsesSurface.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/LlmResponsesSurface.java) Explicit Azure native Responses is available on eligible stateless targets. Automatic Azure routing still selects Chat. A stored continuation or encrypted history needs separate support.
- [PR 546 · AzureOpenAiResponsesTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiResponsesTest.java) Controlled JSON and SSE cases exercise deployment selection, API keys and simulated Entra tokens. Recheck the configured credential before dispatch. No real Microsoft account or provider invoice was exercised.

**Pinned comparison**

Responses entry. Confirm native, stateful and translated tool eligibility on the selected alias.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 171](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L171) · [responses.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses.rs) · [responses-endpoint test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/responses-endpoint-e2e.test.ts)
- Clever JVM — [OpenAiApi · 300](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L300) · [OpenAiResponses](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResponses.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L787)
- Controlled fixtures — [HTTP OpenAiResponsesNativeLiteTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesNativeLiteTest.java) · [SDK or smoke smoke_llm_responses.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_responses.py)

### E14

**POST /v1/audio/transcriptions** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Transcription from a multipart upload. Check stream format and partial response handling.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 172](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L172) · [audio.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/audio.rs) · [audio-stream-relay test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-stream-relay-e2e.test.ts)
- Clever JVM — [OpenAiApi · 288](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L288) · [OpenAiAudioUpload](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiAudioUpload.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L746)
- Controlled fixtures — [HTTP AzureOpenAiMediaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiMediaContractTest.java) · [SDK or smoke smoke_llm_audio_upload.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_audio_upload.py)

### E15

**POST /v1/audio/translations** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Translation is registered separately from transcription. Verify language and response options per target.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 173](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L173) · [audio.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/audio.rs) · [audio-images-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-images-usage-e2e.test.ts)
- Clever JVM — [OpenAiApi · 291](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L291) · [OpenAiAudioUpload](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiAudioUpload.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L746)
- Controlled fixtures — [Unit OpenAiAudioUploadTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiAudioUploadTest.java) · [SDK or smoke smoke_llm_audio_upload.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_audio_upload.py)

### E16

**POST /v1/audio/speech** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Speech generation with binary output. Validate downstream interruption separately.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 174](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L174) · [audio.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/audio.rs) · [audio-images-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-images-usage-e2e.test.ts)
- Clever JVM — [OpenAiApi · 286](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L286) · [OpenAiSpeech](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiSpeech.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L729)
- Controlled fixtures — [HTTP OpenAiSpeechContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiSpeechContractTest.java)

### E17

**POST /v1/videos** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiVideoHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) The fixture checks Zhipu PROCESSING on submission and polling, contradictory errors and explicit redirects. Confirm dimensions and unknown states against each adapter. The local results do not verify a hosted model or live asset lifetime.

**Pinned comparison**

Submit a generation task. Clever requires an enabled video store and target policy.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 179](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L179) · [videos.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs) · [videos test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-e2e.test.ts)
- Clever JVM — [OpenAiApi · 248](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L248) · [OpenAiVideoJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1602)
- Controlled fixtures — [HTTP OpenAiVideoHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) · [SDK or smoke smoke_llm_video_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_video_jobs.py)

### E18

**GET /v1/videos/:id** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiVideoHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) The fixture checks Zhipu PROCESSING on submission and polling, contradictory errors and explicit redirects. Confirm dimensions and unknown states against each adapter. The local results do not verify a hosted model or live asset lifetime.

**Pinned comparison**

Poll by a gateway-issued task ID. The configured model, provider and binding must still be valid.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 180](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L180) · [videos.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs) · [videos-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-providers-e2e.test.ts)
- Clever JVM — [OpenAiApi · 250](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L250) · [OpenAiVideoJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1602)
- Controlled fixtures — [HTTP OpenAiVideoHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) · [SDK or smoke smoke_llm_video_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_video_jobs.py)

### E19

**GET /v1/videos/:id/content** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiVideoJobs.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) An explicit trusted HTTPS origin can enable a 302 redirect after the ownership and deployment checks. The bounded MP4 proxy remains the default. A redirect exposes the asset location to its recipient. The Sora-specific case remains outside these four adapters.
- [PR 546 · OpenAiVideoHttpTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) The fixture checks Zhipu PROCESSING on submission and polling, contradictory errors and explicit redirects. Confirm dimensions and unknown states against each adapter. The local results do not verify a hosted model or live asset lifetime.

**Pinned comparison**

Fetch completed content. The delivery status, origin policy and redirect behavior differ.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 181](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L181) · [videos.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs) · [videos-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/videos-providers-e2e.test.ts)
- Clever JVM — [OpenAiApi · 251](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L251) · [OpenAiVideoJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiVideoJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1602)
- Controlled fixtures — [HTTP OpenAiVideoHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiVideoHttpTest.java) · [SDK or smoke smoke_llm_video_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_video_jobs.py)

### E20

**GET /v1/realtime** · Verified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

WebSocket handshake through the HTTP upgrade handler. JSON events and opaque frames follow distinct policies.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 184](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L184) · [realtime.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime.rs) · [realtime-ws test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/realtime-ws-e2e.test.ts)
- Clever JVM — [Http1WebSocketUpgrade · 39](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/server/Http1WebSocketUpgrade.java#L39) · [LlmRealtime](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtime.java) · [LlmRealtimeWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRealtimeWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1616)
- Controlled fixtures — [WebSocket LlmRealtimeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java) · [SDK or smoke smoke_llm_realtime.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_realtime.py)

### E21

**GET /api-ws/v1/inference** · Verified · P1 · [#445](https://github.com/funky-eyes/clever/issues/445)

Fun-ASR WebSocket handler. A valid task and supported registration are prerequisites for forwarding.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 185](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L185) · [fun_asr.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/realtime/fun_asr.rs) · [fun-asr test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/fun-asr-e2e.test.ts)
- Clever JVM — [Http1WebSocketUpgrade · 40](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/server/Http1WebSocketUpgrade.java#L40) · [LlmFunAsr](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmFunAsr.java) · [LlmFunAsrWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmFunAsrWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1630)
- Controlled fixtures — [WebSocket LlmRealtimeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRealtimeContractTest.java)

### E22

**POST /v1/files** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Upload using the file store. Enforce owner scope and file purpose at subsequent use.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 189](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L189) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [batch-files-finetuning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts)
- Clever JVM — [OpenAiApi · 267](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L267) · [OpenAiFiles](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFiles.java) · [OpenAiFilesWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFilesWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1541)
- Controlled fixtures — [Unit OpenAiFilesWireTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiFilesWireTest.java) · [SDK or smoke smoke_llm_files.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_files.py)

### E23

**GET /v1/files** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

List files. AISIX rejects unscoped collection listing. Clever can filter stored bindings.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 189](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L189) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [jobs-owner-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jobs-owner-scope-e2e.test.ts)
- Clever JVM — [OpenAiApi · 268](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L268) · [OpenAiFiles](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFiles.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1541)
- Controlled fixtures — [HTTP AzureOpenAiJobsContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiJobsContractTest.java) · [SDK or smoke smoke_llm_files.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_files.py)

### E24

**GET /v1/files/:id** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Inspect a file with its public handle. Direct provider IDs must stay private.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 193](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L193) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [jobs-owner-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jobs-owner-scope-e2e.test.ts)
- Clever JVM — [OpenAiApi · 269](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L269) · [OpenAiFiles](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFiles.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1541)
- Controlled fixtures — [HTTP AzureOpenAiMediaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiMediaContractTest.java) · [SDK or smoke smoke_llm_files.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_files.py)

### E25

**DELETE /v1/files/:id** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Delete a file subject to ownership and current grants. Route registration alone cannot establish provider deletion.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 193](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L193) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [jobs-owner-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jobs-owner-scope-e2e.test.ts)
- Clever JVM — [OpenAiApi · 271](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L271) · [OpenAiFiles](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFiles.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1541)
- Controlled fixtures — [Unit OpenAiFilesWireTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiFilesWireTest.java) · [SDK or smoke smoke_llm_files.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_files.py)

### E26

**GET /v1/files/:id/content** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Download a bound file. Output files can have stronger job-related access prerequisites.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 196](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L196) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [batch-files-finetuning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts)
- Clever JVM — [OpenAiApi · 270](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L270) · [OpenAiFiles](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFiles.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1541)
- Controlled fixtures — [Unit OpenAiFilesWireTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiFilesWireTest.java) · [SDK or smoke smoke_llm_files.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_files.py)

### E27

**POST /v1/batches** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Submit a batch using an authorized input file. Clever requires file and job stores.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 198](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L198) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [batch-files-finetuning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts)
- Clever JVM — [OpenAiApi · 257](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L257) · [OpenAiJobs · 67](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java#L67) · [OpenAiJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java) · [OpenAiBatchJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiBatchJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [Unit OpenAiBatchJobsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiBatchJobsTest.java) · [SDK or smoke smoke_llm_batch_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_batch_jobs.py)

### E28

**GET /v1/batches** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

List visible batches. Verify fresh file and alias authorization per record.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 198](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L198) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [jobs-owner-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jobs-owner-scope-e2e.test.ts)
- Clever JVM — [OpenAiApi · 258](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L258) · [OpenAiJobs · 67](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java#L67) · [OpenAiJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [HTTP AzureOpenAiJobsContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiJobsContractTest.java) · [SDK or smoke smoke_llm_batch_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_batch_jobs.py)

### E29

**GET /v1/batches/:id** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Poll a batch with an owner-scoped ID. Terminal usage and result-file grants are separate checks.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 201](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L201) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [batch-files-finetuning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts)
- Clever JVM — [OpenAiApi · 259](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L259) · [OpenAiJobs · 67](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java#L67) · [OpenAiJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java) · [OpenAiBatchJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiBatchJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [HTTP AzureOpenAiJobsContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiJobsContractTest.java) · [SDK or smoke smoke_llm_batch_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_batch_jobs.py)

### E30

**POST /v1/batches/:id/cancel** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Request batch cancellation. Idempotency, provider state and final charges need separate checks.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 202](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L202) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [batch-files-finetuning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts)
- Clever JVM — [OpenAiApi · 260](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L260) · [OpenAiJobs · 67](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java#L67) · [OpenAiJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [HTTP AzureOpenAiJobsContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiJobsContractTest.java) · [SDK or smoke smoke_llm_batch_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_batch_jobs.py)

### E31

**POST /v1/fine_tuning/jobs** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Submit fine-tuning against authorized training files and a supported model.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 204](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L204) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [batch-files-finetuning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts)
- Clever JVM — [OpenAiApi · 257](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L257) · [OpenAiJobs · 67](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java#L67) · [OpenAiJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java) · [OpenAiFineTuningJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFineTuningJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [Unit OpenAiFineTuningJobsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiFineTuningJobsTest.java) · [SDK or smoke smoke_llm_fine_tuning_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_fine_tuning_jobs.py)

### E32

**GET /v1/fine_tuning/jobs** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

List visible fine-tuning jobs. Authorization and pagination depend on the binding store.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 204](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L204) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [jobs-owner-scope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/jobs-owner-scope-e2e.test.ts)
- Clever JVM — [OpenAiApi · 258](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L258) · [OpenAiJobs · 67](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java#L67) · [OpenAiJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [HTTP AzureOpenAiJobsContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiJobsContractTest.java) · [SDK or smoke smoke_llm_fine_tuning_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_fine_tuning_jobs.py)

### E33

**GET /v1/fine_tuning/jobs/:id** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Poll the bound fine-tuning job. Reconcile trained tokens independently.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 207](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L207) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [batch-files-finetuning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts)
- Clever JVM — [OpenAiApi · 259](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L259) · [OpenAiJobs · 67](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java#L67) · [OpenAiJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java) · [OpenAiFineTuningJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiFineTuningJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [Unit OpenAiFineTuningJobsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiFineTuningJobsTest.java) · [SDK or smoke smoke_llm_fine_tuning_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_fine_tuning_jobs.py)

### E34

**POST /v1/fine_tuning/jobs/:id/cancel** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Cancel a fine-tuning job through the registered operation. Live cancellation and retained artifacts remain open.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [lib.rs · 209](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L209) · [jobs.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/jobs.rs) · [batch-files-finetuning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/batch-files-finetuning-e2e.test.ts)
- Clever JVM — [OpenAiApi · 260](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L260) · [OpenAiJobs · 67](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java#L67) · [OpenAiJobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiJobs.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1558)
- Controlled fixtures — [HTTP AzureOpenAiJobsContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiJobsContractTest.java) · [SDK or smoke smoke_llm_fine_tuning_jobs.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_fine_tuning_jobs.py)

### E35

**POST /v1beta1/projects/:project/locations/:location/publishers/google/models/*model_action** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · OpenAiApi.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) The additional v1beta1 publisher route accepts a Google model action scoped to project and location. It rechecks publisher eligibility on cache hits and before dispatch. The separate v1 shorthand remains a documented difference.
- [PR 546 · VertexLlmTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/VertexLlmTest.java) The controlled HTTP fixture checks project and location mismatches, streaming and usage. Validate the actual model, project permission and SDK URL construction before switching a client.

**Pinned comparison**

AISIX also parses the Vertex publisher route. Clever registers the short beta and v1 model-action paths at this revision. This is an ingress distinction independent of outbound Vertex support.

**0.4.0 review · Close gap.** Recheck the later publisher route with matching and mismatched projects and locations. Include authorization on a cache hit and the chosen SDK URL.

- AISIX OSS — [lib.rs · 157](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/lib.rs#L157) · [gemini.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/gemini.rs) · [gemini-content test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-content-e2e.test.ts)
- Clever JVM — [OpenAiApi · 279](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L279) · [GeminiGenerateContent](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GeminiGenerateContent.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1581)
- Controlled fixtures — [HTTP GeminiGenerateHttpContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/GeminiGenerateHttpContractTest.java)
