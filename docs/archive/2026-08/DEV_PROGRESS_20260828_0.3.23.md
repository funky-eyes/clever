# Clever 0.3.23-dev checkpoint - 2026-08-28

## Scope

This checkpoint adds the first complete distributed-tracing path on top of the 0.3.22 metrics/audit foundation. The implementation intentionally keeps Clever's core free of an OpenTelemetry SDK runtime dependency while interoperating through W3C Trace Context and OTLP/HTTP JSON.

## W3C Trace Context

Added `TraceContext` and `TelemetryTracer`.

- accepts strict W3C version-00 `traceparent` values and compatible future-version prefixes, rejects malformed/all-zero IDs, rejects version `ff`, and downgrades propagation to Clever's supported canonical version 00 while retaining only the defined sampled flag;
- validates `tracestate` member count, simple/multi-tenant key grammar, duplicate keys and value syntax; invalid `tracestate` is dropped without discarding an otherwise valid `traceparent`;
- creates a new trace when inbound context is invalid;
- creates route-template SERVER spans at the Router boundary;
- creates child CLIENT spans for actual MCP and A2A HTTP attempts;
- propagates a valid trace context even when the local sampling decision is unsampled;
- applies the local sample-ratio cap even when a remote parent requested sampling, preventing external callers from forcing unlimited local exports;
- restores nested thread-local context deterministically when a scope closes.

Clever's request handlers execute synchronously on one virtual business thread, so the tracing core can use a scoped `ThreadLocal` without leaking Netty event-loop state.

## Low-cardinality/security policy

`SpanData` bounds span names, attribute count, key length and value length. Default instrumentation exports only protocol/route/status metadata such as:

- `http.request.method`;
- `http.route` (registered template, never the concrete path ID);
- `http.response.status_code`;
- `rpc.system`;
- bounded `rpc.method`.

Attribute keys associated with Authorization/cookies/passwords/secrets/tokens/credentials/API keys, request/response bodies, queries/URLs/URIs, user IDs, Gateway IDs and task IDs are dropped before export.

When tracing is enabled, inbound `traceparent`/`tracestate` are not blindly copied to MCP/A2A upstreams. A fresh child span context replaces them. This is especially important for OAuth 401 retry: every actual retry gets its own CLIENT span/span-id instead of reusing the prior attempt's parent-id. When tracing is disabled, legacy raw trace-header passthrough remains available for backward compatibility.

## OTLP/HTTP JSON exporter

Added `TelemetrySettings`, `TraceSpanExporter` and `OtlpHttpTraceExporter`.

The exporter:

- uses only the JDK `HttpClient`;
- emits OTLP/HTTP JSON with hexadecimal trace/span IDs, integer enum values and decimal-string 64-bit nanosecond timestamps;
- sends to the signal-specific endpoint as-is or appends `/v1/traces` to `OTEL_EXPORTER_OTLP_ENDPOINT` without double-encoding existing percent escapes;
- uses a bounded `ArrayBlockingQueue` and bounded batches;
- caps uncompressed request size and recursively bisects oversized batches before dropping an individually oversized span;
- caps collector response size;
- supports `gzip` request compression;
- supports bounded collector headers, including signal-specific/common OpenTelemetry header variables, with CRLF and structural-header rejection;
- never logs configured collector header values;
- retries only connection failures and OTLP transient HTTP statuses (`429`, `502`, `503`, `504`), at most three attempts, with exponential backoff/jitter and bounded `Retry-After` support;
- does not retry an oversized collector response;
- treats any successful OTLP response, including partial-success responses, as non-retryable;
- never propagates exporter failure into the business path.

A shutdown bug was found by a real local HTTP smoke test: interrupting the exporter worker in `close()` could abort an already accepted final request before its response was observed. Shutdown now enqueues an internal wake marker instead, drains pending spans, and never interrupts an in-flight collector request.

## Configuration

Tracing remains opt-in with `CLEVER_OTEL_ENABLED=true`.

Supported Clever settings:

- `CLEVER_OTEL_TRACES_ENDPOINT`;
- `CLEVER_OTEL_SERVICE_NAME`;
- `CLEVER_OTEL_TRACE_SAMPLE_RATIO`;
- `CLEVER_OTEL_QUEUE_CAPACITY`;
- `CLEVER_OTEL_BATCH_SIZE`;
- `CLEVER_OTEL_FLUSH_INTERVAL_MS`;
- `CLEVER_OTEL_EXPORT_TIMEOUT_MS`;
- `CLEVER_OTEL_MAX_REQUEST_BYTES`;
- `CLEVER_OTEL_MAX_RESPONSE_BYTES`;
- `CLEVER_OTEL_PROTOCOL` (only `http/json` is implemented by this dependency-free exporter);
- `CLEVER_OTEL_COMPRESSION` (`none` or `gzip`);
- `CLEVER_OTEL_HEADERS`.

Compatible fallback variables include `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`, `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_SERVICE_NAME`, signal/common OTLP timeout, protocol, compression and header variables.

## Metrics

`PlatformRuntimeMetrics` now additionally exports:

- `clever_telemetry_spans_enqueued_total`;
- `clever_telemetry_spans_dropped_total`;
- `clever_telemetry_spans_exported_total`;
- `clever_telemetry_export_failures_total`.

No collector endpoint, service credential or runtime entity identifier is used as a metric label.

## Tests/source checks added

Added test source for:

- W3C traceparent version-00/future-version parsing, rejection rules, strict tracestate grammar/duplicate handling and injection handling;
- settings precedence, endpoint percent-encoding, disabled-mode isolation, collector-header decoding/injection rejection, protocol and gzip validation;
- parent/child trace relationships and local sampling caps;
- span-attribute secret filtering;
- OTLP JSON encoding and retry-after parsing;
- graceful exporter close draining the final batch against a real JDK `HttpServer`;
- MCP upstream trace-header replacement;
- A2A upstream trace-header replacement;
- telemetry Prometheus counters.

## Verification performed in this environment

The environment still has JDK 21 but no Maven executable or complete Maven dependency cache, so a full reactor/JUnit run cannot be claimed.

Performed instead:

- pure-JDK 21 compilation of all new tracing/exporter/settings classes plus their routing/auth dependencies: PASS, 0 errors;
- direct JDK 21 compilation of `Router` against the tracing classes: PASS, 0 errors;
- direct JDK 21 compilation of modified `McpUpstreamClient` and `A2AExecutor` against project sources plus temporary Jackson type stubs: PASS, 0 errors;
- executable W3C/OTLP encoding and future-version/tracestate conformance smoke harnesses: PASS;
- a real local JDK `HttpServer` OTLP/HTTP export smoke test, including configured collector Authorization header and Prometheus export-success counter: PASS;
- Maven POM XML parsing and archive/source-tree checks are performed before checkpoint publication.

Temporary compilation stubs/harnesses live only under `/tmp` and are not included in the checkpoint.

## Still incomplete

- full Maven reactor/JUnit execution;
- real collector interoperability against OpenTelemetry Collector/Jaeger/Tempo;
- OTLP protobuf/gRPC transports (this checkpoint deliberately supports HTTP/JSON only);
- trace events, links, exception events and richer semantic-convention coverage;
- storage-pool/query latency metrics;
- Netty event-loop/channel metrics;
- audit retention/archival;
- real MySQL/native-image/HTTP2/HTTP3 release gates.
