from pathlib import Path


def replace_once(path: str, old: str, new: str) -> None:
    file = Path(path)
    text = file.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"expected one anchor in {path}, found {count}: {old[:80]!r}")
    file.write_text(text.replace(old, new, 1))


readme = "README.md"
replace_once(
    readme,
    '''Optional distributed tracing is available without an OpenTelemetry SDK dependency. When enabled, Clever accepts W3C `traceparent`/`tracestate`, creates route-template SERVER spans, creates one CLIENT span per actual MCP/A2A HTTP attempt, and exports bounded batches using OTLP/HTTP JSON. Invalid remote context starts a new trace; an upstream caller's sampled bit cannot override Clever's local sample-ratio cap. User IDs, Gateway IDs, task IDs, credentials, request/response bodies and target URLs are excluded from default span attributes.
''',
    '''Optional distributed tracing is available without an OpenTelemetry SDK dependency. When enabled, Clever accepts W3C `traceparent`/`tracestate`, creates route-template SERVER spans, creates one CLIENT span per actual MCP/A2A HTTP attempt, and exports bounded batches using OTLP/HTTP JSON. Invalid remote context starts a new trace; an upstream caller's sampled bit cannot override Clever's local sample-ratio cap. User IDs, Gateway IDs, task IDs, credentials, request/response bodies and target URLs are excluded from default span attributes.

Span payloads now support bounded OTLP events and links without adding an SDK dependency. A span retains at most 16 events and 8 links; event/link attributes pass through the same secret/high-cardinality filtering used for span attributes. Event timestamps are derived from the span's monotonic elapsed clock and clamped into the span lifecycle rather than sampling wall clock again. Links accept only valid W3C trace context, preserve the sampled trace flag, and ignore invalid context. Unsampled/disabled spans keep propagation behavior but do not allocate event/link collections. MCP OAuth token-exchange recovery records a `retry` event only on the fresh second HTTP attempt (`retry.reason=oauth_token_exchange_401`, `retry.attempt=2`); failed HTTP attempts record only `exception.type`, never exception messages, stack traces, URLs, credentials or request/response bodies.
''')

replace_once(
    readme,
    '''Audit archival, trace events/links, richer database/Netty saturation diagnostics and full OpenTelemetry SDK parity remain follow-up work.
''',
    '''Richer database/Netty saturation diagnostics and optional deeper OpenTelemetry parity remain follow-up work.
''')

progress = Path("DEV_PROGRESS_20260828_CURRENT.md")
progress.write_text('''# Clever 0.3.32-dev development checkpoint

## Scope

`0.3.32-dev` closes the trace events/links roadmap slice without introducing the OpenTelemetry SDK. It extends Clever's dependency-free span model and OTLP/HTTP JSON exporter with bounded events and links, then wires low-cardinality retry/exception diagnostics into real MCP upstream HTTP attempts.

## Bounded span events and links

`SpanData` now carries immutable event and link collections while retaining the previous constructor for existing call sites. Each exported span keeps at most 16 events and 8 links. `SpanEvent` and `SpanLink` reuse the same bounded attribute normalization and secret/high-cardinality key filtering as ordinary span attributes.

Events carry OTLP `timeUnixNano`, name and attributes. Links carry trace ID, span ID, optional validated tracestate, attributes and the W3C sampled flag. Trace/span IDs remain strict lowercase non-zero W3C identifiers. Invalid link context is ignored rather than affecting a business request.

The OTLP/HTTP JSON exporter emits standard `events` and `links` arrays as additive span fields. Existing spans with neither remain byte-shape compatible apart from internal refactoring of attribute encoding.

## SpanScope lifecycle

Sampled `TelemetryTracer.SpanScope` instances can add events and links during the span lifetime. Event timestamps are computed from the same monotonic elapsed clock used to close the span, added to the captured start epoch-nanos. This avoids a wall-clock adjustment placing an event outside its span interval.

Disabled or unsampled spans preserve W3C propagation but treat event/link enrichment as a no-op before collection allocation. Events and links are also bounded at the mutable scope and again at immutable `SpanData`, so a future caller cannot bypass the payload limits accidentally.

## MCP retry and exception diagnostics

Each real MCP upstream HTTP attempt already owns its own CLIENT span. `0.3.32-dev` enriches only diagnostically meaningful attempt transitions:

- the first normal attempt has no synthetic retry event;
- after a token-exchange credential receives HTTP 401 and Clever performs its single permitted fresh exchange, the second HTTP attempt records one `retry` event with only `retry.reason=oauth_token_exchange_401` and `retry.attempt=2`;
- an exception thrown by `HttpClient.send`, bounded response consumption, or another attempt-local transport/read operation records one `exception` event containing only `exception.type`;
- ordinary HTTP 4xx/5xx responses continue to use span HTTP status/error semantics and are not duplicated as exception events.

Exception messages, stack traces, target URLs, raw user/gateway/task identifiers, Authorization values, tokens and request/response bodies are never copied into these events.

## Verification boundary

The authoritative `0.3.32-dev` product lineage passes:

- Native Image metadata guard;
- deterministic dynamic-feature inventory guard;
- the complete Maven/JUnit reactor on GraalVM 25: 273 tests, 0 failures, 0 errors, 2 skipped;
- bounded event/link model tests, including sensitive-attribute filtering and hard collection caps;
- OTLP/HTTP JSON event/link/flags encoding tests;
- sampled versus unsampled `SpanScope` lifecycle tests;
- real MCP OAuth token-exchange 401 retry-attempt event coverage;
- failed MCP HTTP attempt exception-event coverage proving only `exception.type` is emitted;
- GraalVM 25 exact-reachability Native Image compilation;
- native executable generation;
- the bounded 8-second native startup/shutdown smoke gate.

## Next stage

The trace payload now covers the core OTLP span/event/link shape needed by Clever's current gateway paths while preserving the existing dependency-free implementation and cardinality/privacy constraints. The next observability slice can focus on richer JDBC/Netty saturation diagnostics and deciding whether any remaining OpenTelemetry parity gap justifies an SDK dependency; neither should weaken the current bounded telemetry contract.

## Git identity

All authoritative commits use `funky-eyes <jianbin@apache.org>`.
''')
