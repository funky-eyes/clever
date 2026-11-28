# Gateway metrics

The `GET /metrics` endpoint exports process-local metrics and requires `admin.overview` by default.
Set `CLEVER_METRICS_INTERNAL_SCRAPES_ENABLED=true` to allow private-network scrapers without an
admin credential. In this mode, Clever limits each immediate socket peer to one scrape per second per
process. X-Forwarded-For is a proxy convention distinct from the standardized `Forwarded` field in
RFC 7239. Its common ordering is the original entry on the left, followed by proxies that append
the address they observed on their incoming connection at the right. For `/metrics`, Clever only
considers X-Forwarded-For when the immediate socket peer is private, then selects the first
globally routable address from left to right; if none exists it selects the leftmost private
address. This private-peer check is a deployment trust assumption, not proof that the peer is a
configured proxy. Restrict direct network access to trusted ingress proxies, and configure them to
append their observed peer address. IANA special-use ranges that are not globally reachable do not
count as public. With no X-Forwarded-For header, the socket peer is used. Malformed or oversized
chains are denied.

For ordinary outbound MCP Gateway requests, Clever preserves a valid inbound X-Forwarded-For chain and appends the
immediate socket peer that connected to Clever at the right. This appended entry is Clever's
previous hop; it may be an ingress proxy and is not the original client address selected from the
chain. Configure trusted ingress proxies to control and append the chain. Gateway header removal rules
can suppress forwarding.

All duration units are seconds.
It emits Prometheus summaries rather than histogram buckets. Request, MCP, outbound, and transport
latencies publish approximate client-side P95, P99 and P99.9 for a rotating five-minute window, plus
process-lifetime `_sum` and `_count`. Values above one hour are capped at one hour **for the percentile
estimator only**; the cumulative sum keeps the original duration. Other existing duration families
currently publish sum/count only. Summaries cannot be aggregated into a meaningful cluster percentile.
The percentile estimator uses three aligned 100-second windows, covering approximately 200–300 seconds
depending on the current window boundary. Durations below one microsecond are rounded up to one
microsecond for the estimate. Recording uses HdrHistogram's concurrent recorder; histogram
collection and merging occur during metrics scrapes, away from the request path.

JVM gauges include heap and non-heap used, committed, and maximum memory; direct and mapped buffer
pool usage, capacity, and counts; and cumulative garbage-collection event/time totals. Buffer-pool
labels are limited to `direct` and `mapped`, and GC values are aggregated across the JVM's collectors.
Where the JVM supports compilation timing, `clever_jvm_jit_compilation_seconds_total` counts aggregate
compiler-thread time. `clever_netty_allocator_direct_used_bytes` includes direct memory held by the
default Netty allocator's pool. With the pooled allocator, `clever_netty_allocator_direct_pinned_bytes`
measures memory held by live buffers. Use that metric across load and idle intervals alongside the JVM
buffer-pool gauges and post-GC heap usage. Allocator and JVM measurements can overlap.

The startup MCP warmup uses the real transport and contributes to process-lifetime metrics. Record
counters after `/health` returns and use interval deltas when calculating measured traffic latency.

For instance-level average over five minutes, divide `rate(..._sum[5m])` by
`rate(..._count[5m])` with matching labels. Percentiles are selected directly using the `quantile`
label; do not apply `histogram_quantile` or average replica percentiles. Former `_bucket` queries and
the HTTP `route` label must be removed from existing dashboards.

`clever_transport_duration_seconds` has only the enumerated `protocol` (`http1`, `http2`, `http3`)
and `phase` labels:

* `read`: elapsed time from the first **decoded HTTP request headers** until the complete request is
  available. This includes client upload and queueing; it is not CPU time.
* `io`: elapsed time spent processing decoded input events and assembling requests on the event loop.
  It does not include the preceding TLS/QUIC and HTTP codec work, all HTTP/1 pipelined queue-drain
  work, or time waiting for the network; it is not the full I/O CPU time.
* `business`: virtual-thread dispatch through response creation, including any time waiting for an
  upstream; it is not exclusive CPU time and excludes the lifetime of a streaming response producer.
* `business_local`: the same business interval less synchronous upstream round trips observed on that
  request's virtual thread. It is wall time, not CPU time; it includes scheduling, policy, database,
  and plugin waits, and does not attribute detached background work to the request.
* `write`: from the final response header write until the final body write completes locally.
* `request`: from the first decoded request headers until successful completion of the final response
  body write on Netty's future listener. This includes HTTP/1 pipeline waiting and streaming duration.
  It starts later than NGINX's first-byte `$request_time` and does not prove client receipt or QUIC ACK.
* `request_local`: the same per-request `request` interval less that request's observed upstream
  round trips, clamped to zero. It includes decoded-input handling, scheduling, local business work,
  pipeline queueing and the final local response write. It is wall time rather than exclusive CPU time,
  and includes client upload or streaming time; upstream work detached from the business thread is not
  attributed. Use its `_sum`/`_count` delta to evaluate the gateway-only mean. Its quantiles are recorded
  per request and cannot be reconstructed by subtracting separate request and upstream quantiles. It does
  not include the HTTP codec and TLS/QUIC work before decoded request headers reach this handler, so this
  metric alone cannot establish an upper bound for the complete gateway processing time.
* `request_failed`, `write_failed`: analogous elapsed times when the client disconnects or the final
  write fails; the write phase exists only if response writing had started. Successfully written HTTP
  4xx and 5xx responses are recorded as completed writes and remain distinguishable by status class.

Request/write durations record successful final writes; failed or interrupted responses increment
`clever_transport_response_write_failures_total`. Successful final responses are counted by a bounded
HTTP status class in `clever_transport_responses_total`; `clever_transport_requests_in_flight`
tracks requests awaiting a final write or disconnect. Request/response byte counters represent
decoded HTTP body bytes, not TLS, transport or header bytes. Existing Netty connection gauges/counters
remain available. `clever_upstream_roundtrip_duration_seconds{kind=...}` measures an outbound MCP,
A2A or REST attempt through its complete response body, including failed attempts. REST's pre-dispatch
authorization check is attributed to gateway work, and a rejected check is not counted as an upstream attempt. DNS, connection,
network and remote service work can contribute; this is not pure remote execution time. The production
single-attempt MCP transport includes connection setup in this interval and subtracts the time spent in
its final authorization check. MCP operation
and outcome labels are restricted to the built-in allowlists; unknown values collapse to `other`.
An MCP `tools/call` result with `isError: true` is counted as `tool_error`, including when the HTTP
status is 200; this does not assert that the network transport failed. Plugin invocation time,
explicit deny decisions, and handled timeout/execution/invalid-transform failures are counted without
plugin names or denial details. A permissive denial is still a plugin deny decision even though the
pipeline may permit the request.

No URL, route, user, server, tool, model or upstream address is used as a label for these metrics.
Protocol, status class, outcome, and operation values are bounded. The 4096-entry per-connection
timing queue prevents unbounded accounting for HTTP/1 pipelining. A full queue disables timing for that
connection rather than allocating additional entries; the existing ingress gate separately bounds
buffered request objects.

The selected signals were checked against [AISIX's AI Gateway metrics](https://docs.api7.ai/ai-gateway/reference/metrics),
[APISIX's Prometheus metrics](https://apisix.apache.org/docs/apisix/plugins/prometheus/),
[Higress observability fields](https://higress.ai/en/docs/latest/ops/log/), and
[ContextForge's Prometheus documentation](https://ibm.github.io/mcp-context-forge/latest/manage/observability/prometheus/).
AISIX's LLM first-token and token-usage metrics require real LLM protocol data; this gateway's current
MCP/REST proxy does not infer or fabricate those values. These references do not imply metric or feature parity.
