# AISIX LLM compatibility audit

This audit compares Clever `fb2d04f1db7eb76ccc8f3cb18e4db449d3de799d` and the changes in this branch with AISIX OSS main [a3fe40fb](https://github.com/api7/aisix/tree/a3fe40fb0a18d9c8d0c87513ad4a6dc3573883e0), checked on 2026-12-02. The later Clever main tip [acd5f76c](https://github.com/funky-eyes/clever/commit/acd5f76c768d9a072d3b90a46b6ce087d559cdec) adds tests, a MiniMax qualification probe and its documentation. The comparison covers public LLM inference and LLM traffic policy, including the documented Enterprise and Cloud budget controls. [Clever #178](https://github.com/funky-eyes/clever/issues/178) records the completed 0.4 release checklist. The tables below compare operator and caller behavior beyond that checklist.

## API families and provider behavior

| AISIX family | Clever contract | Remaining compatibility work |
| --- | --- | --- |
| Model discovery | `/v1/models` discovers granted and currently routable aliases. | Verify IP and tag policy behavior once those selectors are supported. |
| Chat Completions and legacy Completions | JSON and SSE, custom functions, structured responses, reasoning, image input, compatible Chat audio, and buffered or streamed text completion. | Broaden field and output coverage to the AISIX request-parameter matrix, including legacy Chat function fields, multi-choice and log probabilities. Verify media translation per adapter. The Anthropic, Bedrock and Vertex translators preserve later instruction text and tool result grouping. Translated Chat and Responses requests use native positional system turns on the official Messages endpoint for supported Claude models and positions. Translated Messages and Responses preserve instruction roles on the official OpenAI endpoint and use labeled user reminders on custom Chat Completions endpoints. Verify positional behavior for the remaining provider-specific cross-protocol cases. [AISIX #1488](https://github.com/api7/aisix/pull/1488) |
| Anthropic Messages and count tokens | Native Anthropic Messages and token counting, plus a Messages-to-Chat translation path with support for stable text system turns. | Verify Messages inputs, tool and thinking payloads, and SSE usage across Azure, Bedrock and Vertex targets. |
| Responses | Native stateless and stateful modes and a stateless Chat bridge. | Check the cross-provider matrix and extend Codex Lite-mode tool types, reasoning history, tool-search and media translation. |
| Embeddings | OpenAI-compatible, Azure, Bedrock and Vertex paths for their documented input shapes. | Validate the AISIX provider/model input and response matrix, including specialized adapters and multimodal input. |
| Rerank | Explicit rerank aliases use buffered text scoring through compatible, Cohere and Jina targets. Cohere supports a per-document token limit and Jina can return document text. The gateway recognizes native token totals and normalizes ranked results. | Verify Cohere and Jina against live services and compare the remaining options, such as Jina multimodal input and Cohere relevance spans. |
| Decisions and System One | Both caller formats and provider-format translation. | Verify the full AISIX provider matrix and provider-specific options with live contracts. |
| Image generation and editing | Both routes exist with bounded OpenAI-shaped contracts. | Validate output formats, counts and the Azure deployment matrix. |
| Speech, transcription and translation | All three routes exist with provider-specific limits on request and response fields. | Verify provider/model matrix, event-stream shapes and all documented audio options. |
| Video generation | Submit, poll and download through a Zhipu alias with job ownership persisted across replicas. | Add documented Alibaba Wan/HappyHorse, Volcengine Seedance, Runway and OpenAI wire formats and secure download behavior. |
| Files, batch and fine-tuning | Tenant-owned handles and OpenAI-compatible routes, bound to the original alias/provider version. | Verify the full Azure route, deployment and operation matrix. |
| Realtime | OpenAI-compatible and Azure OpenAI WebSocket routing, including Azure dated and GA URLs, API key and Entra authorization. | Verify live Azure service behavior and compare browser subprotocol authentication, beta event compatibility and configurable traffic policies. |
| Governed passthrough | Exact registered method/path and provider-owned Bearer credential. | Add governed host/path matching, policy coverage and metering for provider-native requests. |

See [AISIX endpoint index](https://docs.api7.ai/ai-gateway/endpoints/overview), [provider compatibility](https://docs.api7.ai/ai-gateway/providers/compatibility), [request parameter handling](https://docs.api7.ai/ai-gateway/endpoints/request-parameters), and [Clever operator contract](llm-registry.md).

## Traffic policy and operations

| Capability | Clever contract | Remaining compatibility work |
| --- | --- | --- |
| OIDC claim mapping | An issuer can select an existing team caller using verified JWT claims. Direct subject bindings remain authoritative. | Per-identity usage attribution, supported JWT algorithm differences, claim-derived resource tags and managed rule updates. |
| Routing and failover | Ordered, weighted, affinity, cost, latency, load, semantic and ensemble routing. | Verify AISIX priority tiers, tag-based routing and target timeout behavior. |
| Quotas and schedules | Shared JDBC counters and leases, caller/model/provider limits, and conditional fixed-window request policies. | Compare combined team/member/tag scopes, native policy selectors and configurable counter windows. |
| Spend controls | Team, caller and provider caps use IANA daily, weekly, monthly and quarterly calendar windows with UTC as the default. | Resource-tag and per-member/conditional budgets, and the documented budget failure modes. |
| Guardrails and context compression | Local keyword/regex controls and Presidio for supported Chat input/output, including SSE. | Cross-endpoint execution, policy attachments, additional providers, semantic checks and the upstream Headroom transform. |
| Response and prompt caches | In-process exact and semantic Chat caches with caller isolation. Native Anthropic prompt-cache breakpoints. | Shared exact/semantic cache storage and the wider request eligibility and result shapes. |
| Observability | JDBC usage, routing explanations, Prometheus and GenAI trace spans. | Compare AISIX usage-event attribution and exporter coverage, including Datadog, object storage and Aliyun SLS. |

See [AISIX traffic controls](https://docs.api7.ai/ai-gateway/traffic-controls/overview), [claim mappings](https://docs.api7.ai/ai-gateway/traffic-controls/claim-mappings), [budget schema](https://github.com/api7/aisix/blob/a3fe40fb0a18d9c8d0c87513ad4a6dc3573883e0/schemas/resources/budget.schema.json), [Headroom implementation](https://github.com/api7/aisix/blob/a85886e236acc739f3c6ecdead7998e83be104f1/crates/aisix-proxy/src/headroom.rs) and [AISIX product editions](https://docs.api7.ai/ai-gateway/getting-started/products-and-deployment-options).

A completed row requires compatible HTTP behavior and management configuration for the listed providers and policies. Fixture tests prove dispatch, failure handling and accounting under the reproduced wire contract. Live provider behavior requires provider credentials and an approved test account. Enterprise/Cloud-only semantics in this audit are limited to their publicly documented contracts.
