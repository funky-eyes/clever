package icu.funkye.clever.a2a;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class A2ADirectInvocationFenceTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void directInvokeAndJsonRpcDoNotSendCredentialsAfterConcurrentAgentChanges() throws Exception {
        AtomicInteger network = new AtomicInteger();
        AtomicReference<String> lastAuthorization = new AtomicReference<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", exchange -> {
            try {
                network.incrementAndGet();
                lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                JsonNode received = JSON.readTree(exchange.getRequestBody());
                ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0");
                reply.set("id", received.path("id").deepCopy());
                reply.putObject("result").put("ok", true);
                byte[] response = reply.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        http.start();
        try {
            UpstreamTargetPolicy targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            A2AExecutor executor =
                    new A2AExecutor(ApacheHttpTestClients.bounded(), Duration.ofSeconds(2), 64 * 1024, targets);
            String endpoint = "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a";

            for (String route : List.of("invoke", "jsonrpc")) {
                for (String mutation : List.of(
                        "rotate",
                        "rotate-unversioned",
                        "endpoint-unversioned",
                        "disable",
                        "delete",
                        "rename",
                        "scope")) {
                    A2AAgentRecord first = new A2AAgentRecord(
                            "agent-1",
                            "planner",
                            endpoint,
                            "jsonrpc",
                            "1.0",
                            null,
                            List.of(),
                            "bearer",
                            JSON.createObjectNode().put("token", "old-secret"),
                            List.of(),
                            2_000L,
                            true,
                            Visibility.PUBLIC,
                            null,
                            null,
                            1L,
                            1L,
                            0L);
                    A2AAgentRecord changed = new A2AAgentRecord(
                            first.id(),
                            "rename".equals(mutation) ? "renamed" : first.name(),
                            "endpoint-unversioned".equals(mutation) ? "http://127.0.0.1:9/moved" : first.endpointUrl(),
                            first.agentType(),
                            first.protocolVersion(),
                            first.description(),
                            first.passthroughHeaders(),
                            first.authType(),
                            ("rotate".equals(mutation) || "rotate-unversioned".equals(mutation))
                                    ? JSON.createObjectNode().put("token", "new-secret")
                                    : first.authConfig(),
                            first.tags(),
                            first.timeoutMs(),
                            !"disable".equals(mutation),
                            "scope".equals(mutation) ? Visibility.PRIVATE : first.visibility(),
                            first.teamId(),
                            "scope".equals(mutation) ? "other-owner" : first.ownerId(),
                            first.createdAt(),
                            first.updatedAt() + 1,
                            ("scope".equals(mutation)
                                            || "rotate-unversioned".equals(mutation)
                                            || "endpoint-unversioned".equals(mutation))
                                    ? first.version()
                                    : first.version() + 1);
                    AtomicReference<A2AAgentRecord> live = new AtomicReference<>(first);
                    AtomicBoolean changeOnFirstLookup = new AtomicBoolean(true);
                    A2AAgentStore store = new A2AAgentStore() {
                        public List<A2AAgentRecord> list(boolean includeInactive) {
                            A2AAgentRecord value = live.get();
                            return value == null || (!includeInactive && !value.enabled()) ? List.of() : List.of(value);
                        }

                        public Optional<A2AAgentRecord> get(String id) {
                            return Optional.ofNullable(live.get())
                                    .filter(agent -> agent.id().equals(id));
                        }

                        public Optional<A2AAgentRecord> findByName(String name) {
                            A2AAgentRecord snapshot = live.get();
                            if (snapshot != null
                                    && name.equals(snapshot.name())
                                    && changeOnFirstLookup.compareAndSet(true, false)) {
                                live.set("delete".equals(mutation) ? null : changed);
                            }
                            return Optional.ofNullable(snapshot).filter(agent -> name.equals(agent.name()));
                        }

                        public A2AAgentRecord create(A2AAgentRecord value) {
                            throw new UnsupportedOperationException();
                        }

                        public A2AAgentRecord update(A2AAgentRecord value, long version) {
                            throw new UnsupportedOperationException();
                        }

                        public boolean delete(String id) {
                            throw new UnsupportedOperationException();
                        }
                    };
                    A2AManagementApi api = new A2AManagementApi(store, null, null, null, executor, targets);
                    String json = "invoke".equals(route)
                            ? "{\"parameters\":{\"query\":\"hello\"}}"
                            : "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":\"request-7\"}";
                    GatewayRequest incoming = new GatewayRequest(
                            "POST",
                            "/a2a/planner/" + route,
                            null,
                            Map.of("content-type", List.of("application/json")),
                            json.getBytes(StandardCharsets.UTF_8),
                            new InetSocketAddress("127.0.0.1", 1),
                            Map.of("name", "planner"),
                            Principal.bootstrap());
                    int before = network.get();
                    GatewayResponse rejected = "invoke".equals(route) ? api.invoke(incoming) : api.jsonrpc(incoming);
                    assertThat(rejected.status()).as(route + "/" + mutation).isEqualTo(409);
                    JsonNode rejectedBody = JSON.readTree(rejected.body());
                    if ("invoke".equals(route)) {
                        assertThat(rejectedBody.path("detail").asText())
                                .isEqualTo("A2A agent changed during invocation");
                    } else {
                        assertThat(rejectedBody.path("error").path("code").asInt())
                                .isEqualTo(-32003);
                        assertThat(rejectedBody.path("id").asText()).isEqualTo("request-7");
                    }
                    assertThat(network).as(route + "/" + mutation).hasValue(before);

                    if ("rotate".equals(mutation) || "rotate-unversioned".equals(mutation)) {
                        GatewayResponse fresh = "invoke".equals(route) ? api.invoke(incoming) : api.jsonrpc(incoming);
                        assertThat(fresh.status()).isEqualTo(200);
                        assertThat(network).hasValue(before + 1);
                        assertThat(lastAuthorization.get()).isEqualTo("Bearer new-secret");
                    }
                }
            }
        } finally {
            http.stop(0);
        }
    }
}
