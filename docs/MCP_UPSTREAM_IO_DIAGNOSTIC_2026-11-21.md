# Local Tool upstream I/O diagnostic — 2026-11-21

This is a controlled diagnostic, not a release-candidate, capacity, GA or Context Forge comparison. It identifies a reproducible failure mode in the previous synthetic upstream and measures its effect on one diagnostic JVM. It does not establish the cause of every previous error or guarantee that real upstreams never fail.

## Component isolation

On a private Linux node, Oracle GraalVM 25+37.1 `HttpClient` sent 3,008 GET requests with concurrency 16 to a local Python `ThreadingHTTPServer` using the same handler style as the original fixture. The client and upstream shared the host. Response bytes and exception messages were not recorded. The categories below are fixed labels derived from the exception cause chain; upstream failures count exceptions reported by the fixture.

| Upstream response | Client protocol preference | TCP_NODELAY | Success / error | Error cause | Accepted connections | Seconds |
| --- | --- | --- | ---: | --- | ---: | ---: |
| HTTP/1.0, no explicit Connection header | HTTP/2 | off | 2,989 / 19 | 19 EOF | 2,989 | 2.330 |
| HTTP/1.0, `Connection: close` | HTTP/2 | off | 3,008 / 0 | none | 3,008 | 2.311 |
| HTTP/1.0, no explicit Connection header | HTTP/1.1 | off | 2,996 / 12 | 12 EOF | 2,996 | 2.143 |
| HTTP/1.1, persistent | HTTP/2 | off | 3,008 / 0 | none | 16 | 7.861 |
| HTTP/1.1, persistent | HTTP/2 | on | 3,008 / 0 | none | 16 | 1.265 |

All five runs recorded zero upstream handler I/O exceptions. A separate raw-socket check of the original fixture observed `HTTP/1.0`, no `Connection` field, `Content-Length: 33`, exactly 33 body bytes and a peer close after the response. Each row is one run, in the listed variants, without a controlled production workload or statistical repetition. The implicit-close fixture reproduces EOF without Clever, and explicit close avoids EOF in this sample; HTTP/2 preference alone is not necessary to reproduce it. Persistent HTTP/1.1 changes connection reuse, while the separate TCP_NODELAY comparison demonstrates a large fixture-specific latency effect. These observations do not prove whether any particular EOF occurred before or after an upstream operation was executed.

## Actual Clever tools/call

On a private test node, the synthetic HTTP upstream, load generator, and Clever JVM ran on the same four-vCPU node. The application used an isolated in-memory H2 database, enabled the composite snapshot with a requested maximum staleness of 5,000 ms, and served TLS MCP over HTTP/1.1. A local GET Tool called the synthetic upstream. Each row is an independent JVM run of 500 warm-up requests and 4,000 measured requests at concurrency 16, with no TCP_NODELAY configuration on the upstream. Accepted upstream connections include warm-up and readiness calls. Latencies include successful measured requests only; the CPU and maximum RSS values describe the sampled JVM, not the whole host.

| Upstream | Success / errors | Error classification | Sampled transport causes | Accepted connections | Successful requests/s | Mean / P95 / P99 / P999 ms | Mean CPU / max RSS |
| --- | ---: | --- | --- | ---: | ---: | --- | --- |
| HTTP/1.0, implicit close | 3,996 / 4 | 4 `jsonrpc_-32603:gateway_execution_failed` | 2 `io` / `eof` | 4,497 | 328.673 | 48.487 / 73.196 / 88.975 / 104.431 | 236.06% / 342,996 KiB |
| HTTP/1.0, explicit `Connection: close` | 4,000 / 0 | none | none | 4,501 | 326.179 | 48.871 / 72.514 / 100.561 / 124.896 | 233.57% / 345,984 KiB |
| HTTP/1.1, persistent | 4,000 / 0 | none | none | 16 | 284.537 | 56.079 / 71.585 / 84.624 / 101.606 | 210.17% / 327,788 KiB |

Warm-up errors were zero in all three runs. Transport logging is rate-limited, so its sampled event count cannot be equated to the number of failures. The two EOF samples and four JSON-RPC errors occurred during the same implicit-close run, but these samples do not classify each error individually. The HTTP/1.1 fixture did not disable Nagle here, and the co-located generator and fixture make these numbers unsuitable for an independent latency or protocol comparison.

The JDK response error can occur after a Tool has been dispatched, and an arbitrary registered Tool may have side effects. Clever does not explicitly retry an ambiguous EOF, but a further experiment showed that its JDK HTTP client can retry internally. On local GraalVM 25, a loopback upstream read a complete GET and closed the connection without replying, then returned success to the next request. The actual `LocalToolExecutor` returned success while the upstream observed **two** requests and the pre-dispatch callback ran **once**. A separate truncated-POST regression checks one request and one callback for that narrower response-body failure; it does not establish that all HTTP methods or failures avoid internal retries. Any repair must preserve authorization checks for every transport attempt and needs a safe dispatch guarantee or an explicit idempotency contract.

Inspection of the installed JDK 25 sources explains the observations. Its HTTP/1 header parser accepts `HTTP/1.x`, but the response exposed to applications is marked `HTTP_1_1`; connection pooling treats an absent response `Connection` header as keep-alive. Its HTTP/1 receiver wraps an EOF before response bytes as `ConnectionExpiredException`, and `MultiExchange` may retry GET/HEAD without invoking Clever's callback. Starting the isolated probe JVM with `jdk.httpclient.redirects.retrylimit=1` produced one request and a failure, but this is a process-wide internal setting that also constrains redirects, authentication and other JDK HTTP clients. It has not been adopted as a product fix. The retry and fence gap remains open.

## Provenance and evidence

The Linux diagnostic source was the earlier component-diagnostic source archive with the LocalToolExecutor fixed-category cause logging change overlaid. Maven used a private source tree and dependency repository on Oracle GraalVM 25+37.1. Node download could not complete; the console classes were reused from the earlier diagnostic build while frontend install/build goals were skipped. Their exact same-tree provenance was not independently established. The resulting JVM JAR is solely for this diagnostic and must not be promoted or treated as an exact release candidate. No Native Image was built.

- Source archive SHA-256: `3fceab4dca76a2a4d3f23154db348d00f4e1f0a55ef553a6bbd539a31bab9b10`.
- Diagnostic JVM JAR SHA-256: `763cbb563bd147e2674522a47190b2345cefdd1cf71fb680c494b82791a4baa5`.
- Reused console JAR SHA-256: `288c0c0317312e9c1e5d1f1ed1af0636be730f0090fe4a21d0e06915267d421f`.
- Sanitized result SHA-256, HTTP/1.0 implicit: `57d058195790889f462de279ffa01c103dce36850affce6cfa170494d3d34059`.
- Sanitized result SHA-256, HTTP/1.0 explicit close: `21964c1e95e1bec25b1411407411e01fdb9ef482de5b23e02e4bb836434b214e`.
- Sanitized result SHA-256, HTTP/1.1: `90aadafcedfa0dbc57cf0814fe8bef5aa5f75d7b653b428ddf69a95046924747`.

The source archive, JAR and sanitized result files were retained under `/tmp/clever-io-candidate-20261121` on the test node; temporary runtime credentials were deleted. This temporary location is not a durable release evidence store.
