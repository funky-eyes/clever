# AISIX Chat cache: response-shape eligibility

This records a paired, reproducible loopback experiment requested by the review on
[Clever #447](https://github.com/funky-eyes/clever/issues/447). It asks one narrow question for the
exact (L1) Chat response cache: when the upstream returns a particular response shape, does a second
identical request get served from the cache, or is the upstream called again? It compares
[AISIX OSS `3061a56`](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3)
against [Clever `1feb25b`](https://github.com/funky-eyes/clever/tree/1feb25b42cae1e988176dcd085d1d8a611b35983).

For later changes to eligible replies, see the [cache comparison](llm-aisix-cache-matrix.md)
and [check C05](llm-aisix-matrix/checks-1-baseline.md#c05). The observations below apply to the
two pinned revisions.

Four upstream response shapes are exercised: a plain-text reply (the control), a `tool_calls`
reply, a `refusal` reply, and a reply with multiple `choices`. Each shape is requested twice by the
same caller against the same product with the Chat response cache enabled and a synthetic upstream
that counts its own dispatches.

This is evidence and documentation only. Nothing here changes caching behaviour or widens cache
scope. It covers the exact in-memory layer of both products for non-streaming single-request Chat
completions over one OpenAI-compatible endpoint. It does not exercise semantic caching, a shared or
Redis backend, TTL expiry, purge, authorization isolation, streaming, a real provider, or the
prompt-cache token headers used by some providers.

## What counts as evidence

The primary evidence is the **number of dispatches the synthetic upstream actually received**, counted
inside the upstream process itself. A response header (AISIX `x-aisix-cache*`, Clever
`x-clever-cache*`) is secondary: a cache indicator can be absent on a first, uncached reply, so the
absence of a header alone does **not** prove a miss. Every classification below is decided from the
dispatch count; the header is reported only alongside it.

The synthetic upstream numbers each call in the completion ID (`cmpl-<n>`). Plain replies and
the first of multiple choices also include the ordinal in the text (`reply-<n>`). Tool calls and
refusals have null content. The gateway may replace a completion ID when replaying a cached body.

## How each product enables the Chat response cache

### AISIX OSS `3061a56`

AISIX caches a request only when an enabled `cache_policies` document matches it. A policy carries
`backend`, `scope`, `ttl_seconds` and an `applies_to`/`applies_to_model_id` scope
([schema](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/cache_policy.schema.json)).
The reference Vitest cases seed such a policy into etcd; here the same document is supplied through
AISIX's standalone file-based resource source (`resources_file`), which loads the identical resource
shape without etcd or Node tooling
([file-source loader](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-etcd/src/file_source/mod.rs#L1-L25)).
Diagnostic headers are opt-in via `proxy.expose_debug_headers`.

```yaml
cache_policies:
  - id: 44444444-4444-4444-8444-444444444444
    name: probe-exact
    backend: memory
    enabled: true
    scope: api_key
    applies_to_model_id: "22222222-2222-4222-8222-222222222222"
    ttl_seconds: 600
```

### Clever `1feb25b`

Clever caches a Chat alias only when its Chat policy sets a positive `cache_ttl_seconds` (1–604800).
The documented opt-in and the exact-cache eligibility are in
[`docs/llm-registry.md`](llm-registry.md#exact-chat-response-cache). Diagnostic headers are opt-in via
`CLEVER_LLM_CACHE_DEBUG_HEADERS=true` and never enable caching themselves
([`LlmCacheHeaders`](https://github.com/funky-eyes/clever/blob/1feb25b42cae1e988176dcd085d1d8a611b35983/core/src/main/java/icu/funkye/clever/llm/LlmCacheHeaders.java#L10-L37)).
The measured run used a policy with `cache_ttl_seconds=300`, the in-memory backend and no semantic,
routing, ensemble or Headroom action.

## Request and response shapes (fixed inputs)

Each shape is one non-streaming `POST /v1/chat/completions`. The bodies below are complete; `<alias>`
is the product's Chat alias (Clever `chat`; AISIX model `display_name`), replaced by `$MODEL` in the
replay below. The samples use placeholders for the alias and the upstream call ordinal.

### plain (control)

Request:
```json
{"model":"<alias>","messages":[{"role":"user","content":"plain"}]}
```
Upstream response (HTTP 200):
```json
{"id":"cmpl-<n>","object":"chat.completion","created":1797401000,"model":"<alias>","choices":[{"index":0,"message":{"role":"assistant","content":"reply-<n>"},"finish_reason":"stop"}]}
```

### tool_calls

Request:
```json
{"model":"<alias>","messages":[{"role":"user","content":"tool"}],"tools":[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}]}
```
Upstream response (HTTP 200):
```json
{"id":"cmpl-<n>","object":"chat.completion","created":1797401000,"model":"<alias>","choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}
```

### refusal

Request:
```json
{"model":"<alias>","messages":[{"role":"user","content":"refusal"}]}
```
Upstream response (HTTP 200):
```json
{"id":"cmpl-<n>","object":"chat.completion","created":1797401000,"model":"<alias>","choices":[{"index":0,"message":{"role":"assistant","content":null,"refusal":"cannot answer"},"finish_reason":"stop"}]}
```

### multiple choices (n=2)

Request:
```json
{"model":"<alias>","messages":[{"role":"user","content":"multiple"}],"n":2}
```
Upstream response (HTTP 200):
```json
{"id":"cmpl-<n>","object":"chat.completion","created":1797401000,"model":"<alias>","choices":[{"index":0,"message":{"role":"assistant","content":"reply-<n>"},"finish_reason":"stop"},{"index":1,"message":{"role":"assistant","content":"other"},"finish_reason":"stop"}]}
```

The upstream selects the shape from the last message `content` and returns it for any caller, so the
same body works against either product once the model alias and caller token are set.

## Cache configuration prerequisites

- **Clever**: a positive Chat-policy `cache_ttl_seconds` (1–604800) on the alias and the in-memory or
  shared backend; no semantic cache, semantic routing, ensemble or Headroom action. The measured run
  used `cache_ttl_seconds=300` and the in-memory backend. Diagnostics appear only with
  `CLEVER_LLM_CACHE_DEBUG_HEADERS=true` (they never enable caching). See “How each product enables the
  Chat response cache” above.
- **AISIX**: one enabled `cache_policies` document matching the model, with `backend: memory`,
  `scope: api_key`, `ttl_seconds` 1–604800 (measured run 600) and no `semantic` block. Headers appear
  only with `proxy.expose_debug_headers`. See the `cache_policies` document above.

## Reproducing the two requests (generic curl)

Set `GATEWAY` to the proxy base URL, `MODEL` to a simple alias such as `chat`, and `BEARER` to a
disposable caller credential in your environment. Start with a cold cache for the selected input.

```sh
: "${GATEWAY:?Set the gateway URL}" "${MODEL:?Set the model alias}" "${BEARER:?Set the caller token}"
BODY='{"model":"'"$MODEL"'","messages":[{"role":"user","content":"plain"}]}'
for i in 1 2; do
  curl -sS -D "hdr-$i.txt" -o "resp-$i.json" \
    -H "Authorization: Bearer $BEARER" -H "Content-Type: application/json" \
    --data "$BODY" "$GATEWAY/v1/chat/completions"
done
```

Substitute the `tool_calls`, `refusal` or multiple-choice body for `BODY`. `-D hdr-N.txt` saves the
response headers (`x-aisix-cache`/`x-aisix-cache-layer` or `x-clever-cache`/`x-clever-cache-layer`
when the product's diagnostics are on); `resp-N.json` is the response body the client saw.

## Taking evidence independently at the upstream

Point the provider at a loopback server that counts each `POST /v1/chat/completions` and returns
the corresponding HTTP 200 JSON sample. Record the counter before and after each request. For two
successful responses, a first dispatch followed by zero new calls and a cache hit indicates reuse.
Two dispatches show that both requests reached the provider. Check the HTTP status separately.
Two HTTP 400 responses and zero dispatches indicate rejection before the upstream.

## Observed results

Counts are upstream dispatches for the two-request pair: "1st dispatch" counts upstream calls triggered
by the first request, "2nd dispatch" counts calls triggered by the second request. "Cache header" is
the first→second response's `x-aisix-cache` / `x-clever-cache`. "Second body == first" compares the
two client responses byte-for-byte.

| Shape | Product | 1st dispatch | 2nd dispatch | Cache header (1st→2nd) | Second body == first |
| --- | --- | --- | --- | --- | --- |
| plain (control) | AISIX | 1 | 0 | `miss` → `hit` (layer `exact`) | no — `created` differs by 1s |
| plain (control) | Clever | 1 | 0 | `miss` → `hit` (layer `exact`) | no — `id` and `created` differ |
| tool_calls | AISIX | 1 | 0 | `miss` → `hit` (layer `exact`) | yes |
| tool_calls | Clever | 1 | 1 | none | no — only `id` differs |
| refusal | AISIX | 1 | 0 | `miss` → `hit` (layer `exact`) | yes |
| refusal | Clever | 1 | 1 | `miss` → `miss` | no — only `id` differs |
| multiple choices | AISIX | 1 | 0 | `miss` → `hit` (layer `exact`) | yes |
| multiple choices | Clever | 0 | 0 | none (HTTP 400 both requests) | yes (identical 400 body) |

Notes on the byte comparisons:

- AISIX plain: the replayed text is the stored completion; its top-level `id` is unchanged and only
  top-level `created` advances by one second.
- Clever plain: the replayed text content is kept, but the body carries a fresh `id`
  (`chatcmpl-<uuid>`) and a fresh `created`.
- Clever tool_calls and refusal: the two bodies differ only in the top-level `id` (`cmpl-1` vs
  `cmpl-2`). The content is identical because this synthetic upstream embeds the ordinal only in the
  plain `content` field; the two-dispatch count is the decisive evidence that each request reached
  the upstream.
- Clever multiple choices: with a positive cache TTL the alias carries an active Chat policy, and
  Clever rejects `n>1` with HTTP 400 before any dispatch.

## Source analysis: why each shape is or is not cacheable

### AISIX: request-only key, shape-agnostic replay

AISIX's cache key is a fingerprint of the request only — model, message roles/content, sampling
parameters and the canonical `extra` map (which includes `tools`, `n`, `response_format`, …)
([`CacheKey::from_request` and `Hash`](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-cache/src/key.rs#L69-L84)).
An exact hit short-circuits dispatch and the replayed body carries the stored completion, preserving
the completion `id` and `choices`; in the observed plain row only the top-level `created` advanced by
one second
([`resolve_cache_hit`](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L1139-L1143)).
The cache **write** is gated only on a matched policy with a TTL and on the request-level
`Cache-Control: no-store` / Headroom-compression-failure / generated-images exclusions — it does not
inspect the response shape
([write gate](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L3674-L3689)).
Consequently `tool_calls`, `refusal` and multiple-choice completions are all stored and replayed,
which is exactly what the counts show. The `x-aisix-cache`/`x-aisix-cache-layer` headers are emitted
only under `expose_debug_headers`
([hit](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L3089-L3103),
[miss/bypass](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L3758-L3772)).

### Clever: bounded request eligibility and a single-choice text-only replay contract

Clever builds a cache key only when the request passes a bounded allowlist and every message is plain
text; a `tools` field is outside that allowlist, so a tool request gets no cache key at all and is
excluded at the request-key gate before any response is written
([`eligible`](https://github.com/funky-eyes/clever/blob/1feb25b42cae1e988176dcd085d1d8a611b35983/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java#L150-L164),
[key gate](https://github.com/funky-eyes/clever/blob/1feb25b42cae1e988176dcd085d1d8a611b35983/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L730-L744)).
An eligible request whose upstream responds with a `refusal` message — null `content` plus a `refusal`
field — is then excluded on the response side, because a completion is stored only when it is
reusable: a single choice at `index:0`, `finish_reason:"stop"`, an assistant message whose only
fields are `role` and a nonempty `content`, and a choice whose only fields are `index`,
`finish_reason` and `message`
([`reusable`](https://github.com/funky-eyes/clever/blob/1feb25b42cae1e988176dcd085d1d8a611b35983/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java#L275-L306),
[`put`](https://github.com/funky-eyes/clever/blob/1feb25b42cae1e988176dcd085d1d8a611b35983/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java#L241-L273)).
So the refusal row is the one shape where a request that reaches the cache gate is still declined for
a response-side reason.
A cache replay re-issues the stored body with a fresh public `id` and `created`, which is why the
control's second body differs from the first
([`replay`](https://github.com/funky-eyes/clever/blob/1feb25b42cae1e988176dcd085d1d8a611b35983/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java#L217-L224)).
Separately, `n>1` is refused with HTTP 400 when the alias carries an active Chat policy
([`n` gate](https://github.com/funky-eyes/clever/blob/1feb25b42cae1e988176dcd085d1d8a611b35983/core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java#L609-L619),
[`requiresChatPolicy`](https://github.com/funky-eyes/clever/blob/1feb25b42cae1e988176dcd085d1d8a611b35983/core/src/main/java/icu/funkye/clever/llm/GoogleGemini.java#L50-L58)),
so a multiple-choice request is rejected at the entry point, before generation or any cache decision.

Clever also has an opt-in exception for text **content blocks** (a message `content` that is an array
of text-only parts). It applies only when the Chat policy configures a semantic cache with
`include_history: true`, and the block array must pass `OpenAiChatContent.valid(..., allowMedia=false)`;
the concatenated text must fit the same 1,024-unit bound. Only then is the request-key gate willing to
accept an array `content` instead of requiring a plain string
([`LlmExactChatCache.key`](https://github.com/funky-eyes/clever/blob/1feb25b42cae1e988176dcd085d1d8a611b35983/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java#L95-L110),
[`eligible`](https://github.com/funky-eyes/clever/blob/1feb25b42cae1e988176dcd085d1d8a611b35983/core/src/main/java/icu/funkye/clever/llm/LlmExactChatCache.java#L150-L164),
[`eligibleText`](https://github.com/funky-eyes/clever/blob/1feb25b42cae1e988176dcd085d1d8a611b35983/core/src/main/java/icu/funkye/clever/llm/LlmSemanticChatCache.java#L230-L254)).
This experiment used plain-string `content`, so the text-block path was not exercised; whether a
text-block completion is then accepted still runs through the same response-side `reusable` check.

## Three-way classification

| Shape | Classification | What was observed |
| --- | --- | --- |
| plain (control) | **Verified** | Both products dispatched once, then served the second identical request from cache (`miss`→`hit`). The replayed text content is identical to the first in both; AISIX keeps the completion `id` and advances only `created`, while Clever issues a fresh `id` and `created`. The AISIX `layer=exact` header was seen only on the hit. |
| tool_calls | **Confirmed difference** | AISIX dispatched once and replayed the `tool_calls` completion. Clever dispatched twice with no cache header: the request carries `tools`, which Clever excludes at the request-key gate before any cache write, so this is a request-eligibility difference, not a response-write one. |
| refusal | **Confirmed difference** | AISIX dispatched once and replayed the `refusal` completion. Clever dispatched twice and reported `miss` on both. This is the one shape where a cacheable request (no `tools`, plain text) is declined on the response side, because a null-`content` `refusal` message fails Clever's `reusable` check. |
| multiple choices | **Confirmed difference** | AISIX dispatched once and replayed the two-choice completion. Clever rejected `n=2` with HTTP 400 at the entry point, before any dispatch and before any cache decision, because the alias has an active Chat policy. |

The differences are real behaviour, proven by upstream dispatch counts, not by missing headers. Two
rows are request-side rather than replay-side: `tool_calls` is excluded at Clever's request-key gate,
and `n=2` is rejected at the entry point, so for those the two products are not making the same cache
decision. `refusal` is the only row where a request that reaches the cache gate differs purely in
whether the response is stored. Each remains a genuine difference in what a caller receives for the
same request under each product's documented caching configuration.

## Evidence each product exposed

- Dispatch count: the counting upstream's own per-request log, read before and after each pair. This
  decided every row.
- AISIX: `x-aisix-cache: miss` on the first request and `hit` on the second; `x-aisix-cache-layer:
  exact` appeared only on the hit, matching the counts.
- Clever: `x-clever-cache: miss|hit` on the plain and refusal shapes (`hit` with
  `x-clever-cache-layer: exact` on the plain hit; `miss` on both refusals), and no cache header on the
  tool request (an ineligible request emits none) or on the 400.
- For the tool and refusal shapes the Clever second body differs from the first only in the top-level
  `id`; that is not a cache replay, and the two-dispatch count proves the upstream was called twice.

## Limits

One loopback OpenAI-compatible endpoint, one caller, one process per product, in-memory backend,
non-streaming, exact layer only, a 300–600 second TTL well clear of expiry. No live provider, no
Redis or shared database, no semantic matching, no TTL boundary, no purge, no cross-caller isolation,
and no streaming.

The replay above leaves starting and stopping the product and the counting upstream to the operator;
this document provides no start/stop wrapper. AISIX's real deployment normally seeds cache policies
through etcd or a control plane; this run used its documented standalone `resources_file` channel,
which loads the same resource documents. The counts measure these four response shapes only and say
nothing about other fields, other adapters or usage accounting.

## Later paired experiment with extended text replay

We repeated the response-shape comparison on [AISIX OSS 3061a56](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3) and the tree of [Clever #551](https://github.com/funky-eyes/clever/tree/5e50ef9405db4e7edef173b599ec31aa6fc89caa). Both gateways used a 60-second memory cache, an output rule blocking a fixed marker and an OpenAI-compatible loopback upstream. Every shape used a distinct prompt. An allowed refusal contained `No thanks` and null content unless otherwise indicated. The blocked refusal contained the configured marker. The Clever JVM artifact had SHA-256 `10b7ee9d44d1cc99ea541205adb252d7b95833eff04ce1dff0e0f1cc65fdd028`.

Each cell gives the **HTTP status / upstream calls** for one shape and policy. Each caller first sent the same request twice. A second credential then sent it twice on Clever. The second credential on AISIX sent it once for the first eight shapes and twice for the final three. An upstream call count of two with four successful replies therefore means one cold dispatch per caller. AISIX environment sharing and Clever team sharing have different authorization boundaries. "Extended" sets `CLEVER_LLM_CACHE_EXACT_EXTENDED_TEXT=true`. "Default" leaves that setting unset.

| Shape | AISIX key | AISIX environment | Clever caller default | Caller extended | Team default | Team extended |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Single text answer | 200 / 2 | 200 / 1 | 200 / 2 | 200 / 2 | 200 / 1 | 200 / 1 |
| Text truncated at the token limit | 200 / 2 | 200 / 1 | 200 / 4 | 200 / 2 | 200 / 4 | 200 / 4 |
| Refusal only | 200 / 2 | 200 / 1 | 200 / 4 | 200 / 2 | 200 / 4 | 200 / 4 |
| Empty string | 200 / 2 | 200 / 1 | 200 / 4 | 200 / 2 | 200 / 4 | 200 / 4 |
| Content filter | 200 / 2 | 200 / 1 | 200 / 4 | 200 / 4 | 200 / 4 | 200 / 4 |
| Undeclared tool call | 200 / 2 | 200 / 1 | 502 / 4 | 502 / 4 | 502 / 4 | 502 / 4 |
| Unexpected second choice | 200 / 2 | 200 / 1 | 502 / 4 | 502 / 4 | 502 / 4 | 502 / 4 |
| Blocked refusal | 422 / 3 | 422 / 3 | 422 / 4 | 422 / 4 | 422 / 4 | 422 / 4 |
| Refusal alongside text | 200 / 2 | 200 / 1 | 200 / 4 | 200 / 4 | 200 / 4 | 200 / 4 |
| Declared tool call | 200 / 2 | 200 / 1 | 200 / 4 | 200 / 4 | 200 / 4 | 200 / 4 |
| Explicit two-choice request | 200 / 2 | 200 / 1 | 400 / 0 | 400 / 0 | 400 / 0 | 400 / 0 |

- The AISIX sample used 72 HTTP requests. Four fresh Clever processes handled 176 requests under the four cache policies. With the output rule and cache removed, 16 additional `n=2` calls all reached the upstream and returned both choices. Across all 192 Clever calls the upstream saw 160 submissions. Successful request IDs were unique within each process.
- The extension only broadened caller-scoped replay in these examples. Team-scoped reuse stayed restricted to the ordinary text answer. Unrequested tools and extra choices returned 502. With screening active, explicit `n=2` returned 400 before dispatch.
- A denied result reached the upstream on every request and never replayed. This experiment did not exercise vector similarity, shared storage, expiry or live model accounts. See [cache behavior across stores](llm-aisix-cache-matrix.md) for other configurations.
