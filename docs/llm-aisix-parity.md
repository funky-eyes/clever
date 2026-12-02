# AISIX LLM compatibility audit

This audit compares Clever main [6bd6e40f](https://github.com/funky-eyes/clever/commit/6bd6e40f3b9194349f02532f688c8660785ea4f9) and the changes in this branch with AISIX OSS main [bc8bc6e](https://github.com/api7/aisix/tree/bc8bc6e51db5f81b034ef1ece96f6f121962f3b6), checked on 2026-12-02. The comparison covers public LLM inference and traffic policy, including documented Enterprise and Cloud budget controls. [Clever #178](https://github.com/funky-eyes/clever/issues/178) records the 0.4 release checklist. The tables below cover additional compatibility work.

## API families and provider behavior

| AISIX family | Clever contract | Remaining compatibility work |
| --- | --- | --- |
| Model discovery | `/v1/models` discovers granted and currently routable aliases. | Verify IP and tag policy behavior once those selectors are supported. |
| Chat Completions and legacy Completions | JSON and SSE, custom functions, structured responses, reasoning, images, compatible audio and token log probabilities, plus buffered or streamed text completion. Translated requests retain later instructions and group tool results across Anthropic, Bedrock and Vertex. Eligible official Claude and OpenAI endpoints retain native instruction roles. Custom Chat Completions endpoints receive labeled reminders. | Compare legacy Chat function fields, multi-choice output, media translation and remaining provider-specific instruction behavior. [AISIX #1488](https://github.com/api7/aisix/pull/1488) |
| Anthropic Messages and count tokens | Native Anthropic Messages and token counting, plus a Messages-to-Chat translation path with support for stable text system turns. | Verify Messages inputs, tool and thinking payloads, and SSE usage across Azure, Bedrock and Vertex targets. |
| Responses | Native stateless and stateful modes and a stateless Chat bridge. | Check the cross-provider matrix and extend Codex Lite-mode tool types, reasoning history, tool-search and media translation. |
| Embeddings | OpenAI-compatible, Azure, Bedrock and Vertex paths for their documented input shapes. | Validate the AISIX provider/model input and response matrix, including specialized adapters and multimodal input. |
| Rerank | Generic compatible rerank, native Cohere v2 with priority and relevant spans, and native Jina with structured text documents. | Verify live providers and Jina multimodal input. Add Cohere retrieval routes for Azure AI Foundry and Bedrock. [AISIX #1489](https://github.com/api7/aisix/pull/1489) |
| Decisions and System One | Both caller formats and provider-format translation. | Verify the full AISIX provider matrix and provider-specific options with live contracts. |
| Image generation and editing | Both routes exist with bounded OpenAI-shaped contracts. | Validate output formats, counts and the Azure deployment matrix. |
| Speech, transcription and translation | All three routes exist with provider-specific limits on request and response fields. | Verify provider/model matrix, event-stream shapes and all documented audio options. |
| Video generation | Submit, poll and download through Zhipu and Runway text-to-video aliases with job ownership persisted in the shared job store. | Add native Alibaba Wan and Volcengine Seedance wire formats with secure asset downloads. AISIX also retains the legacy Sora wire format. OpenAI retired its Videos API and Sora 2 on 2026-09-24. [OpenAI API deprecations](https://developers.openai.com/api/docs/deprecations) |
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
| Spend controls | Team, caller and provider caps use IANA daily, weekly, monthly and quarterly calendar windows. Conditional policies can combine caller, model and provider IDs with selected provider registration tags. Tags are recorded per attempt for historical spend attribution. | Per-account, caller and model tags, member selectors, conditional alerting, and documented budget failure modes remain. [AISIX #1486](https://github.com/api7/aisix/pull/1486) |
| Guardrails and context compression | Local keyword/regex controls and Presidio for supported Chat input/output. Direct OpenAI-compatible Chat also supports optional marker-free Headroom compression for JSON and SSE. | Headroom still needs additional provider wires, Messages and Responses, and separately metered continuation for eligible buffered requests. Guardrail policy attachments and semantic checks remain. [AISIX #1485](https://github.com/api7/aisix/pull/1485) |
| Response and prompt caches | In-process exact and semantic Chat caches with caller isolation. Native Anthropic prompt-cache breakpoints. | Shared exact/semantic cache storage and the wider request eligibility and result shapes. |
| Observability | JDBC usage, routing explanations, Prometheus and GenAI trace spans. | Compare AISIX usage-event attribution and exporter coverage, including Datadog, object storage and Aliyun SLS. |

See [AISIX traffic controls](https://docs.api7.ai/ai-gateway/traffic-controls/overview), [claim mappings](https://docs.api7.ai/ai-gateway/traffic-controls/claim-mappings), [budget schema](https://github.com/api7/aisix/blob/a3fe40fb0a18d9c8d0c87513ad4a6dc3573883e0/schemas/resources/budget.schema.json), [Headroom implementation](https://github.com/api7/aisix/blob/a85886e236acc739f3c6ecdead7998e83be104f1/crates/aisix-proxy/src/headroom.rs) and [AISIX product editions](https://docs.api7.ai/ai-gateway/getting-started/products-and-deployment-options).

A completed row requires compatible HTTP behavior and management configuration for the listed providers and policies. Fixture tests prove dispatch, failure handling and accounting under the reproduced wire contract. Live provider behavior requires provider credentials and an approved test account. Enterprise/Cloud-only semantics in this audit are limited to their publicly documented contracts.
