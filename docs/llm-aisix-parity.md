# AISIX LLM compatibility audit

This audit compares Clever main [2c4d64b](https://github.com/funky-eyes/clever/commit/2c4d64be2c6222f98267eec8c1aef4efe62417b7) and the changes in this branch with AISIX OSS main [bc8bc6e](https://github.com/api7/aisix/tree/bc8bc6e51db5f81b034ef1ece96f6f121962f3b6), checked on 2026-12-02. The implementation comparison covers AISIX OSS public LLM inference, routing and traffic policy. [Clever #178](https://github.com/funky-eyes/clever/issues/178) records the 0.4 release checklist. The tables below cover additional compatibility work.

The [follow-up issues](https://github.com/funky-eyes/clever/issues/354) compare [Clever 2b6a758](https://github.com/funky-eyes/clever/tree/2b6a75800306bdbb1317025bcce0aed317504568) with [AISIX OSS 3061a56](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3) for [streaming transcription](llm-audio-upload.md), [routing and conditional quotas](llm-replica-contract.md) and [object storage](llm-registry.md#object-storage-usage-export). Local fixtures exercise simulated providers. Live cloud permissions and provider behavior still need separate verification.

The [custom guardrail extension inventory](llm-aisix-custom-guardrail.md) compares the pinned OSS script capability with Clever's existing HTTP plugin and inspection interfaces. It is a bounded part of the ongoing [full OSS inventory](https://github.com/funky-eyes/clever/issues/443), not evidence of complete parity.

The [Chat cache source matrix](llm-aisix-cache-matrix.md) records separately the baseline differences, open fixes, and unverified runtime behavior.

## API families and provider behavior

| AISIX family | Clever contract | Remaining compatibility work |
| --- | --- | --- |
| Model discovery | `/v1/models` discovers granted and currently routable aliases. | The [protocol matrix](llm-protocol-matrix.md) checks discovery and IP restrictions separately. Wildcard registrations stay out of model discovery. |
| Chat Completions and legacy Completions | JSON and SSE, custom functions, structured responses, reasoning, images, compatible audio and token log probabilities, plus buffered or streamed text completion. Translated requests retain later instructions and group tool results across Anthropic, Bedrock and Vertex. Eligible official Claude and OpenAI endpoints retain native instruction roles. Custom Chat Completions endpoints receive labeled reminders. [Eligible Chat targets](llm-protocol-matrix.md) support 2–4 indexed JSON and SSE choices. | Compare legacy Chat function fields, media translation and remaining provider-specific instruction behavior. [AISIX #1488](https://github.com/api7/aisix/pull/1488) |
| Anthropic Messages and count tokens | Native Anthropic, Vertex AI Claude and Bedrock Runtime Claude Messages and token counting, plus a Messages-to-Chat bridge with support for stable text system turns. Bedrock Runtime count requests can fall back to Mantle in supported regions. | Verify live providers and complete cloud media handling. |
| Responses | Native stateless and stateful modes and a stateless Chat bridge via OpenAI-compatible, Anthropic, Azure OpenAI, Bedrock and Vertex. Explicit bridge aliases support Codex Lite. Automatic Responses aliases choose native or translated protocol per attempt, with per-target overrides. Compatible targets accept bounded inline images, WAV/MP3 and PDF. | The gateway resolves tenant-owned PDF handles and can fetch allowlisted public HTTPS images and PDFs. The Vertex Gemini bridge supports remote PDF, WAV and MP3. The Claude bridge supports inline and remote PDF. Official OpenAI targets accept validated stateless Lite functions, custom tools and client-executed search. Hosted tools, signed query URLs, broader cloud media and encrypted reasoning replay remain outside the [verified Responses matrix](llm-responses-contract.md). |
| Gemini GenerateContent | Native Google AI Studio JSON/SSE preserves candidates, thought signatures and tool content. Vertex AI and OpenAI-compatible targets can serve translated calls. | Verify real Gemini SDK and Antigravity with authorized upstream credentials. |
| Embeddings | OpenAI-compatible, Google AI Studio OpenAI-compatible text, Azure OpenAI, Foundry Cohere text, Bedrock (including Cohere Embed v4 text) and Vertex. | See the [provider matrix](llm-provider-matrix.md) for exercised model inputs, job ownership and media contracts. Multimodal embeddings remain unverified. |
| Rerank | Generic compatible rerank, native Cohere v2, Azure Foundry Cohere, Bedrock Cohere Rerank 3.5, and native Jina with structured text documents. | Rerank input supports literal and Presidio inspection. Live providers, Foundry Entra deployment verification, and Jina multimodal input remain. [AISIX #1489](https://github.com/api7/aisix/pull/1489) |
| Decisions and System One | Both caller formats and provider-format translation. | Verify the full AISIX provider matrix and provider-specific options with live contracts. |
| Image generation and editing | Both routes support OpenAI-compatible and Azure deployment paths with bounded contracts. | Verify live Azure supported deployments, output formats and counts. |
| Speech, transcription and translation | All three routes support OpenAI-compatible and Azure deployment paths with provider-specific limits. Transcription can stream SSE with JSON or diarized JSON. Translation remains buffered. | Verify live provider/model matrix, event-stream shapes and documented audio options. |
| Video generation | Submit, poll and download through Zhipu, Runway, Alibaba Wan and Volcengine Seedance text-to-video aliases with shared job ownership and origin-checked MP4 downloads. | Verify the live Wan and Seedance model and asset matrices. AISIX retains the legacy Sora wire format. OpenAI retired its Videos API and Sora 2 on 2026-09-24. [OpenAI API deprecations](https://developers.openai.com/api/docs/deprecations) |
| Files, batch and fine-tuning | Tenant-owned handles and OpenAI-compatible or Azure routes, bound to the original alias/provider version. Azure supports Files, text Chat Batch, and supervised text fine-tuning. | Verify the live deployment matrix and broader file and job types. |
| Realtime | OpenAI-compatible and Azure OpenAI WebSocket routing, including Azure dated and GA URLs, API key and Entra authorization. Browser subprotocol authentication and transcription-token usage are supported. | Verify live providers. See [traffic controls and differences](llm-realtime-traffic.md). |
| DashScope Fun-ASR | Binary audio and DashScope tasks over WebSocket. Reported audio duration is attributed to the caller, alias and provider and supports metered settlement. | Verify with an authorized live provider. |
| Governed passthrough | Fixed registered method and upstream provider with managed Bearer credential. A mount matches the original request Host or path prefix after reserved gateway routes and accepts explicitly listed query parameters. | Buffered native Rerank and DashScope JSON usage extraction is opt-in. Usage extraction from SSE and additional header forwarding policies remain. |

See [AISIX endpoint index](https://docs.api7.ai/ai-gateway/endpoints/overview), [provider compatibility](https://docs.api7.ai/ai-gateway/providers/compatibility), [request parameter handling](https://docs.api7.ai/ai-gateway/endpoints/request-parameters), and [Clever operator contract](llm-registry.md).

## Traffic policy and operations

| Capability | Clever contract | Remaining compatibility work |
| --- | --- | --- |
| OIDC claim mapping | An issuer can select an existing team caller using verified JWT claims. Direct subject bindings remain authoritative. Optional team-scoped usage reports distinguish users, issuers and matching rules. | Supported JWT algorithm differences, claim-derived resource tags and managed rule updates. |
| Routing and failover | Ordered, weighted, affinity, cost, latency, load, semantic and ensemble routing. Ordinary multi-target routing supports ordered hash sources, individual retry counts, priority tiers, per-target response and streaming timeouts, and request tags via `X-AISIX-Routing-Tags`. Direct registrations support wildcard model aliases. Alias and per-target CIDR rules use the transport peer and explicitly trusted proxy headers. Gemini Decision and TypeSafe Jev are available as authorized Chat classifiers. Target effort mappings support exact rules, wildcards, defaults and removal. Concrete OpenAI-compatible Chat primaries support shared active health probes. Selected native wires support bounded provider-level request parameters. | Additional probe targets, model-group behavior and credential-account overrides remain. |
| Quotas and schedules | Local request and token admission with asynchronous settlement in the standard deployment. Conditional request limits group by up to eight dimensions including member, model, provider, account and tags. A team policy can match an exact verified local API-token owner with `member_id`. | Compare additional selectors, windows and cross-replica token coordination in #365. |
| Spend controls | Team, caller and provider caps use IANA daily, weekly, monthly and quarterly calendar windows. Conditional policies can combine caller, model, provider, credential account and exact team member selectors with provider and credential-account tags. Attempts record the selected account and immutable tag values. | Caller and model tags, default per-member allowances, organization-wide member budgets, conditional alerting and budget failure modes remain. [AISIX #1486](https://github.com/api7/aisix/pull/1486) |
| Guardrails and context compression | Local rules, semantic checks and Presidio support independent Chat input windows and full output inspection. See the [guardrail attachment and protocol matrix](GUARDRAIL_OSS_COMPARISON.md). Headroom compresses eligible Chat, Messages and stateless Responses histories in JSON and SSE. Opt-in CCR uses separately metered provider continuation for eligible buffered compatible Chat, native Messages and native stateless Responses. | Verify a live Headroom service and additional CCR provider wires. [AISIX #1485](https://github.com/api7/aisix/pull/1485) |
| Response and prompt caches | In-process exact and semantic Chat caches, shared exact and semantic caching through PostgreSQL or MySQL, caller isolation, generation-based purge and source-expiry-preserving promotion. Native Anthropic prompt-cache breakpoints. | Broader request and result eligibility. |
| Observability | JDBC usage, routing explanations, Prometheus, GenAI trace spans and opt-in metadata-only export to Datadog Logs, Aliyun SLS, Amazon S3, S3-compatible HTTPS endpoints, GCS and Azure Blob. | [Usage export comparison](llm-registry.md#usage-delivery-and-monitoring) covers delivery limits. [Identity attribution](llm-attribution-export.md) is available through an authorized team export. Custom GCS and Azure endpoints and ambient credential discovery remain unsupported. |

See [AISIX traffic controls](https://docs.api7.ai/ai-gateway/traffic-controls/overview), [claim mappings](https://docs.api7.ai/ai-gateway/traffic-controls/claim-mappings), [budget schema](https://github.com/api7/aisix/blob/a3fe40fb0a18d9c8d0c87513ad4a6dc3573883e0/schemas/resources/budget.schema.json), [Headroom implementation](https://github.com/api7/aisix/blob/a85886e236acc739f3c6ecdead7998e83be104f1/crates/aisix-proxy/src/headroom.rs) and [AISIX product editions](https://docs.api7.ai/ai-gateway/getting-started/products-and-deployment-options).

A completed row requires compatible HTTP behavior and management configuration for the listed providers and policies. Fixture tests prove dispatch, failure handling and accounting under the reproduced wire contract. Live provider behavior requires provider credentials and an approved test account. Enterprise/Cloud-only semantics in this audit are limited to their publicly documented contracts.

## Headroom compression and CCR

The comparison uses [AISIX OSS `11bf123`](https://github.com/api7/aisix/tree/11bf123f094da132ba17c600839583dfdffa925d) and starts from [Clever `26a6f90`](https://github.com/funky-eyes/clever/commit/26a6f90192e71b7e95e4ddb63f8d13accd2158af). The mixed-tool behavior below extends that Clever revision. The [AISIX gateway implementation](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-gateway/src/headroom.rs) and [its wire fixtures](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/tests/e2e/src/cases/headroom-e2e.test.ts) establish the OSS reference. The Clever fixtures start the gateway with H2 and use real HTTP connections to synthetic Headroom and model endpoints.

| Clever request and provider path | Compression and CCR | Evidence |
| --- | --- | --- |
| Chat on an OpenAI-compatible or Azure Chat wire | Eligible history compresses for JSON and SSE. Buffered turns can request CCR. | OpenAI-compatible JSON and SSE exercised over loopback. Azure with Headroom remains unverified. |
| Native Anthropic Messages | Eligible history compresses with a Messages discriminator. Buffered turns without Anthropic beta options can request CCR. | Native JSON continuation and marker-free SSE compression exercised over loopback. |
| Native stateless OpenAI-compatible Responses | Eligible text history compresses. Buffered CCR uses a Chat transcript with Headroom while the provider receives Responses items. | JSON continuation, native replay and marker-free SSE compression exercised over loopback. |
| Translated Chat, Messages and stateless Responses | Eligible paths support marker-free compression. Clever's CCR gate requires the selected wire above. AISIX also exercises bridged Responses continuation. | Source comparison. The provider-specific translated combinations require separate runs. |
| Streaming, forced tool selection and Responses with parallel application tools | Eligible requests compress without adding the internal retrieval tool. | Loopback tests exercise SSE and forced tool selection on all three wires, plus Responses application tools with parallel calls enabled explicitly or by default. |
| No eligible history, stored Responses, media-bearing Responses and Messages or Responses with active protocol guardrails | Clever skips Headroom for these requests. The OSS Responses transcript supports marker-free compression on some stateful history. | No eligible Chat history exercised over loopback. The other exclusions were checked in source. |

In a buffered Chat or native Messages turn, the model can request retrieval and an application tool together. As in the [AISIX mixed-tool case](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/tests/e2e/src/cases/headroom-e2e.test.ts#L489-L500), Headroom receives the full first reply. Clever replays only the model's retrieval calls with their matching results and retains the application tool definitions for the next round. The model can then plan the application call with the retrieved context. The client sees only the final round. A relay that injects an application call, changes retrieval arguments or supplies a result for another ID fails before another provider request. The 16-call limit counts both kinds of calls. Native Responses continues to reject mixed retrieval and application calls during CCR.

Both gateways use `POST /v1/compress` and send active CCR replies to `POST /v1/compress/response`. The relay uses the same selected gateway-to-Headroom connection settings and requires session affinity. Clever's loopback tests cover a base URL path prefix, separate sidecar and provider credentials, guardrail denial before provider dispatch, malformed or unavailable compression, fail-open compression, and an initial provider 429 with zero relay calls or extra provider attempts. A relay failure still fails the request with HTTP 502 when initial compression is configured to fail open.

Clever admits and records usage per provider attempt, counts the client request once, and returns the final provider round's usage. The fixtures check this with two provider rounds and a quota denial with zero additional dispatch. They also check the eight-continuation ceiling and invalid receipts. AISIX's linked fixtures report additive client-visible usage for some bridged Responses. Clever's deadline includes Headroom work. AISIX can separate the provider deadline from relay time.

Run the focused verification with GraalVM JDK 25.

```sh
mvn -B -ntp -pl core -am \
  -Dtest=LlmHeadroomTurnTest,LlmHeadroomHttpTest,LlmHeadroomContinuationHttpTest,MiniMaxResponsesContractTest,LlmProtocolGuardrailsTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

Live Headroom interoperability, replica affinity and live model and provider compatibility remain unverified and require a separately authorized environment. See [#363](https://github.com/funky-eyes/clever/issues/363) for the scope of the loopback tests.

## Offline provider conformance

The acceptance fixtures use synthetic credentials and loopback endpoints. The tests cover the documented request and response shapes for the supported adapters. They can run without vendor or Headroom accounts.

| Integration | Relevant tests and cases |
| --- | --- |
| Alibaba Wan and Volcengine Seedance | `OpenAiVideoHttpTest` checks the asynchronous submit and poll paths, Bearer authentication, the Wan async header, queued and running observations, documented terminal failures, success without an asset, task ID correlation, and signed MP4 download without credentials. [Wan API reference](https://www.alibabacloud.com/help/en/model-studio/text-to-video-api-reference) · [Seedance create task](https://docs.volcengine.com/docs/ark/create-video-generation-task-api?lang=zh) · [Seedance query task](https://docs.volcengine.com/docs/ark/get-video-generation-task-api?lang=zh) |
| Runway and Zhipu | `RunwayVideoWireTest`, `OpenAiVideoHttpTest` and `scripts/smoke_llm_video_jobs.py` exercise the job contract, per-request credentials, polling, tenant ownership, MP4 bounds, and asset-origin checks. [Runway API](https://docs.dev.runwayml.com/api/) · [Zhipu video API](https://docs.bigmodel.cn/api-reference/模型-api/视频生成异步) |
| Cohere on Foundry and Bedrock | `OpenAiRerankContractTest`, `AzureOpenAiTest` and `BedrockLlmTest` check Foundry's Bearer credential, Entra exchange fencing, Bedrock InvokeModel and SigV4, embedding float and Base64 formats, response projection and token usage. [AISIX native cloud contract](https://github.com/api7/aisix/pull/1489) · [Cohere on Foundry](https://docs.cohere.com/v2/docs/cohere-on-microsoft-azure) · [Bedrock InvokeModel](https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_InvokeModel.html) |
| Headroom | `LlmHeadroomHttpTest` and `LlmHeadroomContinuationHttpTest` exercise JSON and SSE, a response without obligations, compression skipped, CCR re-drive and done receipts, expired or busy turns, round bounds, quota denial and per-attempt accounting. Clever advertises `can_relay_response: false` because it handles the response half only for an active CCR turn. Headroom returns `relay_usage` only when the caller opts in to general usage relay. [Headroom protocol at the fixture reference revision](https://github.com/headroomlabs-ai/headroom/blob/127a0732b77ff6bd6ec8ef88d4c16692f64848aa/wiki/proxy.md#post-v1compress) · [Upstream capability matrix](https://github.com/headroomlabs-ai/headroom/blob/127a0732b77ff6bd6ec8ef88d4c16692f64848aa/tests/gateway/test_contract_request_half.py) |

Run the contract fixtures on GraalVM 25.4.

```sh
mvn -B -ntp -pl core -am \
  -Dtest=LlmHeadroomHttpTest,LlmHeadroomContinuationHttpTest,OpenAiVideoHttpTest,OpenAiVideoJobsTest,RunwayVideoWireTest,OpenAiRerankContractTest,AzureOpenAiTest,BedrockLlmTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

## Realtime and Fun-ASR WebSocket contracts

The comparison uses [AISIX OSS `11bf123`](https://github.com/api7/aisix/tree/11bf123f094da132ba17c600839583dfdffa925d) and [Clever `d852f38`](https://github.com/funky-eyes/clever/commit/d852f38f2e2f54649c97acf349c98a48ab5c9412). See the pinned AISIX [Realtime relay](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/realtime.rs), [close tests](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/tests/e2e/src/cases/realtime-close-e2e.test.ts) and [Fun-ASR task relay](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-proxy/src/realtime/fun_asr.rs).

| Surface | Clever contract and loopback evidence |
| --- | --- |
| OpenAI-compatible Realtime | `/v1/realtime?model=<alias>` selects a granted alias and connects with the provider Bearer credential. The fixtures check the upstream model query, JSON session and audio events, the explicit beta opt-in, and exclusion of caller credential headers from the upstream handshake. Session model changes are constrained to the configured route. |
| Azure Realtime | `/openai/v1/realtime?model=<deployment>` for GA and `/openai/realtime?api-version=<version>&deployment=<deployment>` for dated deployments. The fixtures exercise both paths with an API key and an Entra token exchange with an authorization recheck. The pinned AISIX source also has both paths and credential types. |
| Browser and server admission | The real HTTP/1.1 ingress fixtures test TLS and plain connections, Bearer and browser subprotocol authentication, and echo of the `realtime` subprotocol. Application fixtures independently verify 401, 403 and 429 admission and revocation, including upstream connection release. |
| Realtime close and usage | Both relays expose upstream application close codes `3000`–`4999`. Clever uses a fixed reason and records application closes as upstream errors. Its fixtures verify normal close, codes at both ends of the application range, usage already received before close, idle and absolute expiry, and distinct token reports from `response.done` and completed transcription. AISIX also forwards upstream close reasons and emits a separate error event for some closures. |
| DashScope Fun-ASR | `/api-ws/v1/inference` runs serial speech tasks over one client connection. Each task gets a new upstream WebSocket authorized for its alias. Loopback tests cover task and binary audio relay, revocation between tasks, failed upstream close, and duration-only accounting. Clever retains the highest cumulative duration received for a task, including partial reports. The pinned AISIX relay uses the most recent cumulative report. |

Run the focused fixtures with GraalVM JDK 25.

```sh
mvn -B -ntp -pl core -am \
  -Dtest=LlmRealtimeContractTest,LlmRealtimeSocketTest,LlmRealtimeWireTest,Http1WebSocketUpgradeTest,LlmDataPlaneJdbcIsolationTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

The [traffic comparison](llm-realtime-traffic.md) covers admission, concurrency, spend, timeout and frame-policy differences. The fixtures use synthetic credentials and local upstreams. Live OpenAI-compatible and Azure deployments, Entra service interoperability and DashScope duration reporting remain unverified under [#362](https://github.com/funky-eyes/clever/issues/362).
