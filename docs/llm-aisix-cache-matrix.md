# AISIX OSS Chat cache comparison

This is one bounded part of [#443](https://github.com/funky-eyes/clever/issues/443), not a complete LLM parity assessment. AISIX refers to OSS commit [`3061a56`](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3); Clever refers to main commit [`bcb2122`](https://github.com/funky-eyes/clever/tree/bcb21223252bb61894829b50373e66f6c217c8e1). Later changes and open PRs are identified separately. The baseline table compares source. The final section records separate HTTP experiments. [#447](https://github.com/funky-eyes/clever/issues/447) tracks remaining cache differences.

| Capability | AISIX OSS baseline | Clever baseline | Status / evidence |
| --- | --- | --- | --- |
| Policy and scope | Enabled policy matches all, model, or API key; its scope can isolate by API key or share within an environment. | Configured Chat policy; the key always includes caller identity, team, model, policy version and selected route revisions. | **Confirmed difference:** environment-wide cross-caller reuse is not equivalent. [AISIX policy selection and key](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L2690-L2781); [Clever key](https://github.com/funky-eyes/clever/blob/bcb21223252bb61894829b50373e66f6c217c8e1/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java#L91-L125). |
| TTL | Policy TTL permits 1–604800 seconds; default 3600. | Maximum 3600 seconds. | **Baseline difference, addressed later:** [#451](https://github.com/funky-eyes/clever/pull/451) raised the limit to 604800 after this Clever baseline. [AISIX policy](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/cache_policy.rs); [Clever registry](https://github.com/funky-eyes/clever/blob/bcb21223252bb61894829b50373e66f6c217c8e1/core/src/main/java/icu/funkye/clever/llm/LlmRegistry.java#L486). |
| Exact request eligibility | The cache key fingerprints message content, model, sampling parameters and extra fields. | Cache accepts a bounded list of request fields, plain text messages and failover routes. | **Confirmed difference:** additional fields or message shapes can bypass Clever's cache; equivalent coverage of every AISIX field and response shape remains to be tested. [AISIX key](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/key.rs); [Clever eligibility](https://github.com/funky-eyes/clever/blob/bcb21223252bb61894829b50373e66f6c217c8e1/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java#L128-L141). |
| Semantic inputs | Embeds all eligible messages with escaped role and boundary markers; accepts text-only content blocks. Messages with non-text blocks or extra tool-related fields bypass semantic matching. | Embeds a single nonblank plain-text user message, up to 1024 UTF-16 code units; histories and content block arrays bypass semantic matching. | **Baseline difference, partially addressed later:** [#454](https://github.com/funky-eyes/clever/pull/454) added opt-in bounded plain-text history; text blocks, limits and default behavior still require separate comparison. [AISIX text conversion](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/key.rs#L156-L212); [Clever text conversion](https://github.com/funky-eyes/clever/blob/bcb21223252bb61894829b50373e66f6c217c8e1/core/src/main/java/icu/funkye/clever/llm/LlmSemanticChatCache.java). |
| Semantic candidate scope | Candidate fingerprint excludes messages and includes model, sampling options, extras, policy, generation and optional caller scope. | Semantic namespace includes the request shape with message content blanked, caller and route/embedding revisions. | **Confirmed difference:** the candidate sets need not coincide. [AISIX scope](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/key.rs#L110-L145); [Clever namespace](https://github.com/funky-eyes/clever/blob/bcb21223252bb61894829b50373e66f6c217c8e1/core/src/main/java/icu/funkye/clever/llm/LlmSemanticChatCache.java). |
| Streaming | Streaming responses are not cached. | Streaming requests/responses are ineligible. | A [paired HTTP test](#streaming-and-buffered-responses) confirmed bypass for three streams around a buffered hit. [AISIX path](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L2656-L2662); [Clever path](https://github.com/funky-eyes/clever/blob/bcb21223252bb61894829b50373e66f6c217c8e1/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java). |
| Request cache control | Bare `no-cache` skips reads; bare `no-store` suppresses writes. | The same controls apply to both layers. | **Source-aligned for bare directives;** parsing quoted comma-containing values differs, so do not generalize to every header form. [AISIX parser](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L972-L999); [Clever parser](https://github.com/funky-eyes/clever/blob/bcb21223252bb61894829b50373e66f6c217c8e1/core/src/main/java/icu/funkye/clever/llm/LlmCacheControl.java). |
| Chat diagnostics (follow-up to the baseline) | [Hit metadata](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L3089-L3103) and [fresh responses](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L3755-L3777) use optional `x-aisix-cache*` headers. | [Opt-in diagnostics](llm-registry.md#exact-chat-response-cache) include the layer, four-decimal semantic score, eligible misses including cold `no-store`, and bypasses. | Clever retains its `x-clever-cache*` names and distinct `semantic-hit` status. The default still exposes legacy status headers. [HTTP tests](../core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) use a controlled embedding upstream. |
| Shared backend | Memory or Redis selected by policy; unavailable configured Redis does not silently fall back to local memory. | Memory or JDBC shared cache backed by PostgreSQL/MySQL, plus automatic selection. | **Different implementations:** equivalent multi-replica expiry, failure, purge and recovery behavior remains to be demonstrated, including Redis vector search and database restarts. See the [exact-cache interruption tests](#shared-storage-interruption). [AISIX selection](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L2730-L2754); [Clever replica contract](llm-replica-contract.md). |

Release evidence still needed includes management defaults, remaining header differences, non-text eligibility and safe tool replay, eviction across policies, purge races, guardrail ordering, metrics, error and outage behavior, and hosted embedding interoperability. A matching row above is scoped to the stated property, not a claim that the complete feature is equivalent.

Clever's in-memory cache now removes the corresponding vector when a reply is replaced, expires or leaves the cache. In a [two-entry HTTP test](../core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java), the closest reply was evicted while another qualified at 0.9988 against a threshold of 0.98. The previous implementation made a fourth Chat call. The gateway now serves the live candidate and the next identical request hits the exact copy. [Unit tests](../core/src/test/java/icu/funkye/clever/llm/LlmSemanticChatCacheTest.java) also cover byte pressure, refreshing without an embedding and the original expiry boundary after promotion. The JDBC backend is unchanged. The [eviction experiment](#which-answer-survives-eviction) below compares this behavior with a running AISIX server.

After the baseline, enabling `semantic_cache.include_history` also permits nonempty arrays of text-only Chat content blocks in the existing bounded semantic cache path. Text blocks are concatenated for embedding; other media and malformed blocks remain ineligible. Exact cache lookup and its pre-replay authorization recheck use the same policy and caller-scoped key. This opt-in does not change the default cache eligibility, and it does not establish equal candidate scopes, length limits or live embedding interoperability with AISIX.

The exact Chat cache has a separate startup opt-in for text-only content block arrays. Exact caching for plain-string history is unchanged. Set `clever.llm.cache.exact.text.blocks=true` or `CLEVER_LLM_CACHE_EXACT_TEXT_BLOCKS=true` on every replica. It defaults to `false`, is read once at startup and requires a positive exact-cache TTL. It covers a nonblank single prompt or a role-labelled and escaped transcript of at most 1,024 UTF-16 units. The original canonical request fingerprint preserves block order and boundaries. The setting alone does not trigger embeddings. The existing `semantic_cache.include_history` path is unchanged even when this flag is false. Turning the flag off does not purge stored rows. AISIX's [key fingerprint](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/key.rs) already covers text-only content blocks. See the [Clever HTTP fixture](../core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) for the current test scope.

A second, independent startup opt-in covers JSON object responses. Set `clever.llm.cache.exact.json.object=true` or `CLEVER_LLM_CACHE_EXACT_JSON_OBJECT=true` on each replica. It defaults to `false`, is read once at startup and requires a positive exact-cache TTL. When enabled, the exact-only memory or JDBC cache accepts plain-string prompts whose request sets `response_format.type=json_object`. The opt-in does not use embeddings or semantic matching. Enabling both settings also admits the bounded text-only block arrays described above. The semantic `include_history` option alone cannot enable JSON block reuse. The key retains block boundaries and order, so a string and a block containing that string have distinct entries. Tools, media, streaming and `json_schema` remain ineligible. A reply is stored only when its single choice stops with `finish_reason: stop` and its assistant content is exactly one valid JSON object. The same check runs again before a stored reply is replayed, so a row that no longer satisfies it is not served. Stored rows keep the existing schema, and turning the flag off does not purge them. The [JSON object experiment](#json-object-requests) below covers the pinned AISIX gateway with semantic caching enabled.

A separate startup switch, `CLEVER_LLM_CACHE_EXACT_EXTENDED_TEXT=true`, enables [additional caller-scoped exact replies](llm-registry.md#exact-chat-response-cache). With an eligible prompt and a positive TTL, Clever can replay a single empty `stop`, a `stop` with null content and a nonblank refusal, or nonblank text ending in `length`. The [two-pool HTTP fixture](../core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) covers these cases and verifies isolation from a second caller and from replicas using the default settings. These outcomes cannot populate a semantic match. Mixed refusals, tool calls and multiple choices remain outside this option. The historical tables below retain the settings and observations of the original comparison.

Clever bypasses both cache layers for ambiguous `Cache-Control` fields. This applies when `no-cache` or `no-store` has an argument, even an empty one, or when a directive name or an unquoted argument is not a nonempty HTTP token. For example, `no-cache no-store` and `ext=token no-cache` lack a separating comma. Embedded quotes in a token, trailing text after a quoted value and unterminated quoted values also cause bypass. The gateway still runs inference but skips cache reads, embedding probes and writes. This is a Clever-specific safeguard.

Empty list members are ignored. Valid extensions such as `ext="a, no-store"` can include commas and escaped quotes. Bare controls outside quoted values retain their usual effect. The [pinned AISIX parser](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L972-L999) splits at commas and checks for bare controls. It does not apply the same validation.

Clever also checks the decoded keys and values inside a JSON-object reply. A lone surrogate escape inside that object prevents reuse. The original caller still gets the upstream answer, and a later request goes upstream again. The same check treats an existing malformed shared entry as a miss. Valid pairs and literal backslash text remain eligible. The pinned AISIX comparison does not establish how it handles these inputs.

Clever also checks decoded plain assistant text in a reply. An unpaired surrogate in that text prevents memory or JDBC cache writes and shared exact or semantic replay, yet the fresh upstream reply is still returned. Valid surrogate pairs and literal backslash-u text remain eligible. This is not a claim of AISIX parity and it introduces no storage migration. The JSON-object rule above is separate.

An unpaired surrogate in any message’s decoded text bypasses exact and semantic caches, including the embedding probe. The Chat request can still go upstream. Clever checks each text block separately, so a high surrogate at the end of one block cannot pair with a low surrogate in the next. Valid pairs within one block and literal backslash-u text remain eligible. The same bypass applies to a `stop` string or any element of a `stop` array containing an unpaired surrogate.

Clever rejects a buffered Chat reply if `message.refusal` has a value other than a string or null. Earlier versions could drop a malformed refusal and cache the remaining answer. Existing entries do not record the discarded field. To invalidate those answers before they expire, purge the affected alias’s cache.

When a reply's final usage totals are inconsistent, the Chat caches decline the write and any shared replay of that reply. Fresh ordinary single-choice completions are still served.

## Local HTTP comparison after the baseline

Both gateways used an in-memory cache with debug headers enabled. The reference was AISIX OSS `3061a56` with isolated etcd. Clever used its Netty route with H2, the default caller partition and `include_history=true`. Disposable probes used the [Clever HTTP fixture](../core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) and [AISIX semantic fixture](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-semantic-e2e.test.ts).

### Local model inference

Two [llama.cpp b13360](https://github.com/ggml-org/llama.cpp/releases/tag/b13360) processes served [Qwen2.5 0.5B Instruct](https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/tree/9217f5db79a29953eb74d5343926648285ec7e67) and [Nomic Embed Text v1.5](https://huggingface.co/nomic-ai/nomic-embed-text-v1.5-GGUF/tree/0188c9bf409793f810680a5a431e7b899c46104c) on loopback. Both used Q4_K_M weights. The embedding server used mean pooling with 768 dimensions. The gateways used a cosine threshold of 0.95, the minimum allowed by [Clever](../core/src/main/java/icu/funkye/clever/llm/LlmSemanticChatCache.java). The [AISIX schema](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/cache_policy.schema.json#L87-L93) permits lower values.

Both gateways returned HTTP 200 for all six calls. “What is the capital city of France? Answer with one word.” missed, then hit exactly. Changing “with” to “in” produced a semantic hit followed by an exact hit on repetition. The first prompt under another key missed, as did a question about yellow fruit under the first key. The semantic scores differed (Clever 0.9893, AISIX 0.9909). This run covers local OpenAI-compatible inference only. It leaves hosted providers, long histories, threshold-edge decisions and shared vector stores unverified.

### Single-user role formatting

[AISIX formats each message](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/key.rs#L173-L207) with a role prefix, escaped content and a final line feed. Clever preserves plain text for a single user message by default. A loopback recorder captured the synthetic embedding inputs for the six calls above. At a threshold of 0.99 the difference affected the third request.

| Configuration | Example embedding input (JSON string) | Result for the paraphrase at 0.99 |
| --- | --- | --- |
| Clever default single-user format | `"What is the capital city of France? Answer with one word."` | Miss. The 0.95 run reported 0.9893. |
| AISIX OSS | `"user: What is the capital city of France? Answer with one word.\n"` | Semantic hit, 0.9909 |
| Clever with [`include_user_role=true`](llm-registry.md#exact-chat-response-cache) and history disabled | `"user: What is the capital city of France? Answer with one word.\n"` | Semantic hit, 0.9909 |

With the option enabled, both gateways sent the same four embedding inputs and made the same six cache decisions. The two exact hits needed no embedding. This experiment used one pair of local models and short English prompts. Clever still scopes reuse by caller and policy generation and bounds the formatted text.

### Controlled response shapes

A separate loopback provider returned fixed response shapes with a call counter. Each row used a distinct prompt submitted twice by one caller with exact caching enabled. Counts are provider requests across both calls.

| Request and response | Clever | AISIX |
| --- | --- | --- |
| Single nonempty assistant reply with `stop` | 1, then an exact hit | 1, then an exact hit |
| Declared function and matching tool call | 2, both 200 without cache status | 1, then an exact hit |
| Refusal with null content, empty text, or a `length` finish | 2 per shape, both 200 with misses | 1 per shape, then an exact hit |
| `n=2` with two choices | 0, both 400 because Chat policy actions are active | 1, then an exact hit |

An undeclared tool call or two choices returned for the default single-choice request yielded two upstream calls and two 502s in Clever. AISIX returned a 200 followed by an exact hit in each case. These results distinguish request validation, provider response validation and [cache write eligibility](../core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java). Replaying tool IDs or incomplete outputs needs a separate safety decision.

### Clever shared cache after the baseline

The [two-gateway HTTP fixture](../core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) uses a JDBC cache and controlled Chat and embedding providers. With `cache_scope=team` and `cache_backend=shared`, authorized callers on the same team can reuse exact and semantic replies. A revoked token receives 401 and a token restricted to embeddings receives 403 even when a matching reply is warm.

A stale purge version returns 409 and leaves the warm reply usable. A matching version advances the policy version, preserving the settings and invalidating both lookup paths. When the provider triggers a purge before sending its Chat reply, the gateway returns 409 with `chat_policy_changed`. A retry calls the provider and the peer gateway can reuse the fresh answer. This covers a specific ordering in one JVM. Independent process failures, physical deletion of old rows and equivalent behavior with AISIX Redis remain unverified.

## HTTP comparison with semantic caching enabled

These probes compare [Clever 5311445 (same tree as the tested PR head)](https://github.com/funky-eyes/clever/tree/5311445c8430dae862359f0cb1776d709f7af121) and [AISIX OSS 3061a56](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3). They ran on k3s using a disposable copy of the [Clever Netty fixture](../core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java) with H2 and a separately built AISIX server with file-based resources. Loopback providers numbered Chat replies and returned deterministic embeddings. Both gateways used per-credential memory caching, debug headers, a 300-second TTL and a 0.98 similarity threshold. No external model was involved.

### Which answer survives eviction?

A semantic read changed the eviction victim on Clever. On AISIX the oldest entry still left first.

1. Use a single caller and policy. Set AISIX semantic `max_entries` to 32 to match Clever’s per-namespace limit. Keep exact capacity above 33.
2. Send 32 distinct prompts in order. Map prompt *i* to unit vector *i* in 33 dimensions. In the second scenario only, read the first answer through a different prompt with the same vector.
3. Add the 33rd prompt. Check that the original prompt still hits exactly, then ask a different prompt with the same vector. Use `Cache-Control: no-store` on all probes to prevent writing a new answer or promoting a semantic hit.
4. Start with a fresh cache for each scenario and each candidate. The table shows the semantic results in three runs per gateway.

| Read before insertion 33 | Clever, first / second | AISIX, first / second |
| --- | --- | --- |
| None | miss / hit | miss / hit |
| Semantic hit on the first | hit / miss | miss / hit |

Every hit returned the original numbered answer. Each miss produced Chat call 34. Both original prompts still hit exactly in their respective probes. [Clever updates access order on a match](../core/src/main/java/icu/funkye/clever/llm/LlmSemanticChatCache.java), while [AISIX removes the oldest semantic entry](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/semantic.rs#L224-L242).

Exact-entry pressure is a separate case. With exact capacity two and eight paired writes, Clever still served the last two answers by similarity. After 64 additional exact-only writes it served none of the eight. The same sequence against the compiled AISIX memory **stores** left six of the eight exact keys absent and all eight semantic answers readable. That probe used the Rust cache APIs directly. The first eight writes alone caused no observable exact eviction on AISIX. The number of writes needed to trigger eviction can vary.

### Response shapes and credential isolation

For each row, credential A sent a prompt, repeated it, then sent a different prompt mapped to the same vector. Credential B sent the original twice. Each row used a distinct vector. The figures count upstream Chat calls across the five HTTP requests. Results repeated in three runs.

| Case | Clever | AISIX |
| --- | --- | --- |
| Plain text, normal stop | 2 calls | 2 calls |
| Matching declared tool call | 5 calls, no embedding | 2 calls |
| Refusal with null content, refusal with text, or a length limit | 5 calls per shape | 2 calls per shape |
| Undeclared tool call or two choices when one was requested | 5 calls per shape, HTTP 502 | 2 calls per shape, HTTP 200 |
| Two requested choices with this Chat policy | No calls, HTTP 400 | 2 calls, HTTP 200 |

Each two-call row had one fresh response per credential. A’s repeat hit exactly and the alternative prompt hit semantically. B’s first request missed, then its repeat hit exactly. No tool was executed. Reusing a tool response or a truncated answer requires a separate safety decision.

### JSON object requests

For `response_format.type=json_object`, A sent the same text twice as a string and twice as a single text block. B repeated the string twice. The provider returned a JSON object, an array, or an incomplete object inside the assistant’s text. All outer Chat envelopes were valid.

| Six requests per response shape | Valid object, Chat calls | Array or incomplete object, Chat calls per shape |
| --- | ---: | ---: |
| Clever, JSON option off, either text-block setting | 6 | 6 |
| Clever, JSON option on, text-block option off | 4 | 6 |
| Clever, both options on | 3 | 6 |
| AISIX, semantic policy enabled | 2 | 2 |

Clever issued zero embedding requests for these cases. With both options enabled the string and block had separate exact entries. AISIX reused the first string response for the block via a semantic hit and then an exact hit, including for the array and incomplete object. These counts cover one Clever run per configuration and three AISIX runs. They say nothing about JSON Schema enforcement.

### Streaming and buffered responses

For one prompt, send two streams, two buffered requests, one more stream and one more buffered request. In three runs each gateway made four Chat calls and one embedding call. All three streams returned fresh SSE content and `[DONE]`. The first buffered response was a miss. Both subsequent buffered requests served its original answer by exact lookup, including after the third stream.

### Shared storage interruption

[The Clever database test](../core/src/test/java/icu/funkye/clever/llm/LlmDatabaseOutageHttpTest.java) warms a shared exact reply, confirms a hit and cuts TCP connectivity to PostgreSQL or MySQL. With a usable authorization snapshot the next request goes upstream. After reconnect and deferred settlement, the original answer is readable again. Once revocation is visible the same request returns 401 with no upstream call. See the [replica contract](llm-replica-contract.md).

Two AISIX processes shared a Redis 8.0.2 instance with no vector search. Each credential’s reply was readable by the peer. Cutting both connections produced fresh answers. After reopening the TCP relay, read-only probes kept missing for the first eight seconds. With a 40-second observation window and one-second polling, both processes first served their original replies after 30.7–31.0 seconds in three runs. This is consistent with the [30-second Redis breaker](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-redis/src/lib.rs#L104-L115). All three storage services stayed up during their respective tests. The tests cover different backends and do not establish equal recovery times, Redis vector behavior, hosted-model compatibility or a deployment-wide revocation bound.
