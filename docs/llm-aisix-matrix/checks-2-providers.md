# Providers, credentials and Chat

[All checks](checks.md) · [Review criteria](README.md)

## Registration and credentials

### B01

**Vendor and adapter identity** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX carries a free vendor label separately from one of five adapter families. Clever gates each alias by an explicit adapter and capability pair, including dedicated video, rerank, Gemini, classifier and Fun-ASR adapters. Translate both the protocol and the operation.

**0.4.0 review · Retain design.** Preserve explicit adapter, capability and target selection. Translate each provider URL and surface declaration independently during migration.

- AISIX OSS — [model.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/model.rs) · [provider_key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/provider_key.rs) · [provider_key schema](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/provider_key.schema.json) · [cross-provider-matrix test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cross-provider-matrix-e2e.test.ts)
- Clever JVM — [LlmRegistry](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java) · [LlmManagementApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmManagementApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L5)
- Controlled fixtures — [HTTP LlmRegistryContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRegistryContractTest.java)

### B02

**Native API selection** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

An AISIX key can declare separate Messages, Responses, Chat and Gemini bases. Its missing map and missing map entry have different meanings. Clever selects an eligible surface per registered target. A separate endpoint can require a separate provider registration.

**0.4.0 review · Retain design.** Preserve explicit adapter, capability and target selection. Translate each provider URL and surface declaration independently during migration.

- AISIX OSS — [provider_key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/provider_key.rs) · [dispatch_plan.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/dispatch_plan.rs) · [provider-key-apis test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/provider-key-apis-e2e.test.ts)
- Clever JVM — [LlmRegistry](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java) · [LlmResponsesSurface](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmResponsesSurface.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L787)
- Controlled fixtures — [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java) · [HTTP OpenAiResponsesCloudBridgeContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesCloudBridgeContractTest.java)

### B03

**Base URL path prefixes** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX synthesizes a version prefix on a bare host in the OpenAI family. Clever asks for an API prefix on compatible providers. Configure and verify each resource URL explicitly, including mounted prefixes.

**0.4.0 review · Retain design.** Preserve explicit adapter, capability and target selection. Translate each provider URL and surface declaration independently during migration.

- AISIX OSS — [lib.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-openai/src/lib.rs) · [api-base-path-prefix test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/api-base-path-prefix-e2e.test.ts) · [api-base-tolerance test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/api-base-tolerance-e2e.test.ts) · [default-upstream-base test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/default-upstream-base-e2e.test.ts)
- Clever JVM — [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [OpenAiRerank](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiRerank.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L436)
- Controlled fixtures — [HTTP OpenAiRerankContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java) · [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java)

### B04

**Per-key trust material** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX provider keys can select a CA and verification policy. The Clever provider API has no matching per-key TLS object. Review deployed transport trust independently of the provider secret.

**0.4.0 review · Retain design.** Keep outbound routing, header ownership and trust policy centralized. Review trusted endpoints and approved headers separately from imported provider configuration.

- AISIX OSS — [provider_key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/provider_key.rs) · [http_client.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/http_client.rs) · [provider-key-tls test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/provider-key-tls-e2e.test.ts) · [upstream-tls-trust test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/upstream-tls-trust-e2e.test.ts)
- Clever JVM — [LlmManagementApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmManagementApi.java) · [LlmRegistry](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java) · [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L45)
- Controlled fixtures — [HTTP LlmRegistryContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRegistryContractTest.java)

### B05

**Address overrides** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX can associate a host with several addresses in a key record. Clever validates a registered URL against outbound policy. The provider record has no corresponding address list.

**0.4.0 review · Retain design.** Keep outbound routing, header ownership and trust policy centralized. Review trusted endpoints and approved headers separately from imported provider configuration.

- AISIX OSS — [provider_key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/provider_key.rs) · [http_client.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/http_client.rs) · [provider-key-resolve-addresses test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/provider-key-resolve-addresses-e2e.test.ts)
- Clever JVM — [LlmRegistry](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java) · [LlmManagementApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmManagementApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L45)
- Controlled fixtures — [HTTP LlmRegistryContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRegistryContractTest.java)

### B06

**Provider request headers** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX has client header forwarding, default headers and a strip list at the provider key. Clever provider request parameters are constrained body operations. Do not transfer an allowlist as a body parameter.

**0.4.0 review · Retain design.** Keep outbound routing, header ownership and trust policy centralized. Review trusted endpoints and approved headers separately from imported provider configuration.

- AISIX OSS — [provider_key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/provider_key.rs) · [overrides.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-openai/src/overrides.rs) · [bedrock-forward-header-precedence test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/bedrock-forward-header-precedence-e2e.test.ts)
- Clever JVM — [LlmProviderParameters](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProviderParameters.java) · [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L436)
- Controlled fixtures — [Unit OpenAiChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatTest.java) · [HTTP LlmRegistryContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRegistryContractTest.java)

### B07

**Body defaults and renames** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX accepts maps for parameter renaming and body defaults. Clever limits renaming to token limits and defaults to supported sampling parameters on selected wires. Recheck clamped temperatures and precedence after translation.

**0.4.0 review · Retain design.** Keep validated request and response fields. Add per-wire transformations only when a measured provider contract needs them.

- AISIX OSS — [provider_key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/provider_key.rs) · [overrides.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-openai/src/overrides.rs) · [param-handling-bedrock test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/param-handling-bedrock-e2e.test.ts) · [param-handling-vertex-gemini test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/param-handling-vertex-gemini-e2e.test.ts)
- Clever JVM — [LlmProviderParameters](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProviderParameters.java) · [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L436)
- Controlled fixtures — [Unit OpenAiChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatTest.java) · [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java)

### B08

**Response overrides** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX exposes response list flattening and a configurable reasoning field. Clever uses explicit wire codecs. The outbound request parameter policy does not create an arbitrary response mapping.

**0.4.0 review · Retain design.** Keep validated request and response fields. Add per-wire transformations only when a measured provider contract needs them.

- AISIX OSS — [provider_key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/provider_key.rs) · [overrides.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-openai/src/overrides.rs) · [reasoning.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-openai/src/reasoning.rs) · [openrouter-stream-reasoning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/openrouter-stream-reasoning-e2e.test.ts)
- Clever JVM — [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [OpenAiStreamChunks](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiStreamChunks.java) · [LlmProviderParameters](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProviderParameters.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L607)
- Controlled fixtures — [Unit OpenAiChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatTest.java) · [Unit OpenAiStreamTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiStreamTest.java) · [Runtime smoke_llm_reasoning.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_reasoning.py)

### B09

**Secret rotation under load** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both sources have rotation paths. Compare observed generations at dispatch during sustained traffic, including in-flight calls, secondary keys and replicas. A successful registration update alone cannot establish that timing.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [provider_key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/provider_key.rs) · [provider-key-rotation test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/provider-key-rotation-e2e.test.ts) · [provider-key-api-base-repoint test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/provider-key-api-base-repoint-e2e.test.ts)
- Clever JVM — [LlmProviderAccountStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProviderAccountStore.java) · [LlmCallerAccess](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L63)
- Controlled fixtures — [DB LlmProviderAccountStoreContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProviderAccountStoreContractTest.java) · [Runtime smoke_llm_provider_accounts.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_provider_accounts.py)

### B10

**Multiple credentials per endpoint** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450) · [#449](https://github.com/funky-eyes/clever/issues/449)

Clever has a primary and an opt-in secondary for eligible OpenAI and Anthropic providers. Eligible 429 responses can trigger account failover. An AISIX provider key is a separately addressable resource. Inventory bindings and move account cooldown rules explicitly.

**0.4.0 review · Retain design.** Keep accounts bound to their endpoint and version. Migrate account preferences and confirm failover and cooldown before switching.

- AISIX OSS — [provider_key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/provider_key.rs) · [routing.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs) · [provider-key-rotation test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/provider-key-rotation-e2e.test.ts)
- Clever JVM — [LlmProviderAccountStore](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProviderAccountStore.java) · [LlmProviderThrottle](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProviderThrottle.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L17)
- Controlled fixtures — [DB LlmProviderAccountStoreContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProviderAccountStoreContractTest.java) · [Unit LlmProviderThrottleTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProviderThrottleTest.java) · [Runtime smoke_llm_provider_accounts.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_provider_accounts.py)

### B11

**Exact before wildcard** · Verified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

An exact registered model outranks a matching wildcard. This row covers lookup precedence. Separately check disabled exact aliases, tie handling, substitution, capability and authorization.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [model_resolve.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/model_resolve.rs) · [model.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/model.rs) · [wildcard-routing test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/wildcard-routing-e2e.test.ts)
- Clever JVM — [LlmWildcardAlias](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmWildcardAlias.java) · [LlmCallerAccess](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L79)
- Controlled fixtures — [HTTP LlmRegistryContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRegistryContractTest.java)

### B12

**Visible model metadata** · Difference · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

The discovery projections differ. Clever emits a fixed creation value and a gateway owner field for its visible aliases. Compare these fields and group visibility before consuming discovery records as provider catalog entries.

**0.4.0 review · Retain design.** Keep provider identity internal. Adapt catalog readers to gateway-owned model metadata and verify permitted aliases.

- AISIX OSS — [models.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/models.rs) · [models-list-model-group test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/models-list-model-group-e2e.test.ts)
- Clever JVM — [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [LlmCallerAccess](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L302)
- Controlled fixtures — [HTTP LlmRegistryContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRegistryContractTest.java)

### B13

**Team and platform ownership** · Unverified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Clever supports both platform grants and existing team-owned providers. Check each team boundary, inherited permission, update conflict and revoked key against the AISIX admin resource lifecycle before migrating a tenant.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [team.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/team.rs) · [apikey.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/apikey.rs) · [team schema](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/team.schema.json) · [apikey-lifecycle test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/apikey-lifecycle-e2e.test.ts) · [apikey-allowed-model-ids test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/apikey-allowed-model-ids-e2e.test.ts)
- Clever JVM — [LlmManagementApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmManagementApi.java) · [LlmRegistry](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java) · [LlmCallerAccess](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmCallerAccess.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L5)
- Controlled fixtures — [HTTP LlmRegistryContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmRegistryContractTest.java) · [HTTP LlmCallerAccessContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmCallerAccessContractTest.java)

## Cloud and compatible providers

### B14

**Azure deployment names** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both support a deployment name containing a period. The check concerns deployment name handling only. It does not validate a model's availability at any Azure region or API version.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [endpoint.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-azure-openai/src/endpoint.rs) · [azure-openai-dotted-deployment test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/azure-openai-dotted-deployment-e2e.test.ts)
- Clever JVM — [AzureOpenAi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AzureOpenAi.java) · [LlmRegistry](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L900)
- Controlled fixtures — [Unit AzureOpenAiTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiTest.java) · [Runtime smoke_llm_azure.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_azure.py)

### B15

**Azure endpoint selection** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · LlmResponsesSurface.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/LlmResponsesSurface.java) Explicit Azure native Responses is available on eligible stateless targets. Automatic Azure routing still selects Chat. A stored continuation or encrypted history needs separate support.

**Pinned comparison**

AISIX handles Azure bases ending in an OpenAI path. Clever uses a resource origin and an API version query to select deployment paths or v1. Defaults depend on the media or inference operation. Convert the URL and version together.

**0.4.0 review · Retain design.** Preserve explicit adapter, capability and target selection. Translate each provider URL and surface declaration independently during migration.

- AISIX OSS — [endpoint.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-azure-openai/src/endpoint.rs) · [azure-openai-api-base test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/azure-openai-api-base-e2e.test.ts) · [azure-openai-endpoints test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/azure-openai-endpoints-e2e.test.ts) · [azure-openai-realtime-jobs test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/azure-openai-realtime-jobs-e2e.test.ts)
- Clever JVM — [AzureOpenAi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AzureOpenAi.java) · [OpenAiResourceTransport](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiResourceTransport.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L900)
- Controlled fixtures — [Unit AzureOpenAiTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiTest.java) · [HTTP AzureOpenAiMediaContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiMediaContractTest.java) · [HTTP AzureOpenAiJobsContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiJobsContractTest.java)

### B16

**Microsoft Entra exchange** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · AzureOpenAiResponsesTest.java](https://github.com/funky-eyes/clever/blob/af2592a8dfd1b3527be89cc75290091d79c64d8f/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiResponsesTest.java) Controlled JSON and SSE cases exercise deployment selection, API keys and simulated Entra tokens. Recheck the configured credential before dispatch. No real Microsoft account or provider invoice was exercised.

**Pinned comparison**

Clever tests a loopback token endpoint, deadline checks and pre-dispatch authorization. Compare the authority, token scope, refresh and failure behavior for the chosen Azure operation. No live Entra tenant was used.

**0.4.0 review · Environment check.** Exercise a controlled contract first. Real service compatibility remains open until the named account and deployment are authorized and tested.

- AISIX OSS — [aad_token_mint.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-azure-openai/src/aad_token_mint.rs) · [lib.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-azure-openai/src/lib.rs) · [cohere-provider-routes test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cohere-provider-routes-e2e.test.ts)
- Clever JVM — [AzureOpenAi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AzureOpenAi.java) · [AzureCohere](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AzureCohere.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L900)
- Controlled fixtures — [HTTP AzureOpenAiTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AzureOpenAiTest.java) · [HTTP OpenAiRerankContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java)

### B17

**Bedrock authentication modes** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX exercises explicit keys, bearer API keys, ambient credentials and role assumption. Clever's documented Bedrock provider takes a region and explicit access and secret keys with an optional session token. Cloud IAM is unverified.

**0.4.0 review · Environment check.** Identify the required cloud or identity mode before enabling any additional credential source. A controlled exchange cannot qualify an account.

- AISIX OSS — [lib.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-bedrock/src/lib.rs) · [profile.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-bedrock/src/profile.rs) · [bedrock-auth-modes test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/bedrock-auth-modes-e2e.test.ts) · [bedrock-credential-isolation test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/bedrock-credential-isolation-e2e.test.ts)
- Clever JVM — [BedrockLlm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/BedrockLlm.java) · [BedrockSigV4](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/BedrockSigV4.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L925)
- Controlled fixtures — [HTTP BedrockLlmTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/BedrockLlmTest.java)

### B18

**Bedrock Converse translation** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 547 · LlmStructuredOutput.java](https://github.com/funky-eyes/clever/blob/04cc6ef59a6146607b0be6e23ed96bb2c8720024/core/src/main/java/icu/funkye/clever/llm/LlmStructuredOutput.java) For eligible Vertex Gemini Chat targets JSON object and JSON Schema requests set a JSON response MIME type. The latter carries responseJsonSchema. Bedrock JSON Schema selection is model-specific. Buffered cases on the selected Claude IDs use InvokeModel and streams use Converse.
- [PR 547 · BedrockBatchHttpTest.java](https://github.com/funky-eyes/clever/blob/2818605984e0c0e33dbdc17f7c07aafb6bc5ac41/core/src/test/java/icu/funkye/clever/llm/BedrockBatchHttpTest.java) Controlled HTTP covers binary Converse events, translated Claude schemas, conflicting success and error fields, ordered Titan invocations, per-item quota and registration checks, fallback and failure after partial success. Real Bedrock and cloud authorization remain unverified.

**Pinned comparison**

Both implement a Chat to Converse translation for supported models. Check model eligibility, unsupported arguments, event frames and invocation profiles separately. This row covers the presence of the conversion path.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [converse_req.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-bedrock/src/converse_req.rs) · [convert.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-bedrock/src/convert.rs) · [bedrock-converse-and-chat-completions test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/bedrock-converse-and-chat-completions-e2e.test.ts) · [bedrock-converse-stable-body test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/bedrock-converse-stable-body-e2e.test.ts)
- Clever JVM — [BedrockConverse](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/BedrockConverse.java) · [BedrockLlm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/BedrockLlm.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L925)
- Controlled fixtures — [HTTP BedrockLlmTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/BedrockLlmTest.java)

### B19

**Bedrock event frames** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 547 · BedrockBatchHttpTest.java](https://github.com/funky-eyes/clever/blob/2818605984e0c0e33dbdc17f7c07aafb6bc5ac41/core/src/test/java/icu/funkye/clever/llm/BedrockBatchHttpTest.java) Controlled HTTP covers binary Converse events, translated Claude schemas, conflicting success and error fields, ordered Titan invocations, per-item quota and registration checks, fallback and failure after partial success. Real Bedrock and cloud authorization remain unverified.

**Pinned comparison**

Clever decodes event-stream data and has fixtures for malformed frames and reasoning. Equivalent treatment of reasoning, unnamed tool results, fragmented events and failures across both converters remains open.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [convert.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-bedrock/src/convert.rs) · [bedrock-converse-stream-reasoning test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/bedrock-converse-stream-reasoning-e2e.test.ts) · [bedrock-converse-unnamed-tool-result test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/bedrock-converse-unnamed-tool-result-e2e.test.ts)
- Clever JVM — [BedrockEventStream](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/BedrockEventStream.java) · [BedrockConverse](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/BedrockConverse.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L925)
- Controlled fixtures — [Unit BedrockLlmTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/BedrockLlmTest.java) · [Unit BedrockLegacyFunctionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/BedrockLegacyFunctionTest.java)

### B20

**Vertex token exchange** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

The Vertex adapter uses a bounded service-account exchange. Check token lifetime, refresh isolation, regional or global endpoint selection and identity scope against the selected AISIX key format. Live Google IAM is unverified.

**0.4.0 review · Environment check.** Exercise a controlled contract first. Real service compatibility remains open until the named account and deployment are authorized and tested.

- AISIX OSS — [token_mint.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-vertex/src/token_mint.rs) · [lib.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-vertex/src/lib.rs) · [vertex-secret-shape-error test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/vertex-secret-shape-error-e2e.test.ts)
- Clever JVM — [VertexOAuth](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/VertexOAuth.java) · [VertexLlm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/VertexLlm.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L935)
- Controlled fixtures — [HTTP VertexLlmTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/VertexLlmTest.java)

### B21

**Vertex Gemini tools** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 547 · LlmStructuredOutput.java](https://github.com/funky-eyes/clever/blob/04cc6ef59a6146607b0be6e23ed96bb2c8720024/core/src/main/java/icu/funkye/clever/llm/LlmStructuredOutput.java) For eligible Vertex Gemini Chat targets JSON object and JSON Schema requests set a JSON response MIME type. The latter carries responseJsonSchema. Bedrock JSON Schema selection is model-specific. Buffered cases on the selected Claude IDs use InvokeModel and streams use Converse.
- [PR 547 · VertexLlmTest.java](https://github.com/funky-eyes/clever/blob/2818605984e0c0e33dbdc17f7c07aafb6bc5ac41/core/src/test/java/icu/funkye/clever/llm/VertexLlmTest.java) The controlled Vertex fixture checks both Chat transports, unsupported options before OAuth and a cached object response with a fresh target check. It cannot validate real credentials, deployed model support or all SDK combinations.

**Pinned comparison**

Both translators handle native Gemini function calls on a supported Vertex Chat route. The check covers the presence of this translation. Nested schema details, generation versions and replayed thought signatures remain separate.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-vertex/src/bridge.rs) · [wire.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-vertex/src/wire.rs) · [vertex-gemini-function-calling test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/vertex-gemini-function-calling-e2e.test.ts)
- Clever JVM — [VertexGeminiWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/VertexGeminiWire.java) · [VertexLlm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/VertexLlm.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L935)
- Controlled fixtures — [HTTP VertexLlmTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/VertexLlmTest.java) · [Unit VertexLegacyFunctionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/VertexLegacyFunctionTest.java)

### B22

**Vertex native Claude** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever has controlled native Claude message and count contracts. Compare raw prediction paths, beta filters, token-count options, preserved reasoning state and usage for each eligible publisher and model.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [native.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-vertex/src/native.rs) · [messages.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/messages.rs) · [count_tokens.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/count_tokens.rs) · [messages-cross-provider-extras test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-cross-provider-extras-e2e.test.ts)
- Clever JVM — [VertexLlm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/VertexLlm.java) · [AnthropicMessages](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicMessages.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L935)
- Controlled fixtures — [HTTP VertexLlmTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/VertexLlmTest.java)

### B23

**Anthropic adapter** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both translate a supported Chat request to the Messages wire and return a Chat completion. The claim covers the basic text conversion only. Endpoint selection, custom tools and usage need separate checks.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-anthropic/src/bridge.rs) · [wire.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-anthropic/src/wire.rs) · [anthropic-upstream test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/anthropic-upstream-e2e.test.ts)
- Clever JVM — [AnthropicChat](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicChat.java) · [AnthropicEvents](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicEvents.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L950)
- Controlled fixtures — [Unit AnthropicChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicChatTest.java) · [Runtime smoke_llm_anthropic.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_anthropic.py)

### B24

**Anthropic managed platforms** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Compare the selected native route, endpoint-derived credential handling, version fields and caller options. Clever chooses native eligibility from model and endpoint. The basic Chat conversion does not establish platform compatibility.

**0.4.0 review · Environment check.** Exercise a controlled contract first. Real service compatibility remains open until the named account and deployment are authorized and tested.

- AISIX OSS — [platform.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-anthropic/src/platform.rs) · [claude-platform-native-messages test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/claude-platform-native-messages-e2e.test.ts)
- Clever JVM — [AnthropicChat](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicChat.java) · [AnthropicMessages](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicMessages.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L950)
- Controlled fixtures — [Unit AnthropicChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicChatTest.java) · [Unit AnthropicMessagesTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicMessagesTest.java)

### B25

**Automatic prompt-cache breakpoints** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both expose opt-in automatic prompt-cache markers. The scoped case uses an eligible system block and final text message and preserves a caller-supplied marker. Read and write prices remain separate.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-anthropic/src/bridge.rs) · [anthropic-upstream test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/anthropic-upstream-e2e.test.ts)
- Clever JVM — [AnthropicPromptCache](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicPromptCache.java) · [AnthropicChat](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicChat.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L971)
- Controlled fixtures — [Unit AnthropicPromptCacheTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicPromptCacheTest.java) · [Unit AnthropicChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicChatTest.java)

### B26

**Official Google model endpoint** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever offers a dedicated Gemini adapter as well as Vertex and translated Chat. Compare API keys, origins, model eligibility and action names on the intended adapter. A controlled Google client does not establish production model availability.

**0.4.0 review · Environment check.** Exercise a controlled contract first. Real service compatibility remains open until the named account and deployment are authorized and tested.

- AISIX OSS — [gemini.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/gemini.rs) · [wire.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-openai/src/wire.rs) · [gemini-native test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-native-e2e.test.ts) · [gemini-content test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-content-e2e.test.ts)
- Clever JVM — [GoogleGemini](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GoogleGemini.java) · [GeminiGenerateContent](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GeminiGenerateContent.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1581)
- Controlled fixtures — [HTTP GeminiGenerateHttpContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/GeminiGenerateHttpContractTest.java) · [Runtime smoke_llm_gemini.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_gemini.py)

### B27

**Cohere Foundry registration** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 546 · AzureCohere.java](https://github.com/funky-eyes/clever/blob/4a3e25ddfdfd3648cff9458a1eb0bed096148c3f/core/src/main/java/icu/funkye/clever/llm/AzureCohere.java) Foundry Cohere sends the requested float or Base64 embedding encoding upstream. Only text inputs are accepted, with at most 96 texts per request. The result envelope must match the selected encoding.

**Pinned comparison**

AISIX opts into Cohere on the Azure OpenAI key. Clever selects a dedicated Azure Cohere adapter for embeddings or rerank. Match the deployment, model capability and input purpose before comparing vector output.

**0.4.0 review · Retain design.** Preserve explicit adapter, capability and target selection. Translate each provider URL and surface declaration independently during migration.

- AISIX OSS — [provider_key.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/provider_key.rs) · [cohere.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-azure-openai/src/cohere.rs) · [cohere-provider-routes test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cohere-provider-routes-e2e.test.ts)
- Clever JVM — [AzureCohere](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AzureCohere.java) · [LlmRegistry](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L640)
- Controlled fixtures — [HTTP OpenAiRerankContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiRerankContractTest.java) · [Unit OpenAiEmbeddingsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiEmbeddingsTest.java)

### B28

**Compatible-provider error mapping** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever maps provider and transport failures to gateway errors and suppresses provider text. Compare status, retry eligibility, timeout handling and redaction on each wire. HTTP success with an error object is a separate case.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [error.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/error.rs) · [error_translate.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/error_translate.rs) · [upstream-401-error-code test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/upstream-401-error-code-e2e.test.ts) · [invalid-upstream-credentials-401 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/invalid-upstream-credentials-401-e2e.test.ts) · [upstream-empty-error-body test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/upstream-empty-error-body-e2e.test.ts) · [upstream-error-body-stall test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/upstream-error-body-stall-e2e.test.ts)
- Clever JVM — [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L436)
- Controlled fixtures — [Unit OpenAiChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatTest.java) · [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java)

### B29

**Upstream request identity and throttling** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450) · [#449](https://github.com/funky-eyes/clever/issues/449)

Check which request identifiers are logged, which appear in an authorized explanation, and how a provider retry hint affects downstream headers and cooldown. A local quota rejection and a forwarded provider throttle have different sources.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [request_id.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/request_id.rs) · [upstream-request-id-on-errors test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/upstream-request-id-on-errors-e2e.test.ts) · [upstream-retry-after-passthrough test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/upstream-retry-after-passthrough-e2e.test.ts) · [provider-request-id-logging test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/provider-request-id-logging-e2e.test.ts)
- Clever JVM — [LlmProviderThrottle](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmProviderThrottle.java) · [LlmRateLimitHeaders](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRateLimitHeaders.java) · [LlmRequestExplanation](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmRequestExplanation.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1098)
- Controlled fixtures — [Unit LlmProviderThrottleTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProviderThrottleTest.java) · [HTTP LlmSecurityAuditHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmSecurityAuditHttpTest.java)

### B30

**Single deadline across attempts** · Unverified · P2 · [#449](https://github.com/funky-eyes/clever/issues/449)

Verify inherited model and group deadlines, an explicit zero, per-target overrides and streaming chunk or full-body timeouts. Clever bounds target attempts by remaining request time. Compare wall time during fallback rather than just configured numbers.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [attempt.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/attempt.rs) · [stream_timeout.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/stream_timeout.rs) · [upstream-timeout-defaults test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/upstream-timeout-defaults-e2e.test.ts) · [downstream-new-connection-timeout test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/downstream-new-connection-timeout-e2e.test.ts)
- Clever JVM — [LlmTargetTimeouts](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmTargetTimeouts.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L85)
- Controlled fixtures — [HTTP LlmTargetTimeoutHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmTargetTimeoutHttpTest.java) · [Unit LlmDispatchDeadlineTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmDispatchDeadlineTest.java)

## Chat and text completions

### H01

**Indexed alternatives** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both have cases for two choices on an OpenAI-compatible request. Clever orders buffered choices by index and tracks stream completion separately for each. The check excludes active Chat policy, audio and translated targets.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [param-handling-by-target-contract test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/param-handling-by-target-contract-e2e.test.ts)
- Clever JVM — [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [OpenAiStreamChunks](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiStreamChunks.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L436)
- Controlled fixtures — [Unit OpenAiMultiChoiceStreamTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiMultiChoiceStreamTest.java) · [Unit OpenAiChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatTest.java) · [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java)

### H02

**Token log probabilities** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both expose choice-level log probabilities on a compatible Chat wire. Verify content and refusal arrays, empty values and malformed alternatives separately. Clever excludes unsupported targets and bypasses response caching.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [param-handling-by-target-contract test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/param-handling-by-target-contract-e2e.test.ts)
- Clever JVM — [OpenAiChatLogprobs](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatLogprobs.java) · [OpenAiStreamChunks](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiStreamChunks.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L436)
- Controlled fixtures — [Unit OpenAiChatLogprobsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatLogprobsTest.java) · [Unit OpenAiStreamTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiStreamTest.java)

### H03

**Refusals and annotations** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX exercises extra choice fields including refusal and web annotations. Compare the exact fields retained on buffered and streamed answers, including empty content and malformed extras. Indexed choices alone do not prove preservation.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [param-handling-by-target-contract test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/param-handling-by-target-contract-e2e.test.ts)
- Clever JVM — [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [OpenAiChatContent](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatContent.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L436)
- Controlled fixtures — [Unit OpenAiChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatTest.java) · [Unit OpenAiStreamTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiStreamTest.java)

### H04

**Mid-conversation instructions** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Check the opening system block and each later developer or system message on every bridge. Clever groups tool results before subsequent instructions. A native system field cannot represent an arbitrary conversation order by itself.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [model.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/model.rs) · [chat-developer-role-native-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-developer-role-native-providers-e2e.test.ts) · [messages-system-role test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-system-role-e2e.test.ts)
- Clever JVM — [LlmInstructionPolicy](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmInstructionPolicy.java) · [LlmInstructionHistory](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmInstructionHistory.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1686)
- Controlled fixtures — [Unit LlmInstructionPolicyTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmInstructionPolicyTest.java) · [Unit LlmInstructionHistoryTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmInstructionHistoryTest.java) · [Unit AnthropicChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicChatTest.java)

### H05

**Function calls and results** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both implement declared function calls and correlated results. This checks the presence of the round trip. Revalidate unique names, schema restrictions, tool choices and response argument framing per provider.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [tool_calls.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/tool_calls.rs) · [tools-cross-provider test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/tools-cross-provider-e2e.test.ts) · [tool-choice-without-tools test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/tool-choice-without-tools-e2e.test.ts)
- Clever JVM — [OpenAiTools](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiTools.java) · [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L557)
- Controlled fixtures — [Unit OpenAiToolsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiToolsTest.java) · [Runtime smoke_llm_tools.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_tools.py)

### H06

**Legacy OpenAI functions** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both carry a declared legacy function and its JSON arguments on the OpenAI wire, including streamed fragments. Clever limits the accepted shapes and validates argument completion. Cross-provider translation has its own eligibility rules.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [tool_calls.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/tool_calls.rs) · [param-handling-by-target-contract test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/param-handling-by-target-contract-e2e.test.ts)
- Clever JVM — [OpenAiTools](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiTools.java) · [OpenAiStreamChunks](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiStreamChunks.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-aisix-legacy-functions.md)
- Controlled fixtures — [Unit OpenAiLegacyCompatibilityTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiLegacyCompatibilityTest.java) · [Unit OpenAiLegacyFunctionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiLegacyFunctionTest.java) · [HTTP OpenAiLegacyFunctionHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiLegacyFunctionHttpTest.java) · [Runtime smoke_llm_legacy_functions.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_legacy_functions.py)

### H07

**Translated legacy functions** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever covers a single-choice subset on the dedicated Anthropic adapter, selected Vertex models and Bedrock Converse. Compare unsupported histories, forced selection, parallel calls, retry and malformed stream fragments by adapter.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-anthropic/src/bridge.rs) · [bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-vertex/src/bridge.rs) · [bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-bedrock/src/bridge.rs) · [param-handling-claude-bridges test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/param-handling-claude-bridges-e2e.test.ts) · [param-handling-vertex-gemini test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/param-handling-vertex-gemini-e2e.test.ts)
- Clever JVM — [AnthropicChat](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicChat.java) · [BedrockConverse](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/BedrockConverse.java) · [VertexLlm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/VertexLlm.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L557)
- Controlled fixtures — [Unit AnthropicLegacyChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicLegacyChatTest.java) · [Unit AnthropicLegacyHistoryTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicLegacyHistoryTest.java) · [Unit BedrockLegacyFunctionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/BedrockLegacyFunctionTest.java) · [Unit VertexLegacyFunctionTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/VertexLegacyFunctionTest.java)

### H08

**Parallel tool deltas** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX tests per-call indices on a Gemini-compatible stream. Compare fragmentation, interleaved calls, duplicate indices, finish reasons and incomplete JSON before emitting a tool block on either gateway.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [tool_calls.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-gateway/src/tool_calls.rs) · [gemini-openai-compat-parallel-tool-calls test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-openai-compat-parallel-tool-calls-e2e.test.ts) · [anthropic-stream-tool-calls test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/anthropic-stream-tool-calls-e2e.test.ts)
- Clever JVM — [OpenAiStreamChunks](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiStreamChunks.java) · [OpenAiAnthropicEvents](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiAnthropicEvents.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L557)
- Controlled fixtures — [Unit OpenAiStreamTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiStreamTest.java) · [Unit OpenAiAnthropicBridgeTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiAnthropicBridgeTest.java)

### H09

**JSON Schema output on translated Chat** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

**[Later evidence](evidence.md)**

- [PR 547 · LlmStructuredOutput.java](https://github.com/funky-eyes/clever/blob/04cc6ef59a6146607b0be6e23ed96bb2c8720024/core/src/main/java/icu/funkye/clever/llm/LlmStructuredOutput.java) For eligible Vertex Gemini Chat targets JSON object and JSON Schema requests set a JSON response MIME type. The latter carries responseJsonSchema. Bedrock JSON Schema selection is model-specific. Buffered cases on the selected Claude IDs use InvokeModel and streams use Converse.
- [PR 547 · VertexLlmTest.java](https://github.com/funky-eyes/clever/blob/2818605984e0c0e33dbdc17f7c07aafb6bc5ac41/core/src/test/java/icu/funkye/clever/llm/VertexLlmTest.java) The controlled Vertex fixture checks both Chat transports, unsupported options before OAuth and a cached object response with a fresh target check. It cannot validate real credentials, deployed model support or all SDK combinations.
- [PR 547 · BedrockBatchHttpTest.java](https://github.com/funky-eyes/clever/blob/2818605984e0c0e33dbdc17f7c07aafb6bc5ac41/core/src/test/java/icu/funkye/clever/llm/BedrockBatchHttpTest.java) Controlled HTTP covers binary Converse events, translated Claude schemas, conflicting success and error fields, ordered Titan invocations, per-item quota and registration checks, fallback and failure after partial success. Real Bedrock and cloud authorization remain unverified.

**Pinned comparison**

AISIX exercises Gemini response MIME and JSON Schema translation. Clever documents structured output for an eligible compatible Chat wire. Recheck eligibility before relying on any translated-provider schema enforcement.

**0.4.0 review · Close gap.** Retest the later Vertex and Bedrock format conversions with the intended models. Compare MIME, translated schema, fallback and unsupported combinations before enabling client traffic.

- AISIX OSS — [bridge.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-vertex/src/bridge.rs) · [provider-structured-output test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/provider-structured-output-e2e.test.ts)
- Clever JVM — [OpenAiChatJson](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatJson.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [VertexGeminiWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/VertexGeminiWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L575)
- Controlled fixtures — [Unit OpenAiChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatTest.java) · [HTTP VertexLlmTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/VertexLlmTest.java) · [Runtime smoke_llm_structured_output.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_structured_output.py)

### H10

**Reasoning effort and token ceilings** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Compare effective token limits and preserved reasoning content after an effort rewrite. Distinguish native reasoning tokens, visible text and reasoning state. Matching rule precedence alone gives no provider-level guarantee.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [effort_mapping.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/effort_mapping.rs) · [reasoning-effort-translation test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/reasoning-effort-translation-e2e.test.ts) · [reasoning-model-token-cap-936 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/reasoning-model-token-cap-936-e2e.test.ts) · [deepseek-reasoning-content test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/deepseek-reasoning-content-e2e.test.ts)
- Clever JVM — [LlmEffortMapping](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmEffortMapping.java) · [OpenAiChatAdapter](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAdapter.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L607)
- Controlled fixtures — [Unit LlmEffortMappingTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmEffortMappingTest.java) · [Unit OpenAiChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatTest.java) · [Runtime smoke_llm_reasoning.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_reasoning.py)

### H11

**Chat images and remote input** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX exercises provider-specific downloads and URL-to-bytes transformations. Clever Chat accepts supported inline images or HTTPS image URLs with constrained fields and applies adapter eligibility. Responses has separate download rules.

**0.4.0 review · Retain design.** Keep the explicit media allowlist and download bounds. Prepare accepted inline media or an approved host if the previous path used remote conversion.

- AISIX OSS — [remote_media.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-openai/src/remote_media.rs) · [chat-media-parts-native-providers test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-media-parts-native-providers-e2e.test.ts) · [vision-messages-edges test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/vision-messages-edges-e2e.test.ts)
- Clever JVM — [OpenAiChatContent](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatContent.java) · [BedrockConverse](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/BedrockConverse.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L490)
- Controlled fixtures — [Unit OpenAiChatContentTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatContentTest.java) · [Unit BedrockDocumentsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/BedrockDocumentsTest.java) · [Runtime smoke_llm_multimodal.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_multimodal.py)

### H12

**Chat audio input** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Compare WAV and MP3 shape, text-only output selection, supported Chat models and the accounting of audio input. Verify decoded-limit and malformed media failures before sending data.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [audio-chat-style-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/audio-chat-style-usage-e2e.test.ts) · [chat-usage-audio-tokens test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-usage-audio-tokens-e2e.test.ts)
- Clever JVM — [OpenAiChatAudio](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAudio.java) · [OpenAiChatContent](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatContent.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L507)
- Controlled fixtures — [HTTP OpenAiChatAudioContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatAudioContractTest.java)

### H13

**Streaming audio output** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both carry streamed audio deltas on a compatible Chat wire. The Clever stream subset selects PCM16. Check transcript assembly, final usage, format support and interruption independently.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [chat-stream-audio test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-stream-audio-e2e.test.ts) · [chat-usage-audio-tokens test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-usage-audio-tokens-e2e.test.ts)
- Clever JVM — [OpenAiChatAudio](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiChatAudio.java) · [OpenAiStreamChunks](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiStreamChunks.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L531)
- Controlled fixtures — [HTTP OpenAiChatAudioContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiChatAudioContractTest.java)

### H14

**Usage-only stream frames** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450) · [#446](https://github.com/funky-eyes/clever/issues/446)

Compare upstream include-usage injection with the caller's own choice. Test the final empty-choice usage frame, an abort before it, and optional provider annotations. Usage may be accounted even when the caller omits it.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [chat.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs) · [chat-stream-forced-include-usage-2028 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-stream-forced-include-usage-2028-e2e.test.ts) · [chat-bridge-include-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-bridge-include-usage-e2e.test.ts) · [chat-bridge-include-usage-abort test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-bridge-include-usage-abort-e2e.test.ts)
- Clever JVM — [OpenAiStreams](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiStreams.java) · [OpenAiStreamChunks](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiStreamChunks.java) · [LlmSseSummary](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSseSummary.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L630)
- Controlled fixtures — [Unit OpenAiStreamTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiStreamTest.java) · [Unit OpenAiMultiChoiceStreamTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiMultiChoiceStreamTest.java) · [Runtime smoke_llm_stream_transports.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_stream_transports.py)

### H15

**Stream completion and interruption** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever checks a terminal event and stops retry once output is committed. Compare malformed frames, incomplete choices, cancellation, stalls before first output, late errors and the resulting attempt records.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [sse_diagnostics.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/sse_diagnostics.rs) · [cancel.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/cancel.rs) · [stream-terminal-status test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/stream-terminal-status-e2e.test.ts) · [client-cancel-usage-1571 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/client-cancel-usage-1571-e2e.test.ts) · [streaming-edges test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/streaming-edges-e2e.test.ts)
- Clever JVM — [OpenAiSseDecoder](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiSseDecoder.java) · [OpenAiStreams](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiStreams.java) · [LlmSseSummary](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/LlmSseSummary.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-sse-diagnostics.md)
- Controlled fixtures — [Unit OpenAiStreamTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiStreamTest.java) · [HTTP LlmTargetTimeoutHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmTargetTimeoutHttpTest.java) · [Runtime smoke_llm_stream_transports.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_stream_transports.py)

### H16

**Legacy text streaming** · Difference · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX rejects streaming text completions before dispatch. Clever supports bounded choices and SSE on eligible compatible providers. An accepted streamed completion is a client-visible extension.

**0.4.0 review · Retain design.** Keep the separately authorized Clever extension and test the older request form. Flag clients that expect the AISIX rejection or absence.

- AISIX OSS — [completions.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/completions.rs) · [completions-legacy test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/completions-legacy-e2e.test.ts)
- Clever JVM — [OpenAiTextCompletions](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiTextCompletions.java) · [OpenAiStreams](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiStreams.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L772)
- Controlled fixtures — [Unit OpenAiTextCompletionsTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiTextCompletionsTest.java) · [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java) · [Runtime smoke_llm_completions.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_completions.py)

## Messages and Gemini

### H17

**Messages request and error envelopes** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Check caller credential form, API version, model alias, tool schemas, provider beta options and the status and type of every error. Clever separates stable and native-only options.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [messages.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/messages.rs) · [messages-cross-provider-extras test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-cross-provider-extras-e2e.test.ts) · [messages-guardrail-error-code-726 test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-guardrail-error-code-726-e2e.test.ts)
- Clever JVM — [AnthropicMessages](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicMessages.java) · [OpenAiApi](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L981)
- Controlled fixtures — [Unit AnthropicMessagesTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicMessagesTest.java) · [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java)

### H18

**Messages through Chat** · Verified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Both have a translation path for stable text, declared tools and correlated tool results. Clever buffers translated tool arguments until they form JSON objects. Other content types and provider extensions are outside this check.

**0.4.0 review · Regression.** Retest the specific property above on the candidate. Preserve the stated boundary when reporting the result.

- AISIX OSS — [messages.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/messages.rs) · [anthropic-content-blocks-cross-provider test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/anthropic-content-blocks-cross-provider-e2e.test.ts) · [anthropic-tools-cross-provider test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/anthropic-tools-cross-provider-e2e.test.ts)
- Clever JVM — [OpenAiAnthropicBridge](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiAnthropicBridge.java) · [OpenAiAnthropicEvents](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiAnthropicEvents.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L981)
- Controlled fixtures — [Unit OpenAiAnthropicBridgeTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/OpenAiAnthropicBridgeTest.java) · [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java)

### H19

**Messages cache and delta usage** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450) · [#446](https://github.com/funky-eyes/clever/issues/446)

Compare initial and delta-only token counts, provider cache creation and read fields and the end-of-message marker. Check accounting once per successful attempt, including interrupted streams.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [messages.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/messages.rs) · [messages-openai-cache-tokens test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-openai-cache-tokens-e2e.test.ts) · [messages-cross-provider-stream-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-cross-provider-stream-usage-e2e.test.ts) · [messages-stream-delta-only-usage test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-stream-delta-only-usage-e2e.test.ts)
- Clever JVM — [AnthropicMessageEvents](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicMessageEvents.java) · [AnthropicOutputEvents](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicOutputEvents.java) · [AnthropicMessages](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicMessages.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L981)
- Controlled fixtures — [Unit AnthropicMessagesTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicMessagesTest.java) · [Unit AnthropicChatTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicChatTest.java) · [Runtime smoke_llm_anthropic.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_anthropic.py)

### H20

**Messages reasoning history** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX has a key-bound reasoning state fixture. Clever has native beta history forwarding with synthetic signatures. Cross-key behavior, live signature acceptance and equivalent state ownership remain unverified.

**0.4.0 review · Environment check.** Exercise a controlled contract first. Real service compatibility remains open until the named account and deployment are authorized and tested.

- AISIX OSS — [messages.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/messages.rs) · [messages-reasoning-state-envelope test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-reasoning-state-envelope-e2e.test.ts)
- Clever JVM — [AnthropicMessages](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicMessages.java) · [OpenAiAnthropicBridge](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/OpenAiAnthropicBridge.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L981)
- Controlled fixtures — [Unit AnthropicMessagesTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/AnthropicMessagesTest.java) · [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java)

### H21

**Count-only model eligibility** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever separates a native count operation from Chat translation and tests model and quota denial. Check each provider's path and fallback, historical tool blocks and beta selection before using the count as an estimate.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [count_tokens.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/count_tokens.rs) · [anthropic-count-tokens test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/anthropic-count-tokens-e2e.test.ts) · [provider-key-apis test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/provider-key-apis-e2e.test.ts)
- Clever JVM — [AnthropicMessages](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/AnthropicMessages.java) · [BedrockLlm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/BedrockLlm.java) · [VertexLlm](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/VertexLlm.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1015)
- Controlled fixtures — [HTTP LlmProtocolMatrixHttpTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/LlmProtocolMatrixHttpTest.java) · [HTTP BedrockLlmTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/BedrockLlmTest.java) · [HTTP VertexLlmTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/VertexLlmTest.java)

### H22

**Gemini candidate and tool projection** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Clever allows multiple native candidates and restricts the translated Chat route. Compare multiple tool parts, requested safety settings, candidate finish states and usage on both paths.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [gemini.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/gemini.rs) · [gemini-native test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-native-e2e.test.ts) · [gemini-content test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-content-e2e.test.ts) · [gemini-openai-compat-parallel-tool-calls test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-openai-compat-parallel-tool-calls-e2e.test.ts)
- Clever JVM — [GeminiGenerateRequest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GeminiGenerateRequest.java) · [GeminiGenerateResponse](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GeminiGenerateResponse.java) · [GeminiToolSchema](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GeminiToolSchema.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1581)
- Controlled fixtures — [Unit GeminiGenerateRequestContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/GeminiGenerateRequestContractTest.java) · [Unit GeminiGenerateResponseContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/GeminiGenerateResponseContractTest.java) · [HTTP GeminiGenerateHttpContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/GeminiGenerateHttpContractTest.java)

### H23

**Gemini thought signatures** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

AISIX selects tagged thought signatures by target key on failover and passthrough. Clever fixtures preserve native signatures. Compare replay ownership, key changes and mixed histories separately from raw preservation.

**0.4.0 review · Environment check.** Exercise a controlled contract first. Real service compatibility remains open until the named account and deployment are authorized and tested.

- AISIX OSS — [gemini.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/gemini.rs) · [gemini-ingress-thought-signature-origin test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-ingress-thought-signature-origin-e2e.test.ts) · [gemini-openai-compat-thought-signature test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-openai-compat-thought-signature-e2e.test.ts)
- Clever JVM — [GeminiGenerateRequest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GeminiGenerateRequest.java) · [GeminiGenerateResponse](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GeminiGenerateResponse.java) · [VertexGeminiWire](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/VertexGeminiWire.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1581)
- Controlled fixtures — [HTTP GeminiGenerateHttpContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/GeminiGenerateHttpContractTest.java) · [Unit GeminiGenerateRequestContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/GeminiGenerateRequestContractTest.java)

### H24

**Gemini stream relay** · Unverified · P1 · [#450](https://github.com/funky-eyes/clever/issues/450)

Compare the action and query selector, first-frame timing, terminal candidates, usage and an early client disconnect. A controlled SDK fixture verifies only the configured path and synthetic response.

**0.4.0 review · Controlled comparison.** Run the specified comparison with identical inputs and record both observed outcomes before changing the release assessment.

- AISIX OSS — [gemini.rs](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/gemini.rs) · [gemini-chat-close test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-chat-close-e2e.test.ts) · [gemini-content test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-content-e2e.test.ts) · [gemini-native test](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/gemini-native-e2e.test.ts)
- Clever JVM — [GeminiGenerateContent](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GeminiGenerateContent.java) · [GeminiGenerateResponse](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/main/java/icu/funkye/clever/llm/GeminiGenerateResponse.java) · [Operator guide](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/docs/llm-registry.md?plain=1#L1581)
- Controlled fixtures — [HTTP GeminiGenerateHttpContractTest](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/core/src/test/java/icu/funkye/clever/llm/GeminiGenerateHttpContractTest.java) · [Runtime smoke_llm_gemini.py](https://github.com/funky-eyes/clever/blob/af56118ea7a54a755a61e9b55a198e7df5c5da14/scripts/smoke_llm_gemini.py)
