package icu.funkye.clever.plugins;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class PluginPipelineHttpTest {
    @Test
    void preTransformsBenignHeadersButProtectedHeadersAreImmutable() {
        CleverPlugin plugin = new CleverPlugin() {
            public String name() {
                return "http-pre";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            public PluginDecision onHttpPreRequest(HttpPreRequestContext c) {
                ObjectNode h = c.headers();
                h.remove("x-drop");
                h.put("x-added", "plugin");
                h.put("authorization", "Bearer forged");
                h.put("cookie", "forged=1");
                h.put("x-api-key", "forged");
                h.put("X-Goog-Api-Key", "forged");
                h.put("SEC-WebSocket-Protocol", "openai-insecure-api-key.forged");
                h.put("x-vault-secret", "forged");
                return PluginDecision.allow(h);
            }
        };
        try (PluginPipeline p = pipeline(plugin)) {
            GatewayRequest in = request(Map.of(
                    "authorization",
                    List.of("Bearer client"),
                    "cookie",
                    List.of("sid=client"),
                    "x-api-key",
                    List.of("client-key"),
                    "X-Goog-Api-Key",
                    List.of("gemini-one", "gemini-two"),
                    "Sec-WebSocket-Protocol",
                    List.of("realtime", "openai-insecure-api-key.client"),
                    "x-vault-secret",
                    List.of("vault"),
                    "x-drop",
                    List.of("remove"),
                    "x-keep",
                    List.of("client")));
            GatewayRequest out = p.beforeHttp(in);
            assertThat(out.header("x-added")).isEqualTo("plugin");
            assertThat(out.header("x-drop")).isNull();
            assertThat(out.header("authorization")).isEqualTo("Bearer client");
            assertThat(out.header("cookie")).isEqualTo("sid=client");
            assertThat(out.header("x-api-key")).isEqualTo("client-key");
            assertThat(out.headerValues("x-goog-api-key")).containsExactly("gemini-one", "gemini-two");
            assertThat(out.headerValues("sec-websocket-protocol"))
                    .containsExactly("realtime", "openai-insecure-api-key.client");
            assertThat(out.header("x-vault-secret")).isEqualTo("vault");
            GatewayRequest absent = p.beforeHttp(request(Map.of("x-keep", List.of("client"))));
            assertThat(absent.header("x-goog-api-key")).isNull();
            assertThat(absent.header("sec-websocket-protocol")).isNull();
        }
    }

    @Test
    void externalHttpHooksNeverReceiveGeminiOrWebSocketCredentials() {
        var headers = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        headers.put("X-Goog-API-Key", "gemini-secret");
        headers.put("SEC-WebSocket-Protocol", "openai-insecure-api-key.secret");
        headers.put("x-ordinary", "visible");
        var safe = PluginPipeline.safeExternalRequestHeaders(headers);
        assertThat(safe.toString()).doesNotContain("gemini-secret", "openai-insecure-api-key", "secret");
        assertThat(safe.get("x-ordinary").asText()).isEqualTo("visible");
    }

    @Test
    void preFailureAndDenyAreFailOpenAndDeadlineIsBounded() {
        CleverPlugin broken = new CleverPlugin() {
            public String name() {
                return "broken";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            public PluginDecision onHttpPreRequest(HttpPreRequestContext c) {
                throw new IllegalStateException("boom");
            }
        };
        try (PluginPipeline p = pipeline(broken)) {
            GatewayRequest in = request(Map.of("x-original", List.of("yes")));
            assertThat(p.beforeHttp(in).headers()).isEqualTo(in.headers());
        }
        CleverPlugin deny = new CleverPlugin() {
            public String name() {
                return "deny";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            public PluginDecision onHttpPreRequest(HttpPreRequestContext c) {
                return PluginDecision.deny("ignored");
            }
        };
        try (PluginPipeline p = pipeline(deny)) {
            GatewayRequest in = request(Map.of("x-original", List.of("yes")));
            assertThat(p.beforeHttp(in).headers()).isEqualTo(in.headers());
        }
        CleverPlugin slow = new CleverPlugin() {
            public String name() {
                return "slow-http";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            public PluginDecision onHttpPreRequest(HttpPreRequestContext c) {
                try {
                    Thread.sleep(160);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return PluginDecision.allow(c.headers());
            }
        };
        try (PluginPipeline p = new PluginPipeline(
                new PluginRegistry(true, List.of(slow)),
                new PluginExecutionSettings(Duration.ofMillis(200), Duration.ofMillis(35), 2))) {
            GatewayRequest in = request(Map.of("x-original", List.of("yes")));
            long started = System.nanoTime();
            assertThat(p.beforeHttp(in).headers()).isEqualTo(in.headers());
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(150));
        }
    }

    @Test
    void postTransformsBenignResponseHeadersAndFailuresPreserveResponse() {
        CleverPlugin plugin = new CleverPlugin() {
            public String name() {
                return "http-post";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_POST_REQUEST);
            }

            public PluginDecision onHttpPostRequest(HttpPostRequestContext c) {
                ObjectNode h = c.responseHeaders();
                h.put("x-post", "yes");
                h.put("set-cookie", "forged=1");
                return PluginDecision.allow(h);
            }
        };
        try (PluginPipeline p = pipeline(plugin)) {
            GatewayResponse in =
                    new GatewayResponse(201, Map.of("set-cookie", "server=1", "x-before", "ok"), "body".getBytes());
            GatewayResponse out = p.afterHttp(request(Map.of()), in);
            assertThat(out.status()).isEqualTo(201);
            assertThat(out.body()).isEqualTo("body".getBytes());
            assertThat(out.headers()).containsEntry("x-post", "yes").containsEntry("set-cookie", "server=1");
        }
        CleverPlugin broken = new CleverPlugin() {
            public String name() {
                return "post-broken";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_POST_REQUEST);
            }

            public PluginDecision onHttpPostRequest(HttpPostRequestContext c) {
                throw new IllegalStateException("boom");
            }
        };
        try (PluginPipeline p = pipeline(broken)) {
            GatewayResponse in = GatewayResponse.text(200, "ok");
            assertThat(p.afterHttp(request(Map.of()), in)).isSameAs(in);
        }
    }

    private static GatewayRequest request(Map<String, List<String>> headers) {
        return new GatewayRequest(
                "GET", "/health", null, headers, new byte[0], new InetSocketAddress("127.0.0.1", 12345));
    }

    private static PluginPipeline pipeline(CleverPlugin plugin) {
        return new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofMillis(250), Duration.ofMillis(500), 4));
    }
}
