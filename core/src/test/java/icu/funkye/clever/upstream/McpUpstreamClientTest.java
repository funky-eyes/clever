package icu.funkye.clever.upstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.AgentPrincipal;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.SpanData;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class McpUpstreamClientTest {
    @Test
    void boundedReaderAcceptsExactLimitAndRejectsOverflow() throws Exception {
        byte[] exact = "12345678".getBytes(StandardCharsets.UTF_8);
        assertThat(McpUpstreamClient.readBounded(new ByteArrayInputStream(exact), exact.length))
                .isEqualTo("12345678");

        assertThatThrownBy(() -> McpUpstreamClient.readBounded(new ByteArrayInputStream(exact), exact.length - 1))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
    }

    @Test
    void signedIdentityOverridesCallerAndGatewaySpoofing() throws Exception {
        AtomicReference<String> userId = new AtomicReference<>();
        AtomicReference<String> email = new AtomicReference<>();
        AtomicReference<String> teams = new AtomicReference<>();
        AtomicReference<String> signature = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                userId.set(exchange.getRequestHeaders().getFirst("X-Forwarded-User-Id"));
                email.set(exchange.getRequestHeaders().getFirst("X-Forwarded-User-Email"));
                teams.set(exchange.getRequestHeaders().getFirst("X-Forwarded-User-Teams"));
                signature.set(exchange.getRequestHeaders().getFirst("X-Forwarded-User-Signature"));
                byte[] response = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"resultType\":\"complete\",\"tools\":[]}}"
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
                    http, Duration.ofSeconds(5), 64 * 1024, 0, policy);
            UserRecord user = new UserRecord("real-user", "real.name", "real@example.com", "Real User", null,
                    true, false, 1, 1, 0);
            IdentityPropagation propagation = IdentityPropagation.forTest(
                    Set.of("127.0.0.1"), "0123456789abcdef0123456789abcdef",
                    id -> Optional.of(user), () -> 1_800_000_000L);
            McpUpstreamClient client = new McpUpstreamClient(http, Duration.ofSeconds(5), 64 * 1024,
                    policy, oauth, PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), propagation);
            GatewayRecord gateway = new GatewayRecord("g1", "gateway",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp", "streamable-http", "open", null,
                    true, Visibility.PUBLIC, null, null,
                    Map.of("X-Forwarded-User-Id", "gateway-spoof",
                            "X-Forwarded-User-Signature", "v1=gateway-spoof"),
                    List.of(), 1, 1, 1, 0, 0, 0);
            Principal principal = new Principal(user.id(), CredentialType.SESSION, Set.of(),
                    Set.of("team-2", "team-1"), false);
            GatewayRequest incoming = new GatewayRequest("POST", "/mcp", null,
                    Map.of("X-Forwarded-User-Id", List.of("caller-spoof"),
                            "X-Forwarded-User-Email", List.of("caller@example.net")),
                    new byte[0], null).withPrincipal(principal);

            assertThat(client.invoke(gateway, "tools/list", null, null, incoming)).isNotNull();

            assertThat(userId.get()).isEqualTo("real-user");
            assertThat(email.get()).isEqualTo("real@example.com");
            assertThat(teams.get()).isEqualTo("team-1,team-2");
            assertThat(signature.get()).startsWith("v1=").doesNotContain("spoof");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void signedAgentClaimsReplaceSpoofedAgentHeadersAndRawCredentialNeverLeavesClever() throws Exception {
        AtomicReference<String> agentId = new AtomicReference<>();
        AtomicReference<String> agentName = new AtomicReference<>();
        AtomicReference<String> rawAgentCredential = new AtomicReference<>();
        AtomicReference<String> signature = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                agentId.set(exchange.getRequestHeaders().getFirst("X-Forwarded-Agent-Id"));
                agentName.set(exchange.getRequestHeaders().getFirst("X-Forwarded-Agent-Name"));
                rawAgentCredential.set(exchange.getRequestHeaders().getFirst("X-Clever-Agent-Authorization"));
                signature.set(exchange.getRequestHeaders().getFirst("X-Forwarded-User-Signature"));
                byte[] response = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"resultType\":\"complete\",\"tools\":[]}}"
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
                    http, Duration.ofSeconds(5), 64 * 1024, 0, policy);
            UserRecord user = new UserRecord("real-user", "real.name", "real@example.com", "Real User", null,
                    true, false, 1, 1, 0);
            IdentityPropagation propagation = IdentityPropagation.forTest(
                    Set.of("127.0.0.1"), "0123456789abcdef0123456789abcdef",
                    id -> Optional.of(user), () -> 1_800_000_000L);
            McpUpstreamClient client = new McpUpstreamClient(http, Duration.ofSeconds(5), 64 * 1024,
                    policy, oauth, PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), propagation);
            GatewayRecord gateway = new GatewayRecord("g1", "gateway",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp", "streamable-http", "open", null,
                    true, Visibility.PUBLIC, null, null,
                    Map.of("X-Forwarded-Agent-Id", "gateway-spoof",
                            "X-Clever-Agent-Authorization", "Bearer gateway-secret"),
                    List.of(), 1, 1, 1, 0, 0, 0);
            Principal effectiveHuman = new Principal(user.id(), CredentialType.SESSION, Set.of("tools.read"),
                    Set.of("team-1"), false);
            AgentPrincipal agent = new AgentPrincipal(
                    "agent-jti-real", "finance-agent", "issuer-user",
                    Set.of("tools.read"), Set.of("team-1"), 100, 200);
            GatewayRequest incoming = new GatewayRequest("POST", "/mcp", null,
                    Map.of("X-Forwarded-Agent-Id", List.of("caller-spoof"),
                            "X-Clever-Agent-Authorization", List.of("Bearer caller-secret")),
                    new byte[0], null)
                    .withPrincipal(effectiveHuman)
                    .withAgentPrincipal(agent);

            assertThat(client.invoke(gateway, "tools/list", null, null, incoming)).isNotNull();

            assertThat(agentId.get()).isEqualTo("agent-jti-real");
            assertThat(agentName.get()).isEqualTo("finance-agent");
            assertThat(rawAgentCredential.get()).isNull();
            assertThat(signature.get()).startsWith("v2=").doesNotContain("spoof");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void tracingOverridesInboundTraceHeadersForEachMcpHttpAttempt() throws Exception {
        AtomicReference<String> traceparent = new AtomicReference<>();
        AtomicReference<String> tracestate = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                traceparent.set(exchange.getRequestHeaders().getFirst("traceparent"));
                tracestate.set(exchange.getRequestHeaders().getFirst("tracestate"));
                byte[] response = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"resultType\":\"complete\",\"tools\":[]}}"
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
                    http, Duration.ofSeconds(5), 64 * 1024, 0, policy);
            List<SpanData> spans = new ArrayList<>();
            TelemetryTracer tracer = new TelemetryTracer(true, 1.0, spans::add);
            McpUpstreamClient client = new McpUpstreamClient(http, Duration.ofSeconds(5), 64 * 1024,
                    policy, oauth, PlatformRuntimeMetrics.disabled(), tracer);
            GatewayRecord gateway = new GatewayRecord("g1", "gateway",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp", "streamable-http", "open", null,
                    true, Visibility.PUBLIC, null, null, Map.of(), List.of(), 1, 1, 1, 0, 0, 0);
            String incomingTraceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
            GatewayRequest incoming = new GatewayRequest("POST", "/mcp", null,
                    Map.of("traceparent", List.of(incomingTraceparent), "tracestate", List.of("vendor=value")),
                    new byte[0], null);

            try (TelemetryTracer.SpanScope ignored = tracer.startServerSpan(incoming, "POST", "/mcp")) {
                assertThat(client.invoke(gateway, "tools/list", null, null, incoming)).isNotNull();
            }

            assertThat(traceparent.get()).startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736-").endsWith("-01");
            assertThat(traceparent.get()).isNotEqualTo(incomingTraceparent);
            assertThat(tracestate.get()).isEqualTo("vendor=value");
            assertThat(spans).hasSize(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failedHttpAttemptAddsOnlyLowCardinalityExceptionTypeEvent() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                byte[] response = ("{\"padding\":\"" + "x".repeat(256) + "\"}")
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
}
