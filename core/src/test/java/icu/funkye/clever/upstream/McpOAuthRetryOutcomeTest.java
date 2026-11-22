package icu.funkye.clever.upstream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcp.ToolRetryExecutor;
import icu.funkye.clever.plugins.ToolRetryDirective;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class McpOAuthRetryOutcomeTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void credentialFailureAfterFirst401IsNotASafelyRetryableFirstAttempt() throws Exception {
        exercise("credential");
    }

    @Test
    void fenceFailureAfterFirst401DoesNotSendSecondMcpRequest() throws Exception {
        exercise("fence");
    }

    @Test
    void secondTransportFailureUsesSecondAttemptClassification() throws Exception {
        exercise("transport");
    }

    @Test
    void firstInvalidationFailureReportsFirstResponseWithoutSecondDispatch() throws Exception {
        exercise("invalidation");
    }

    @Test
    void secondInvalidationFailureReportsBothResponsesWithoutClaimingSecondWasUnsent() throws Exception {
        exercise("invalidation2");
    }

    private static void exercise(String scenario) throws Exception {
        AtomicInteger tokenCalls = new AtomicInteger(), mcpCalls = new AtomicInteger(), retries = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int call = tokenCalls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = (call == 2 && scenario.equals("credential")
                            ? "sensitive-token-response"
                            : "{\"access_token\":\"credential-" + call
                                    + "\",\"token_type\":\"Bearer\",\"expires_in\":300}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(call == 2 && scenario.equals("credential") ? 500 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/mcp", exchange -> {
            int call = mcpCalls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            if (call == 1 || scenario.equals("invalidation2")) {
                byte[] body = "sensitive-upstream-body".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(401, body.length);
                exchange.getResponseBody().write(body);
            } else {
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().write('{');
            }
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var oauth = JSON.createObjectNode()
                    .put("grant_type", "token-exchange")
                    .put("token_url", "http://localhost:" + port + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "sensitive-client-secret")
                    .put("target_audience", "https://downstream.example/mcp");
            var gateway = new GatewayRecord(
                    "g1",
                    "gateway",
                    "http://localhost:" + port + "/mcp",
                    "streamable-http",
                    "oauth",
                    oauth,
                    true,
                    Visibility.PRIVATE,
                    null,
                    "owner",
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    1,
                    0,
                    0,
                    0);
            String jwt = jwt();
            var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
            var inbound = new GatewayRequest(
                            "POST", "/mcp", null, Map.of("Authorization", List.of("Bearer " + jwt)), new byte[0], null)
                    .withPrincipal(principal);
            HttpClient http = HttpClient.newHttpClient();
            var targets = new UpstreamTargetPolicy(Set.of("localhost"), false);
            AtomicInteger invalidations = new AtomicInteger();
            icu.funkye.clever.oauth.GatewayOAuthStore store = null;
            if (scenario.startsWith("invalidation")) {
                store = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                        McpOAuthRetryOutcomeTest.class.getClassLoader(),
                        new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                        (proxy, method, args) -> switch (method.getName()) {
                            case "available",
                                    "supportsTokenExchangeCache",
                                    "tryAcquireExchangeLease",
                                    "saveExchangeTokenIfLease" -> true;
                            case "findExchangeToken" -> java.util.Optional.empty();
                            case "deleteExpiredExchangeTokens" -> 0;
                            case "releaseExchangeLease" -> null;
                            case "deleteExchangeTokenIfAccessToken" -> {
                                int call = invalidations.incrementAndGet();
                                if ((scenario.equals("invalidation") && call == 1)
                                        || (scenario.equals("invalidation2") && call == 2))
                                    throw new IllegalStateException("sensitive-jdbc-detail");
                                yield true;
                            }
                            default -> throw new UnsupportedOperationException(method.getName());
                        });
            }
            var provider = new GatewayOAuthTokenProvider(
                    http,
                    Duration.ofSeconds(2),
                    1024 * 1024,
                    0,
                    targets,
                    store,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(60));
            icu.funkye.clever.governance.GatewayGovernanceService governance = null;
            if (scenario.startsWith("invalidation")) {
                var governanceStore =
                        (icu.funkye.clever.governance.GatewayGovernanceStore) java.lang.reflect.Proxy.newProxyInstance(
                                McpOAuthRetryOutcomeTest.class.getClassLoader(),
                                new Class<?>[] {icu.funkye.clever.governance.GatewayGovernanceStore.class},
                                (proxy, method, args) -> switch (method.getName()) {
                                    case "headerPolicy" -> java.util.Optional.empty();
                                    case "acquireCircuitPermit" ->
                                        icu.funkye.clever.governance.GatewayGovernanceStore.CircuitPermit.closed();
                                    case "recordCircuitResult" ->
                                        throw new IllegalStateException("sensitive-governance-jdbc");
                                    default -> throw new UnsupportedOperationException(method.getName());
                                });
                governance = new icu.funkye.clever.governance.GatewayGovernanceService(governanceStore);
            }
            var client = new McpUpstreamClient(
                    http,
                    Duration.ofSeconds(2),
                    1024 * 1024,
                    targets,
                    provider,
                    icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled(),
                    icu.funkye.clever.observability.TelemetryTracer.disabled(),
                    PerUserCredentialProvider.disabled(),
                    icu.funkye.clever.auth.IdentityPropagationSettings.disabled(),
                    icu.funkye.clever.auth.IdentityPropagationSigner.disabled(),
                    governance);
            var params = JSON.createObjectNode().putObject("arguments");
            McpUpstreamClient.PreDispatchAuthorizationCheck fence = () -> {
                if (scenario.equals("fence") && mcpCalls.get() == 1 && tokenCalls.get() >= 2)
                    throw new McpServiceException(-32003, "sensitive-fence-detail");
            };
            assertThatThrownBy(() -> ToolRetryExecutor.execute(
                            () -> client.invoke(gateway, "tools/call", "echo", params, inbound, null, fence),
                            (result, count) -> {
                                retries.incrementAndGet();
                                return ToolRetryDirective.retryAfter(0);
                            }))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(failure -> {
                        var error = (McpServiceException) failure;
                        assertThat(error.code()).isEqualTo(-32003);
                        assertThat(error.data().path("retryable").asBoolean(true))
                                .isFalse();
                        assertThat(error.data().path("outcome").asText()).isEqualTo("unknown");
                        if (scenario.equals("transport")) {
                            assertThat(error.data().path("dispatch_attempted").asBoolean())
                                    .isTrue();
                            assertThat(error.data().has("second_attempt_not_dispatched"))
                                    .isFalse();
                        } else if (scenario.equals("invalidation2")) {
                            assertThat(error.data()
                                            .path("first_response_received")
                                            .asBoolean())
                                    .isTrue();
                            assertThat(error.data()
                                            .path("second_response_received")
                                            .asBoolean())
                                    .isTrue();
                            assertThat(error.data().has("second_attempt_not_dispatched"))
                                    .isFalse();
                        } else {
                            assertThat(error.data()
                                            .path("first_response_received")
                                            .asBoolean())
                                    .isTrue();
                            assertThat(error.data()
                                            .path("second_attempt_not_dispatched")
                                            .asBoolean())
                                    .isTrue();
                        }
                        assertThat(error.getCause()).isNull();
                        assertThat(error.getSuppressed()).isEmpty();
                        assertThat(error.getMessage() + error.data()).doesNotContain("sensitive", jwt, "credential-");
                    });
            assertThat(tokenCalls).hasValue(scenario.equals("invalidation") ? 1 : 2);
            assertThat(mcpCalls).hasValue(scenario.equals("transport") || scenario.equals("invalidation2") ? 2 : 1);
            assertThat(retries).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    private static String jwt() {
        return Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8))
                + "."
                + Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString("{\"sub\":\"user-1\"}".getBytes(StandardCharsets.UTF_8))
                + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString("signature".getBytes(StandardCharsets.UTF_8));
    }
}
