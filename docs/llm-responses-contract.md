# Responses tools, replay and media

For [#361](https://github.com/funky-eyes/clever/issues/361), the comparison uses the [#354 AISIX OSS baseline](https://github.com/api7/aisix/tree/11bf123f094da132ba17c600839583dfdffa925d), [upstream main inspected on 2026-12-12](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3) and [Clever main](https://github.com/funky-eyes/clever/tree/7c45f1e1701f1bcb0133efb07d673751f5730bdb) with the client search changes in this PR. See the [operator guide](llm-registry.md#responses-through-a-chat-adapter) for alias and provider configuration.

## Selecting a target

Clever decides the wire format for each eligible attempt. A stateless `responses` alias uses the native API. A `responses_bridge` alias translates to Chat. With `responses_auto`, the target's configured surface and the request determine eligibility. An incompatible forced native target is excluded. A failed attempt can use an eligible fallback before commitment. Once a stream has been committed, a failure ends the stream.

| Request | Native Responses | Chat bridge | Evidence |
| --- | --- | --- | --- |
| Azure deployment | Explicit `responses` or `responses_auto` with a forced `native` target posts to `/openai/v1/responses`, using the deployment as `model` even for a resource with a dated API version. Stateless functions, JSON and streaming are covered. Stored continuation, native Lite tools, audio and PDF are excluded. | Default Azure `auto` and explicit `bridge` select the Chat deployment. | [API key and Entra HTTP tests](../core/src/test/java/icu/funkye/clever/llm/AzureOpenAiResponsesTest.java) and [bridge and fallback tests](../core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesCloudBridgeContractTest.java) |
| Functions, custom tools and namespaces | The validated text-only Lite subset with `additional_tools` retains the declarations on the official OpenAI origin. A forced tool choice must match the name, namespace and kind. | The bridge flattens namespaces, wraps custom input and restores caller-facing shapes. | [Native Lite](../core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesNativeLiteTest.java), [bridge](../core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesChatBridgeTest.java) |
| Client search and deferred tools | A stateless official OpenAI target can preserve `tool_search` with `execution: "client"` on supported models. The caller runs the search and supplies the paired result on replay. | Already supported on the bridge. The model sees a function for search and only the currently callable tools. Returned members still carrying `defer_loading: true` use this translation. | [Native search JSON and SSE](../core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesNativeSearchTest.java), [OpenAI client search guide](https://developers.openai.com/api/docs/guides/tools-tool-search#client-executed-tool-search) |
| Hosted search, web search, file search, MCP or other undeclared tool types | Rejected. The gateway does not execute searches. | Rejected at validation. | [Tool validation](../core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesBridgeTools.java) |
| Stored context | `responses_state` binds a public continuation ID to the caller, team, alias and issuing target. Lite extensions are excluded. | Stateless history only. Supply the calls and their results. | [Affinity](../core/src/test/java/icu/funkye/clever/llm/LlmResponsesAffinityTest.java), [file and session conflict](../core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesFilesHttpTest.java) |

The native Lite gate checks the exact HTTPS host `api.openai.com`, port 443 and path `/v1` or `/v1/`. A compatible endpoint with a different origin does not acquire this capability. A native search result can load a new declaration or activate a matching deferred definition once. Colliding flattened names or a changed definition cannot select the native path. Search arguments must be objects within 128 KiB of serialized UTF-8. JSON and SSE check the selection, call count, item and call IDs. Search items cannot use function argument deltas. A conflicting done or terminal event cannot report successful completion.

AISIX [dispatch](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/dispatch.rs#L1164-L1190) treats vendor keys differently, including Azure and BYO. The [tool catalog](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-gateway/src/tool_calls.rs#L37-L73) resolves deferred tools. Its [Chat conversion](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/responses_bridge.rs#L716-L730) drops unsupported hosted declarations. Its [context affinity](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/responses_affinity.rs#L1-L27) also addresses encrypted reasoning. Clever does not translate that ciphertext. The AISIX [search replay](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/tests/e2e/src/cases/responses-bridge-tool-search-e2e.test.ts) and [Lite fallback](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/tests/e2e/src/cases/responses-lite-tools-native-key-e2e.test.ts) fixtures were unchanged at the inspected upstream head.

## Restricting a stateless Chat bridge

Declare tools normally. To limit this turn to one or more active functions or custom tools, set `tool_choice` to a subset. For example, the following input replays an object returned by `lookup` and requires a call to `forecast`.

```json
{
  "model": "weather-bridge",
  "store": false,
  "input": [
    {"role": "user", "content": "Can I cycle to work tomorrow?"},
    {"type": "function_call", "call_id": "place", "name": "lookup", "arguments": "{}"},
    {"type": "function_call_output", "call_id": "place", "output": {"city": "Kyoto"}}
  ],
  "tools": [
    {"type": "function", "name": "lookup"},
    {"type": "function", "name": "forecast"}
  ],
  "tool_choice": {
    "type": "allowed_tools",
    "mode": "required",
    "tools": [{"type": "function", "name": "forecast"}]
  },
  "parallel_tool_calls": false
}
```

Use `responses_bridge` or a `responses_auto` target eligible for Chat translation. The bridge sends the tool result as JSON text. Raw strings retain their contents. Each result must refer to a matching earlier call in the same input. Arrays, numbers, booleans and null remain unsupported as function results. Use a string if a client needs to supply those values as text. A forced native target and a stored Responses alias cannot handle either extension.

Select `auto` to permit an answer without a call or `required` to require a tool on completion. List 1–128 distinct active tools. Names, namespaces and kinds must match. Use `{"type":"custom","namespace":"docs","name":"edit"}` for a namespaced custom tool. A deferred tool must first become active through the existing client search protocol when search is enabled. Unsupported selectors, undeclared names and ambiguous flattened aliases fail before provider dispatch.

[The reference bridge](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/responses_bridge.rs#L1234-L1260) reduces `allowed_tools` to its mode. Clever also restricts the forwarded declarations, names exposed by replayed search results and accepted tool calls to the selected subset. Buffered and streamed responses preserve the caller's declarations and selector. [Unit cases](../core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesToolChoiceTest.java) and [HTTP cases](../core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesChatBridgeTest.java) cover these boundaries.

## Media contracts

| Input | Supported behavior and exclusions | Loopback evidence |
| --- | --- | --- |
| Inline image | Native preserves the part. Chat maps the URL and detail. A native 429 can retry on an eligible Azure Chat target using its own API key, deployment and request shape. | [JSON and SSE fallback](../core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesCloudBridgeContractTest.java) |
| Inline audio and PDF | WAV and MP3 use supported Chat audio models. Native audio is excluded. PDF support depends on the adapter and model. The Claude bridge accepts document blocks. | [Adapter matrix](../core/src/main/java/icu/funkye/clever/llm/OpenAiResponsesMedia.java), [cloud fixtures](../core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesCloudBridgeContractTest.java) |
| Tenant PDF handle | Resolve the authorized Files binding on a compatible provider. Cross-team handles fail with `file_not_found`. A stored conversation pinned to another provider fails with `previous_response_not_found`. Neither rejection sends a model request. | [Native, bridge, automatic and stored aliases](../core/src/test/java/icu/funkye/clever/llm/OpenAiResponsesFilesHttpTest.java) |
| Remote image, PDF or audio | Exact HTTPS allowlists are disabled by default. Verify grant and quota before downloading, pin a validated public address, retain TLS hostname checks, bound bytes and reject redirects. Compatible targets receive inline data. A native Azure image request uses `/openai/v1/responses` after hydration, with only the Azure provider credential on that hop. Remote WAV/MP3 requires the supported Vertex Gemini bridge. | [TLS fetch, authorization, quotas, limits and cancellation](../core/src/test/java/icu/funkye/clever/upstream/ApacheRemoteMediaClientTest.java) |
| Signed query URLs | Responses rejects query strings, credentials and fragments. A signed image or PDF on an allowed host fails before DNS, download or model dispatch. The error omits the signature. Direct Chat URL forwarding has a separate contract. | [JSON and SSE refusals](../core/src/test/java/icu/funkye/clever/upstream/ApacheRemoteMediaClientTest.java) |

The pinned [AISIX media adapter](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/responses_bridge.rs#L554-L600) maps image URLs, file parts and audio. The newer [OpenAI adapter](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-openai/src/remote_media.rs#L1-L45) adds downloads for translated files. [Redacting URL queries](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-gateway/src/content_part.rs#L329-L343) alone does not establish a signed URL contract for Responses.

## Replica checks

Run each probe against its own disposable PostgreSQL database using the [SDK and browser prerequisites](llm-registry.md#responses-through-a-chat-adapter). Both start two JVMs, create model aliases through the console and wait for read-only model discovery to see new grants before sending inference requests.

- `python3 scripts/smoke_llm_responses_affinity.py --jar <shaded-jar>` checks fallback pinning, JSON and SSE continuation, credential rotation before expiry, handle expiry and caller revocation.
- `python3 scripts/smoke_llm_responses_bridge.py --jar <shaded-jar>` checks Chat and Anthropic translation, tool replay, native dispatch, live and truncated streams and shared usage.

These checks use synthetic credentials and local providers. The official-origin predicate is tested separately from HTTP traffic to the loopback adapter. Real OpenAI model support, Azure deployments, Bedrock, Vertex and Claude accounts, signed storage services and Native Image binaries require separate acceptance.
