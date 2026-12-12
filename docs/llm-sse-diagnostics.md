# Diagnosing LLM SSE streams

A trace can help distinguish a provider that sent no complete events from a failed gateway write. Use the request ID and attempt ordinal to find the GenAI client span. Check `clever.llm.outcome` and `clever.llm.first_content_ns` alongside the following counters. Each attribute starts with `clever.llm.sse.`.

| Suffix | What it counts at attempt completion |
| --- | --- |
| `upstream.events` | Complete data events returned by the shared SSE decoder, including a received `[DONE]` and data later rejected by the adapter. Comments, incomplete events and bytes past the terminator are excluded. |
| `upstream.data_bytes` | Bytes in those data fields after SSE line joining, before JSON parsing. Field prefixes and event delimiters are excluded. |
| `upstream.no_output_events` | Data events without an immediate projected frame. Examples include withheld usage, buffered transformations, malformed input and a projection interrupted by cancellation. |
| `downstream.writes` | Calls to the gateway stream sink that returned successfully, including generated keepalives, errors and terminal frames. |
| `downstream.bytes` | Bytes in those successful writes, including SSE framing. |
| `downstream.unconfirmed_writes` | Writes started but still in progress or failed when the attempt ended. A disconnect before the first write leaves this at zero. |

For example, an OpenAI Chat provider might send three content or finish chunks, one usage event and `[DONE]`. With usage hidden and no keepalive, the span reports five events, one event without immediate output and four writes. An adapter can combine events or emit additional frames. Differences between these counters alone cannot establish packet loss.

A sink may be an output guardrail that holds the entire stream and ultimately blocks delivery. Successful writes only confirm acceptance by that sink. Check the [routing explanation](llm-registry.md#request-and-attempt-diagnostics) for the caller outcome. A failed write may already have transmitted some bytes.

## Scope and privacy

- Tracing defaults to off. When `CLEVER_OTEL_ENABLED` is enabled, SSE attributes follow the existing trace sampling decision (`CLEVER_OTEL_TRACE_SAMPLE_RATIO` for local root traces) and exporter limits. Failed export does not alter inference. No additional exporter, log or database record is created.
- Each traced attempt carries six fixed-size counters. The observer receives lengths and milestones only. It never copies, decodes or stores frame content, prompt text, credentials, header values, URLs or exception messages. Invalid UTF-8 follows the existing provider error path.
- Only routed attempts that accept the shared `text/event-stream` decoder get this summary. A rejected HTTP status, binary file, speech or video stream, opaque passthrough, provider-specific native frame decoder, Bedrock EventStream or WebSocket has no such summary. The counters do not measure TCP or HTTP wire bytes.
- Restrict access to the collector and set retention there. Request IDs, sizes, model labels and timing can reveal usage patterns. The counters are absent from caller responses, routing explanations and the usage API. Existing team and platform permissions for those APIs are unchanged.

## AISIX OSS comparison

[Issue #369](https://github.com/funky-eyes/clever/issues/369) uses the [#354 baseline](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-gateway/src/sse_observe.rs). The comparison below also checks AISIX OSS main at `d3c9fc9497438d0d2a24fdea1eaa985d337e597d`. It excludes plugins and commercial logging interfaces.

| AISIX OSS capability | Clever decision |
| --- | --- |
| [Two-sided HTTP body summaries](https://github.com/api7/aisix/blob/d3c9fc9497438d0d2a24fdea1eaa985d337e597d/crates/aisix-gateway/src/sse_observe.rs) include comment frames, timing gaps, partial bytes and content classification. | Measure decoded input and accepted sink writes per attempt. Reuse existing timing and outcome. Omit frame inspection, content classification and wire-level timing. |
| [Exporter-specific selection](https://github.com/api7/aisix/blob/d3c9fc9497438d0d2a24fdea1eaa985d337e597d/crates/aisix-proxy/src/sse_diagnostics.rs) permits a bounded event and byte tail or a temporary full capture from the start. [Debug limits](https://github.com/api7/aisix/blob/d3c9fc9497438d0d2a24fdea1eaa985d337e597d/crates/aisix-core/src/models/observability_exporter.rs) include conditions, expiry, sample rate, request count and per-side bytes. | Use ordinary trace sampling. No per-exporter capture rules, tail, full mode, debug expiry, replay or capture API. |
| [Export checks](https://github.com/api7/aisix/blob/d3c9fc9497438d0d2a24fdea1eaa985d337e597d/crates/aisix-obs/src/sse_diagnostics.rs) revalidate exporter state, redact credentials and suppress protected or blocked content. | Exclude content at collection time. A guardrail block can leave numeric evidence without revealing the withheld result. |

The counters answer the delivery questions above without retaining any part of a prompt or reply. Defer all content capture until an explicit policy approves purpose, access, redaction, retention, deletion and handling of blocked data.
