package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AzureOpenAiTest {
    private static final String TENANT = "11111111-1111-1111-1111-111111111111";
    private static final String CLIENT = "22222222-2222-2222-2222-222222222222";
    private static final String PASSWORD = "fixture+secret&value=x";
    private static final String ENTRA =
            """
            {"tenant_id":"%s","client_id":"%s","client_secret":"%s"}
            """
                    .formatted(TENANT, CLIENT, PASSWORD)
                    .trim();
    private static final Duration BUDGET = Duration.ofSeconds(4);

    @Test
    void mapsVersionedDeploymentAndV1Endpoints() {
        var base = URI.create("https://fixture.openai.azure.com");
        assertThat(AzureOpenAi.endpoint(base, "app-4o", "chat/completions").toString())
                .endsWith("/openai/deployments/app-4o/chat/completions?api-version=2024-10-21");
        assertThat(AzureOpenAi.endpoint(URI.create(base + "?api-version=2025-01-01-preview"), "embed-1", "embeddings")
                        .toString())
                .endsWith("/openai/deployments/embed-1/embeddings?api-version=2025-01-01-preview");
        assertThat(AzureOpenAi.endpoint(URI.create(base + "?api-version=v1"), "embed-1", "embeddings")
                        .toString())
                .isEqualTo(base + "/openai/v1/embeddings");
        assertThatThrownBy(() -> AzureOpenAi.version(URI.create(base + "?api-version=v1&other=1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AzureOpenAi.endpoint(base, "name/../other", "embeddings"))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> AzureOpenAi.validateCredential(ENTRA.replace(TENANT, "../wrong")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(PASSWORD);
    }

    @Test
    void usesFreshEntraBearerAndEncodesFormWithoutSendingAnApiKey() throws Exception {
        var calls = new AtomicInteger();
        var exchanges = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/" + TENANT + "/oauth2/v2.0/token", exchange -> {
            try (exchange) {
                String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                exchanges.add(exchange.getRequestMethod() + "\n"
                        + exchange.getRequestHeaders().getFirst("Content-Type") + "\n"
                        + form);
                String token = "token-" + calls.incrementAndGet();
                String reply = "{\"token_type\":\"Bearer\",\"expires_in\":60,\"access_token\":\"" + token + "\"}";
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try (var http = new ApacheLlmTransport(1, BUDGET)) {
            var azure = new AzureOpenAi(
                    http, URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
            var base = URI.create("https://fixture.openai.azure.com");
            var key = azure.authorize(base, "managed-key", BUDGET, RequestAbortSignal.NONE);
            assertThat(key.exchanged()).isFalse();
            assertThat(key.headers()).containsExactlyEntriesOf(java.util.Map.of("api-key", "managed-key"));
            assertThat(calls.get()).isZero();
            var first = azure.authorize(base, ENTRA, BUDGET, RequestAbortSignal.NONE);
            var second = azure.authorize(URI.create(base + "?api-version=v1"), ENTRA, BUDGET, RequestAbortSignal.NONE);
            assertThat(first.exchanged()).isTrue();
            assertThat(first.headers()).containsExactlyEntriesOf(java.util.Map.of("Authorization", "Bearer token-1"));
            assertThat(second.headers()).containsExactlyEntriesOf(java.util.Map.of("Authorization", "Bearer token-2"));
            assertThat(exchanges).hasSize(2).allSatisfy(form -> {
                assertThat(form)
                        .startsWith("POST\napplication/x-www-form-urlencoded\ngrant_type=client_credentials")
                        .contains("client_secret=fixture%2Bsecret%26value%3Dx");
                assertThat(URLDecoder.decode(form, StandardCharsets.UTF_8)).contains("client_secret=" + PASSWORD);
            });
            assertThat(URLDecoder.decode(exchanges.get(0), StandardCharsets.UTF_8))
                    .contains("scope=https://cognitiveservices.azure.com/.default");
            assertThat(URLDecoder.decode(exchanges.get(1), StandardCharsets.UTF_8))
                    .contains("scope=https://ai.azure.com/.default");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void quotaRejectionPreventsTokenExchangeAndStaleFencePreventsInference() throws Exception {
        var deny = new AtomicBoolean(true);
        var finished = new AtomicInteger();
        LlmUsageStore store = new LlmUsageStore() {
            @Override
            public boolean begin(Key key, String caller, LlmRegistry.Model model, boolean stream, long started) {
                if (deny.get()) throw new LlmQuotaStore.Exceeded(1);
                return true;
            }

            @Override
            public boolean finish(
                    Key key,
                    PlatformRuntimeMetrics.LlmStreamOutcome outcome,
                    Counts usage,
                    long duration,
                    Long content) {
                finished.incrementAndGet();
                return true;
            }

            @Override
            public Aggregate aggregate(String team, String caller, String model, String provider) {
                throw new UnsupportedOperationException();
            }
        };
        var identityCalls = new AtomicInteger();
        var modelCalls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/" + TENANT + "/oauth2/v2.0/token", exchange -> {
            try (exchange) {
                identityCalls.incrementAndGet();
                byte[] bytes =
                        """
                        {"access_token":"fresh","expires_in":60,"token_type":"Bearer"}
                        """
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.createContext("/providers/cohere/v2/rerank", exchange -> {
            try (exchange) {
                modelCalls.incrementAndGet();
                exchange.sendResponseHeaders(500, -1);
            }
        });
        server.createContext("/openai/v1/chat/completions", exchange -> {
            try (exchange) {
                modelCalls.incrementAndGet();
                exchange.sendResponseHeaders(500, -1);
            }
        });
        server.start();
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (var http = new ApacheLlmTransport(1, BUDGET);
                var adapter = new OpenAiChatAdapter(
                        http,
                        BUDGET,
                        4096,
                        4096,
                        PlatformRuntimeMetrics.disabled(),
                        store,
                        new AzureOpenAi(http, origin))) {
            var body = OpenAiChatJson.JSON.createObjectNode();
            body.putArray("messages").addObject().put("role", "user").put("content", "hello");
            var model = new LlmRegistry.Model("alias", "team", "chat", "provider", "deployment", true, 0);
            var base = URI.create(origin + "?api-version=v1");
            assertThatThrownBy(() -> adapter.invokeAzure(
                            body,
                            null,
                            model,
                            base,
                            ENTRA,
                            RequestAbortSignal.NONE,
                            new LlmUsageStore.Key("denied", 1),
                            "caller",
                            adapter.deadline(),
                            false,
                            () -> {
                                throw new AssertionError("Quota denied before the fence");
                            }))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
            assertThat(identityCalls.get()).isZero();
            assertThat(finished.get()).isZero();

            deny.set(false);
            assertThatThrownBy(() -> adapter.invokeAzure(
                            body,
                            null,
                            model,
                            base,
                            ENTRA,
                            RequestAbortSignal.NONE,
                            new LlmUsageStore.Key("stale", 1),
                            "caller",
                            adapter.deadline(),
                            false,
                            () -> {
                                throw new LlmCallerAccess.Denied();
                            }))
                    .isInstanceOf(LlmCallerAccess.Denied.class);
            assertThat(identityCalls.get()).isEqualTo(1);
            assertThat(modelCalls.get()).isZero();
            assertThat(finished.get()).isEqualTo(1);

            var rerank = OpenAiRerank.request(
                    """
                    {"model":"rank","query":"hello","documents":["world"]}
                    """
                            .getBytes(StandardCharsets.UTF_8));
            var rerankModel = new LlmRegistry.Model(
                    "rank", "team", "rank", "provider", "deployment", true, 0, LlmRegistry.Capability.RERANK);
            deny.set(true);
            assertThatThrownBy(() -> adapter.invokeAzureCohere(
                            rerank,
                            null,
                            rerankModel,
                            origin,
                            ENTRA,
                            RequestAbortSignal.NONE,
                            new LlmUsageStore.Key("cohere-denied", 1),
                            "caller",
                            adapter.deadline(),
                            () -> {
                                throw new AssertionError("Quota denied before the fence");
                            }))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
            assertThat(identityCalls.get()).isEqualTo(1);

            deny.set(false);
            assertThatThrownBy(() -> adapter.invokeAzureCohere(
                            rerank,
                            null,
                            rerankModel,
                            origin,
                            ENTRA,
                            RequestAbortSignal.NONE,
                            new LlmUsageStore.Key("cohere-stale", 1),
                            "caller",
                            adapter.deadline(),
                            () -> {
                                throw new LlmCallerAccess.Denied();
                            }))
                    .isInstanceOf(LlmCallerAccess.Denied.class);
            assertThat(identityCalls.get()).isEqualTo(2);
            assertThat(modelCalls.get()).isZero();
            assertThat(finished.get()).isEqualTo(2);
        } finally {
            server.stop(0);
        }
    }
}
