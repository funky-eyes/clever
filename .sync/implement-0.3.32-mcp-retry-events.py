from pathlib import Path


def replace_once(path: str, old: str, new: str) -> None:
    file = Path(path)
    text = file.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"expected one anchor in {path}, found {count}: {old[:80]!r}")
    file.write_text(text.replace(old, new, 1))


client = "core/src/main/java/icu/funkye/clever/upstream/McpUpstreamClient.java"
replace_once(
    client,
    '''            response = send(builder, outboundBody, method);''',
    '''            response = send(builder, outboundBody, method, Map.of(
                    "retry.reason", "oauth_token_exchange_401",
                    "retry.attempt", 2));''')

replace_once(
    client,
    '''    private UpstreamResponse send(HttpRequest.Builder builder, String body, String method) throws Exception {
        long started = metrics.startTimer();
        String metricMethod = PlatformRuntimeMetrics.normalizeMcpMethod(method);
        TelemetryTracer.SpanScope span = tracer.startClientSpan("MCP " + metricMethod,
                Map.of("rpc.system", "mcp", "rpc.method", metricMethod, "http.request.method", "POST"));
        try {
            if (span.traceparent() != null) builder.setHeader("traceparent", span.traceparent());
            if (span.tracestate() != null) builder.setHeader("tracestate", span.tracestate());''',
    '''    private UpstreamResponse send(HttpRequest.Builder builder, String body, String method) throws Exception {
        return send(builder, body, method, null);
    }

    private UpstreamResponse send(HttpRequest.Builder builder, String body, String method,
                                  Map<String, ?> retryEventAttributes) throws Exception {
        long started = metrics.startTimer();
        String metricMethod = PlatformRuntimeMetrics.normalizeMcpMethod(method);
        TelemetryTracer.SpanScope span = tracer.startClientSpan("MCP " + metricMethod,
                Map.of("rpc.system", "mcp", "rpc.method", metricMethod, "http.request.method", "POST"));
        try {
            if (retryEventAttributes != null && !retryEventAttributes.isEmpty()) {
                span.addEvent("retry", retryEventAttributes);
            }
            if (span.traceparent() != null) builder.setHeader("traceparent", span.traceparent());
            if (span.tracestate() != null) builder.setHeader("tracestate", span.tracestate());''')

replace_once(
    client,
    '''        } catch (Exception | Error failure) {
            span.markError();
            metrics.observeUpstreamMcp(method, 0, "upstream_error", started);''',
    '''        } catch (Exception | Error failure) {
            span.addEvent("exception", Map.of("exception.type", failure.getClass().getName()));
            span.markError();
            metrics.observeUpstreamMcp(method, 0, "upstream_error", started);''')


oauth_test = "core/src/test/java/icu/funkye/clever/upstream/McpUpstreamOAuthTest.java"
replace_once(
    oauth_test,
    '''import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;''',
    '''import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.SpanData;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;''')

replace_once(
    oauth_test,
    '''        GatewayOAuthTokenProvider oauthProvider = new GatewayOAuthTokenProvider(
                http, Duration.ofSeconds(2), 1024 * 1024, 0, policy);
        McpUpstreamClient client = new McpUpstreamClient(
                http, Duration.ofSeconds(2), 1024 * 1024, policy, oauthProvider);
        String jwt = jwt("user-1");''',
    '''        GatewayOAuthTokenProvider oauthProvider = new GatewayOAuthTokenProvider(
                http, Duration.ofSeconds(2), 1024 * 1024, 0, policy);
        List<SpanData> spans = new ArrayList<>();
        TelemetryTracer tracer = new TelemetryTracer(true, 1.0, spans::add);
        McpUpstreamClient client = new McpUpstreamClient(
                http, Duration.ofSeconds(2), 1024 * 1024, policy, oauthProvider,
                PlatformRuntimeMetrics.disabled(), tracer);
        String jwt = jwt("user-1");''')

replace_once(
    oauth_test,
    '''        assertThat(upstreamAuthorizations).containsExactly("Bearer exchanged-1", "Bearer exchanged-2");
        assertThat(upstreamAuthorizations).doesNotContain("Bearer " + jwt);''',
    '''        assertThat(upstreamAuthorizations).containsExactly("Bearer exchanged-1", "Bearer exchanged-2");
        assertThat(upstreamAuthorizations).doesNotContain("Bearer " + jwt);
        assertThat(spans).hasSize(2);
        assertThat(spans.get(0).events()).isEmpty();
        assertThat(spans.get(1).events()).hasSize(1);
        assertThat(spans.get(1).events().getFirst().name()).isEqualTo("retry");
        assertThat(spans.get(1).events().getFirst().attributes()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "retry.reason", "oauth_token_exchange_401",
                "retry.attempt", 2L));''')


client_test = "core/src/test/java/icu/funkye/clever/upstream/McpUpstreamClientTest.java"
replace_once(
    client_test,
    '''    }
}''',
    '''    }

    @Test
    void failedHttpAttemptAddsOnlyLowCardinalityExceptionTypeEvent() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                byte[] response = ("{\\\"padding\\\":\\\"" + "x".repeat(256) + "\\\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    http, Duration.ofSeconds(5), 64, 0, policy);
            List<SpanData> spans = new ArrayList<>();
            TelemetryTracer tracer = new TelemetryTracer(true, 1.0, spans::add);
            McpUpstreamClient client = new McpUpstreamClient(http, Duration.ofSeconds(5), 64,
                    policy, oauth, PlatformRuntimeMetrics.disabled(), tracer);
            GatewayRecord gateway = new GatewayRecord("g1", "gateway",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp", "streamable-http", "open", null,
                    true, Visibility.PUBLIC, null, null, Map.of(), List.of(), 1, 1, 1, 0, 0, 0);

            assertThatThrownBy(() -> client.invoke(gateway, "tools/list"))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");

            assertThat(spans).hasSize(1);
            SpanData span = spans.getFirst();
            assertThat(span.error()).isTrue();
            assertThat(span.events()).hasSize(1);
            assertThat(span.events().getFirst().name()).isEqualTo("exception");
            assertThat(span.events().getFirst().attributes()).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "exception.type", McpServiceException.class.getName()));
        } finally {
            server.stop(0);
        }
    }
}''')
