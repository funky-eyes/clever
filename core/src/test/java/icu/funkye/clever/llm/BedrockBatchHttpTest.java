package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.LlmSpendStore.Currency.USD;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
class BedrockBatchHttpTest {
    private static final String TITAN = "amazon.titan-embed-text-v2:0";
    private static final String NOVA = "amazon.nova-pro-v1:0";
    private static final String CLAUDE = "anthropic.claude-sonnet-4-5-20250929-v1:0";
    private static final String AWS =
            """
            {"region":"us-east-1","access_key_id":"AKIAIOSFODNN7EXAMPLE",
             "secret_access_key":"wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY","session_token":"test-session-token"}
            """;
    private static final String CHAT =
            """
            {"model":"alias","messages":[{"role":"user","content":"Return a profile as JSON"}],
             "response_format":{"type":"json_schema","json_schema":{"name":"profile","strict":true,
              "schema":{"type":"object","required":["name"],"properties":{"name":{"type":"string"}}}}}}
            """;
    private static final String BATCH =
            """
            {"model":"alias","input":["one","two","one"],"dimensions":256,"encoding_format":"base64"}
            """;

    record Call(String path, String authorization, String session, JsonNode body) {}

    record Client(
            NettyHttp1TestServer gateway,
            String bearer,
            String team,
            String model,
            JdbcLlmUsageStore usage,
            JdbcLlmQuotaStore quotas,
            List<Call> calls,
            Runnable rotateOnNextReply,
            JdbcLlmRegistry registry,
            String provider,
            String tokenId,
            AtomicReference<Runnable> onReply,
            AtomicReference<byte[]> nextReply) {
        HttpResponse<String> chat(String body) throws Exception {
            return gateway.post("/v1/chat/completions", bearer, body);
        }

        HttpResponse<String> embed(String body) throws Exception {
            return gateway.post("/v1/embeddings", bearer, body);
        }

        List<LlmUsageStore.Attempt> attempts(HttpResponse<String> result) throws Exception {
            return usage.diagnostics(
                    team, result.headers().firstValue("x-clever-request-id").orElseThrow());
        }

        void assertSettledStream(HttpResponse<String> result) throws Exception {
            var request = result.headers().firstValue("x-clever-request-id").orElseThrow();
            var row = StreamUsageAssertions.settled(usage, team, request);
            assertThat(row.outcome()).isEqualTo("SUCCESS");
            assertThat(row.totalTokens()).isEqualTo(7L);
        }

        void budget(String limit) throws Exception {
            var spend = usage.spend();
            spend.replacePricing(
                    provider,
                    TITAN,
                    0,
                    new LlmSpendStore.Price(USD, new BigDecimal("500000"), null, BigDecimal.ZERO, BigDecimal.ONE));
            spend.replaceBudget(team, new LlmSpendStore.Budget(0, USD, new BigDecimal(limit)));
        }

        void settled(String total) throws Exception {
            var totals = usage.spend().budget(team).totals();
            assertThat(totals.estimated()).isEqualByComparingTo(total);
            assertThat(totals.held()).isZero();
            assertThat(totals.uncertain()).isZero();
        }

        void routing(LlmRetryPolicy retries, LlmHealthPolicy health) throws Exception {
            var old = registry.fallbacks(team, model);
            registry.replaceFallbacks(
                    team,
                    model,
                    new LlmRegistry.Fallbacks(
                            old.version(), old.targets(), LlmRegistry.RoutingStrategy.FAILOVER, 1, retries, health));
        }
    }

    @FunctionalInterface
    interface Scenario {
        void verify(Client client) throws Exception;
    }

    @Test
    void singleTitanAndAnOrdinaryOpenAiFallbackKeepTheirExistingWireFormats() throws Exception {
        fixture(TITAN, true, client -> {
            var single = client.embed(BATCH.replace("[\"one\",\"two\",\"one\"]", "\"one\""));
            assertThat(client.calls)
                    .extracting(Call::path)
                    .containsExactly("/fixture/model/amazon.titan-embed-text-v2%3A0/invoke");
            assertThat(single.statusCode()).as(single.body()).isEqualTo(200);
            var fallback = client.embed(BATCH.replace("256", "128"));
            assertThat(client.calls.getLast().path).isEqualTo("/v1/embeddings");
            assertThat(fallback.statusCode()).as(fallback.body()).isEqualTo(200);
        });
    }

    @Test
    void translatesChatSchemaBeforeCallingConverseAndPreservesFallbackRequest() throws Exception {
        fixture(NOVA, true, client -> {
            var good = client.chat(CHAT);
            assertThat(good.statusCode()).as(good.body()).isEqualTo(200);
            assertThat(JSON.readTree(good.body())
                            .at("/choices/0/message/content")
                            .textValue())
                    .isEqualTo("{\"name\":\"Ada\"}");
            assertThat(client.calls).hasSize(1);
            var call = client.calls.getFirst();
            signed(call, "/fixture/model/amazon.nova-pro-v1%3A0/converse");
            var definition = call.body.at("/outputConfig/textFormat/structure/jsonSchema");
            assertThat(JSON.readTree(definition.get("schema").textValue()))
                    .isEqualTo(JSON.readTree(CHAT).at("/response_format/json_schema/schema"));
            assertThat(call.body.has("response_format")).isFalse();
            assertThat(client.attempts(good))
                    .extracting(LlmUsageStore.Attempt::totalTokens)
                    .containsExactly(7L);
            var fallback = client.chat(CHAT.replace("Return a profile as JSON", "limited"));
            assertThat(fallback.statusCode()).as(fallback.body()).isEqualTo(200);
            assertThat(client.calls)
                    .extracting(Call::path)
                    .containsExactly(call.path, call.path, "/v1/chat/completions");
            var last = client.calls.getLast();
            assertThat(last.body.path("response_format"))
                    .isEqualTo(JSON.readTree(CHAT).path("response_format"));
            assertThat(last.body.has("outputConfig")).isFalse();
            assertThat(last.authorization).isEqualTo("Bearer fallback-key");
            assertThat(last.session).isNull();
            assertThat(client.attempts(fallback))
                    .extracting(LlmUsageStore.Attempt::ordinal)
                    .containsExactly(1, 2);
        });
    }

    @Test
    void translatesBufferedClaudeToInvokeAndStreamingClaudeToConverseWithoutChangingOriginalSchema() throws Exception {
        fixture(CLAUDE, true, client -> {
            var buffered = client.chat(CHAT);
            assertThat(buffered.statusCode()).as(buffered.body()).isEqualTo(200);
            var call = client.calls.getFirst();
            signed(call, "/fixture/model/anthropic.claude-sonnet-4-5-20250929-v1%3A0/invoke");
            assertThat(call.body.at("/output_config/format/type").textValue()).isEqualTo("json_schema");
            var schema = call.body.at("/output_config/format/schema");
            assertThat(schema.path("additionalProperties")).isEqualTo(JSON.readTree("false"));
            assertThat(schema.path("required")).isEqualTo(JSON.readTree("[\"name\"]"));
            assertThat(call.body.propertyNames()).doesNotContain("outputConfig", "model", "response_format", "tools");
            assertThat(JSON.readTree(buffered.body())
                            .at("/choices/0/message/content")
                            .textValue())
                    .isEqualTo("{\"name\":\"Ada\"}");
            assertThat(client.attempts(buffered))
                    .extracting(LlmUsageStore.Attempt::totalTokens)
                    .containsExactly(7L);
            var request = (ObjectNode) JSON.readTree(CHAT);
            request.put("stream", true);
            var streamed = client.chat(request.toString());
            assertThat(streamed.statusCode()).as(streamed.body()).isEqualTo(200);
            assertThat(streamed.body()).contains("Ada", "data: [DONE]");
            client.assertSettledStream(streamed);
            var stream = client.calls.getLast();
            signed(stream, "/fixture/model/anthropic.claude-sonnet-4-5-20250929-v1%3A0/converse-stream");
            assertThat(JSON.readTree(stream.body
                            .at("/outputConfig/textFormat/structure/jsonSchema/schema")
                            .textValue()))
                    .isEqualTo(schema);
            var fallback = client.chat(CHAT.replace("Return a profile as JSON", "limited"));
            assertThat(fallback.statusCode()).as(fallback.body()).isEqualTo(200);
            assertThat(client.calls.getLast().body.get("response_format")).isEqualTo(request.get("response_format"));
            assertThat(client.calls).hasSize(4);
        });
    }

    @Test
    void rejectsErrorsAlongsideNominalSuccessInBothNativeBedrockFormats() throws Exception {
        for (String model : List.of(NOVA, CLAUDE)) {
            fixture(model, true, client -> {
                var rejected = client.chat(CHAT.replace("Return a profile as JSON", "broken"));
                assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(502);
                assertThat(rejected.body()).doesNotContain("private provider error", "Ada", "test-session-token");
                assertThat(client.calls).hasSize(1);
                var aggregate = client.usage.aggregate(client.team, null, client.model);
                assertThat(aggregate.upstreamErrors()).isOne();
                assertThat(aggregate.succeeded()).isZero();
                assertThat(aggregate.pending()).isZero();
            });
        }
    }

    @Test
    void streamsConverseSchemaAsBinaryEventsConvertedToChatSse() throws Exception {
        fixture(NOVA, true, client -> {
            var request = (ObjectNode) JSON.readTree(CHAT);
            request.put("stream", true).putObject("stream_options").put("include_usage", true);
            var result = client.chat(request.toString());
            assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
            assertThat(client.calls).hasSize(1);
            var call = client.calls.getFirst();
            signed(call, "/fixture/model/amazon.nova-pro-v1%3A0/converse-stream");
            assertThat(call.body
                            .at("/outputConfig/textFormat/structure/jsonSchema/name")
                            .textValue())
                    .isEqualTo("profile");
            assertThat(result.body())
                    .contains("data: [DONE]", "Ada", "\"total_tokens\":7")
                    .doesNotContain("x-amz", "test-session-token");
            client.assertSettledStream(result);
        });
    }

    @Test
    void signsMetersAndOrdersEveryTitanInvocationIncludingDuplicateInputs() throws Exception {
        fixture(TITAN, false, client -> {
            client.budget("10");
            var result = client.embed(BATCH);
            assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
            assertThat(client.calls)
                    .extracting(c -> c.body.path("inputText").textValue())
                    .containsExactly("one", "two", "one");
            for (var call : client.calls) {
                signed(call, "/fixture/model/amazon.titan-embed-text-v2%3A0/invoke");
                assertThat(call.body.propertyNames()).containsExactlyInAnyOrder("inputText", "dimensions");
                assertThat(call.body.path("dimensions").intValue()).isEqualTo(256);
            }
            var response = JSON.readTree(result.body());
            assertThat(response.path("model").textValue()).isEqualTo("alias");
            assertThat(response.path("data").size()).isEqualTo(3);
            for (int i = 0; i < 3; i++) {
                var entry = response.path("data").get(i);
                assertThat(entry.path("index").intValue()).isEqualTo(i);
                byte[] decoded =
                        Base64.getDecoder().decode(entry.path("embedding").textValue());
                assertThat(decoded).hasSize(1024);
                assertThat(ByteBuffer.wrap(decoded)
                                .order(ByteOrder.LITTLE_ENDIAN)
                                .getFloat())
                        .isEqualTo(i == 1 ? 0.5f : 0.25f);
            }
            assertThat(response.at("/usage/prompt_tokens").intValue()).isEqualTo(7);
            assertThat(response.at("/usage/total_tokens").intValue()).isEqualTo(7);
            var attempts = client.attempts(result);
            assertThat(attempts).extracting(LlmUsageStore.Attempt::ordinal).containsExactly(1, 2, 3);
            assertThat(attempts).extracting(LlmUsageStore.Attempt::totalTokens).containsExactly(2L, 3L, 2L);
            var aggregate = client.usage.aggregate(client.team, null, client.model);
            assertThat(aggregate.requests()).isOne();
            assertThat(aggregate.attempts()).isEqualTo(3);
            assertThat(aggregate.succeeded()).isEqualTo(3);
            assertThat(aggregate.total()).isEqualByComparingTo("7");
            client.settled("3.5");
        });
    }

    @Test
    void usesOneHoldPerInputAndKeepsTheSettledPrefixOnBudgetDenial() throws Exception {
        fixture(TITAN, false, client -> {
            client.budget("1.1");
            var result = client.embed(BATCH);
            assertThat(result.statusCode()).as(result.body()).isEqualTo(429);
            assertThat(result.body()).contains("budget_exceeded").doesNotContain("embedding");
            assertThat(client.calls).hasSize(1);
            assertThat(client.attempts(result))
                    .extracting(LlmUsageStore.Attempt::totalTokens)
                    .containsExactly(2L);
            client.settled("1.0");
        });
    }

    @Test
    void g1ReturnsOrderedFloatVectorsWithoutExplicitDimensions() throws Exception {
        fixture("amazon.titan-embed-text-v1", false, client -> {
            var result = client.embed(
                    """
                    {"model":"alias","input":["two","one"]}
                    """);
            assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
            var response = JSON.readTree(result.body());
            assertThat(response.at("/data/0/embedding").size()).isEqualTo(1536);
            assertThat(response.at("/data/0/embedding/0").doubleValue()).isEqualTo(0.5);
            assertThat(response.at("/data/1/embedding/0").doubleValue()).isEqualTo(0.25);
            assertThat(response.at("/usage/total_tokens").longValue()).isEqualTo(5);
            assertThat(client.calls).hasSize(2).allSatisfy(call -> {
                signed(call, "/fixture/model/amazon.titan-embed-text-v1/invoke");
                assertThat(call.body.propertyNames()).containsExactly("inputText");
            });
        });
    }

    @Test
    void aStalledSecondResponseTimesOutWithoutReplayingTheSettledPrefix() throws Exception {
        fixture(TITAN, true, client -> {
            var release = new CountDownLatch(1);
            client.onReply.set(() -> client.onReply.set(() -> {
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException stopping) {
                    Thread.currentThread().interrupt();
                }
            }));
            try {
                var response = client.embed(BATCH);
                assertThat(response.statusCode()).isEqualTo(504);
                assertThat(response.body())
                        .contains("upstream_timeout")
                        .doesNotContain("embedding", "test-session-token");
                assertThat(client.calls).hasSize(2);
                assertThat(client.attempts(response))
                        .extracting(LlmUsageStore.Attempt::outcome)
                        .containsExactly("SUCCESS", "TIMEOUT");
            } finally {
                release.countDown();
            }
        });
    }

    @Test
    void aggregateLimitStopsBeforeAnotherBillableInvocation() throws Exception {
        fixture(TITAN, true, 1800, client -> {
            var result = client.embed(BATCH);
            assertThat(result.statusCode()).as(result.body()).isEqualTo(502);
            assertThat(result.body()).doesNotContain("embedding", "test-session-token");
            assertThat(client.calls).hasSize(2);
            assertThat(client.attempts(result))
                    .extracting(LlmUsageStore.Attempt::totalTokens)
                    .containsExactly(2L, 3L);
        });
    }

    @Test
    void invalidSecondVectorDoesNotPublishTheFirstOrDispatchAThird() throws Exception {
        fixture(TITAN, true, client -> {
            var result = client.embed(BATCH.replace("two", "bad"));
            assertThat(result.statusCode()).as(result.body()).isEqualTo(502);
            assertThat(result.body()).doesNotContain("embedding", "test-session-token");
            assertThat(client.calls)
                    .extracting(c -> c.body.path("inputText").textValue())
                    .containsExactly("one", "bad");
            assertThat(client.attempts(result))
                    .extracting(LlmUsageStore.Attempt::ordinal)
                    .containsExactly(1, 2);
            var aggregate = client.usage.aggregate(client.team, null, client.model);
            assertThat(aggregate.pending()).isZero();
            assertThat(aggregate.succeeded()).isOne();
            assertThat(aggregate.upstreamErrors()).isOne();
        });
    }

    @Test
    void remainingAttemptBudgetGatesAWholeBatchRetry() throws Exception {
        for (boolean fallback : List.of(false, true)) {
            fixture(TITAN, fallback, client -> {
                client.routing(new LlmRetryPolicy(1, 1, 0, Set.of(429), 0), null);
                String nine =
                        BATCH.replace("[\"one\",\"two\",\"one\"]", "[\"limited\"," + "\"two\",".repeat(7) + "\"one\"]");
                var result = client.embed(nine);
                assertThat(result.statusCode()).as(result.body()).isEqualTo(fallback ? 200 : 429);
                assertThat(client.calls).hasSize(fallback ? 2 : 1);
                if (fallback) {
                    var last = client.calls.getLast();
                    assertThat(last.path).isEqualTo("/v1/embeddings");
                    assertThat(last.body.path("input"))
                            .isEqualTo(JSON.readTree(nine).get("input"));
                }
            });
        }
    }

    @Test
    void anOversizedSameTargetRetryCannotEnableDisabledFallbacks() throws Exception {
        fixture(TITAN, true, client -> {
            client.routing(new LlmRetryPolicy(0, 1, 0, Set.of(429), 0), null);
            String nine =
                    BATCH.replace("[\"one\",\"two\",\"one\"]", "[\"limited\"," + "\"two\",".repeat(7) + "\"one\"]");
            var result = client.embed(nine);
            assertThat(result.statusCode()).as(result.body()).isEqualTo(429);
            assertThat(client.calls).hasSize(1);
            signed(client.calls.getFirst(), "/fixture/model/amazon.titan-embed-text-v2%3A0/invoke");
        });
    }

    @Test
    void aThrottledPrimaryLeavesOnlyEightPhysicalAttemptsForTheSignedFallback() throws Exception {
        for (boolean extra : List.of(false, true)) {
            fixture(TITAN, false, client -> {
                var registry = client.registry;
                var team = client.team;
                String origin = registry.provider(team, client.provider)
                        .orElseThrow()
                        .baseUrl()
                        .replace("/fixture", "");
                var primary =
                        new LlmRegistry.Provider(id(), team, "first", origin + "/limited", "openai", true, true, 0);
                registry.createProvider(primary, "primary-key");
                var alias = registry.model(team, client.model).orElseThrow();
                registry.updateModel(new LlmRegistry.Model(
                        alias.id(),
                        team,
                        "alias",
                        primary.id(),
                        "first-model",
                        true,
                        alias.version(),
                        LlmRegistry.Capability.EMBEDDINGS));
                var targets = new java.util.ArrayList<LlmRegistry.Target>();
                targets.add(new LlmRegistry.Target(client.provider, TITAN));
                if (extra) {
                    var other = new LlmRegistry.Provider(id(), team, "other", origin + "/v1", "openai", true, true, 0);
                    registry.createProvider(other, "extra-key");
                    targets.add(new LlmRegistry.Target(other.id(), "other-model"));
                }
                registry.replaceFallbacks(team, alias.id(), new LlmRegistry.Fallbacks(alias.version() + 1, targets));
                var nine = client.embed(
                        BATCH.replace("[\"one\",\"two\",\"one\"]", "[" + "\"two\",".repeat(8) + "\"one\"]"));
                assertThat(nine.statusCode()).isEqualTo(extra ? 200 : 429);
                assertThat(client.calls).hasSize(extra ? 2 : 1);
                assertThat(client.calls.getFirst().authorization).isEqualTo("Bearer primary-key");
                if (extra) assertThat(client.calls.getLast().authorization).isEqualTo("Bearer extra-key");
                var eight = client.embed(
                        BATCH.replace("[\"one\",\"two\",\"one\"]", "[" + "\"two\",".repeat(7) + "\"one\"]"));
                assertThat(eight.statusCode()).isEqualTo(200);
                assertThat(client.attempts(eight))
                        .extracting(LlmUsageStore.Attempt::ordinal)
                        .containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9);
                assertThat(JSON.readTree(eight.body()).at("/usage/total_tokens").intValue())
                        .isEqualTo(23);
                signed(client.calls.getLast(), "/fixture/model/amazon.titan-embed-text-v2%3A0/invoke");
            });
        }
    }

    @Test
    void observesHealthChangesBetweenRequestsWithoutSwitchingVectorSpaces() throws Exception {
        fixture(TITAN, true, client -> {
            client.routing(LlmRetryPolicy.DEFAULT, new LlmHealthPolicy(1, 60_000));
            var target = client.registry
                    .candidates(client.tokenId, client.team, "alias")
                    .getFirst()
                    .health()
                    .target();
            var health = client.registry.healthStore();
            var concurrent = health.acquire(target, 5000);
            client.onReply.set(() -> {
                try {
                    health.observe(concurrent, LlmHealthStore.Outcome.FAILURE);
                } catch (java.sql.SQLException e) {
                    throw new AssertionError(e);
                }
            });
            var result = client.embed(BATCH);
            assertThat(result.statusCode()).as(result.body()).isEqualTo(503);
            assertThat(client.calls).hasSize(1);
            assertThat(client.attempts(result))
                    .extracting(LlmUsageStore.Attempt::totalTokens)
                    .containsExactly(2L);
            assertThat(client.registry
                            .targetHealth(client.team, "alias", target.modelVersion())
                            .getFirst()
                            .phase())
                    .isEqualTo(LlmHealthStore.Phase.COOLDOWN);
        });
    }

    @Test
    void eachContinuationReportsToTheSameHealthTarget() throws Exception {
        fixture(TITAN, true, client -> {
            client.routing(LlmRetryPolicy.DEFAULT, new LlmHealthPolicy(1, 60_000));
            var target = client.registry
                    .candidates(client.tokenId, client.team, "alias")
                    .getFirst()
                    .health()
                    .target();
            var result = client.embed(BATCH.replace("two", "limited"));
            assertThat(result.statusCode()).as(result.body()).isEqualTo(429);
            assertThat(client.calls).hasSize(2);
            assertThat(client.registry
                            .targetHealth(client.team, "alias", target.modelVersion())
                            .getFirst()
                            .phase())
                    .isEqualTo(LlmHealthStore.Phase.COOLDOWN);
        });
    }

    @Test
    void permitsOneWholeBatchFallbackOnlyBeforeTheFirstSuccess() throws Exception {
        fixture(TITAN, true, client -> {
            String request = BATCH.replaceFirst("one", "limited");
            var result = client.embed(request);
            assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
            assertThat(client.calls).hasSize(2);
            assertThat(client.calls.getFirst().body.path("inputText").textValue())
                    .isEqualTo("limited");
            var last = client.calls.getLast();
            assertThat(last.path).isEqualTo("/v1/embeddings");
            assertThat(last.authorization).isEqualTo("Bearer fallback-key");
            assertThat(last.body.path("input")).isEqualTo(JSON.readTree(request).get("input"));
            assertThat(client.attempts(result))
                    .extracting(LlmUsageStore.Attempt::ordinal)
                    .containsExactly(1, 2);
            assertThat(JSON.readTree(result.body()).at("/usage/total_tokens").intValue())
                    .isEqualTo(9);
        });
    }

    @Test
    void rechecksRegistrationAfterEverySettledItem() throws Exception {
        fixture(TITAN, true, client -> {
            client.rotateOnNextReply.run();
            var result = client.embed(BATCH);
            assertThat(result.statusCode()).as(result.body()).isEqualTo(403);
            assertThat(result.body()).doesNotContain("test-session-token", "rotated-session-token");
            assertThat(client.calls).hasSize(1);
            assertThat(client.calls.getFirst().session).isEqualTo("test-session-token");
            assertThat(client.attempts(result))
                    .extracting(LlmUsageStore.Attempt::totalTokens)
                    .containsExactly(2L);
            var fresh = client.embed(BATCH.replace("[\"one\",\"two\",\"one\"]", "\"one\""));
            assertThat(fresh.statusCode()).as(fresh.body()).isEqualTo(200);
            assertThat(client.calls.getLast().session).isEqualTo("rotated-session-token");
        });
    }

    @Test
    void stopsAfterASettledPrefixWithoutReplayingToAnotherProvider() throws Exception {
        fixture(TITAN, true, client -> {
            var result = client.embed(BATCH.replace("two", "limited"));
            assertThat(result.statusCode()).as(result.body()).isEqualTo(429);
            assertThat(result.body()).doesNotContain("private provider error", "embedding", "test-session-token");
            assertThat(client.calls)
                    .extracting(c -> c.body.path("inputText").textValue())
                    .containsExactly("one", "limited");
            assertThat(client.attempts(result))
                    .extracting(LlmUsageStore.Attempt::ordinal)
                    .containsExactly(1, 2);
            var aggregate = client.usage.aggregate(client.team, null, client.model);
            assertThat(aggregate.pending()).isZero();
            assertThat(aggregate.upstreamErrors()).isOne();
            assertThat(aggregate.total()).isEqualByComparingTo("2");
        });
    }

    @Test
    void checksQuotaBetweenItemsAndRejectsOversizedBatchesBeforeAdmission() throws Exception {
        fixture(TITAN, false, client -> {
            for (String invalid : List.of(
                    BATCH.replace("two", "x".repeat(50001)),
                    BATCH.replace("[\"one\",\"two\",\"one\"]", "[\"one\"," + "\"two\",".repeat(8) + "\"three\"]"),
                    BATCH.replace("256", "128"),
                    BATCH.replace("\"two\"", "12"))) {
                assertThat(client.embed(invalid).statusCode()).isEqualTo(400);
            }
            assertThat(client.calls).isEmpty();
            assertThat(client.usage.aggregate(client.team, null, client.model).attempts())
                    .isZero();
            client.quotas.replace(
                    client.team,
                    LlmQuotaStore.Scope.MODEL,
                    client.model,
                    0,
                    new LlmQuotaStore.Limits(null, 1L, null, 1L));
            var result = client.embed(BATCH);
            assertThat(result.statusCode()).as(result.body()).isEqualTo(429);
            assertThat(client.calls).hasSize(1);
            assertThat(client.attempts(result))
                    .extracting(LlmUsageStore.Attempt::totalTokens)
                    .containsExactly(2L);
        });
    }

    static void signed(Call call, String path) {
        assertThat(call.path).isEqualTo(path);
        assertThat(call.authorization)
                .startsWith("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/")
                .contains("/us-east-1/bedrock/aws4_request");
        assertThat(call.session).isEqualTo("test-session-token");
    }

    private static void fixture(String providerModel, boolean fallback, Scenario scenario) throws Exception {
        fixture(providerModel, fallback, 65536, scenario);
    }

    private static void fixture(String providerModel, boolean fallback, int responseLimit, Scenario scenario)
            throws Exception {
        var capability = providerModel.startsWith("amazon.titan-")
                ? LlmRegistry.Capability.EMBEDDINGS
                : LlmRegistry.Capability.CHAT;
        fixture(providerModel, capability, fallback, responseLimit, scenario);
    }

    static void fixture(
            String providerModel,
            LlmRegistry.Capability capability,
            boolean fallback,
            int responseLimit,
            Scenario scenario)
            throws Exception {
        var calls = new CopyOnWriteArrayList<Call>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var onReply = new AtomicReference<Runnable>();
        var nextReply = new AtomicReference<byte[]>();
        upstream.createContext(
                "/", exchange -> respond(exchange, calls, onReply.getAndSet(null), nextReply.getAndSet(null)));
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var timeout = Duration.ofSeconds(5);
        upstream.start();
        try (var db = new HikariDataSource(config);
                var http = new ApacheLlmTransport(2, timeout)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("wire-owner", null, null, "hash", false, List.of());
            String team =
                    identities.createTeam("wire", "", owner.id(), List.of()).id();
            var secret = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, secret);
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            var provider = new LlmRegistry.Provider(id(), team, "cloud", origin + "/fixture", "bedrock", true, true, 0);
            registry.createProvider(provider, AWS);
            var model = new LlmRegistry.Model(id(), team, "alias", provider.id(), providerModel, true, 0, capability);
            registry.createModel(model);
            if (fallback) {
                var secondary =
                        new LlmRegistry.Provider(id(), team, "fallback", origin + "/v1", "openai", true, true, 0);
                registry.createProvider(secondary, "fallback-key");
                registry.replaceFallbacks(
                        team,
                        model.id(),
                        new LlmRegistry.Fallbacks(
                                0, List.of(new LlmRegistry.Target(secondary.id(), "fallback-model"))));
            }
            var jwt = new LocalJwtService(Optional.of("bedrock-wire-only-for-unit-tests-32"));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    id(), owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(token, Set.of(model.id()));
            var usage = new JdbcLlmUsageStore(db);
            var router = new Router();
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            try (var adapter = new OpenAiChatAdapter(
                            http, timeout, 65536, responseLimit, PlatformRuntimeMetrics.disabled(), usage);
                    var gateway = new NettyHttp1TestServer(router)) {
                new OpenAiApi(new LlmCallerAccess(auth, registry, targets), adapter, 65536).register(router);
                scenario.verify(new Client(
                        gateway,
                        jwt.issueApiToken(token),
                        team,
                        model.id(),
                        usage,
                        new JdbcLlmQuotaStore(db),
                        calls,
                        () -> onReply.set(() -> {
                            try {
                                registry.updateProvider(
                                        registry.provider(team, provider.id()).orElseThrow(),
                                        true,
                                        AWS.replace("test-session-token", "rotated-session-token"));
                            } catch (java.sql.SQLException failure) {
                                throw new AssertionError(failure);
                            }
                        }),
                        registry,
                        provider.id(),
                        token.jti(),
                        onReply,
                        nextReply));
            }
        } finally {
            upstream.stop(0);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static void respond(HttpExchange exchange, List<Call> calls, Runnable onReply, byte[] replyOverride)
            throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getRawPath();
            var headers = exchange.getRequestHeaders();
            var sent = JSON.readTree(exchange.getRequestBody().readAllBytes());
            calls.add(
                    new Call(path, headers.getFirst("Authorization"), headers.getFirst("x-amz-security-token"), sent));
            if (replyOverride != null) {
                if (onReply != null) onReply.run();
                boolean stream = path.endsWith("-stream");
                exchange.getResponseHeaders()
                        .set("Content-Type", stream ? BedrockEventStream.CONTENT_TYPE : "application/json");
                exchange.sendResponseHeaders(200, replyOverride.length);
                var body = exchange.getResponseBody();
                if (stream && replyOverride.length > 21) {
                    // Write the prelude and the start of the header list separately.
                    body.write(replyOverride, 0, 5);
                    body.flush();
                    body.write(replyOverride, 5, 16);
                    body.flush();
                    body.write(replyOverride, 21, replyOverride.length - 21);
                } else body.write(replyOverride);
                return;
            }
            int status = 200;
            ObjectNode result = JSON.createObjectNode();
            var text = sent.path("inputText").stringValue("");
            if (path.startsWith("/limited/")
                    || path.startsWith("/fixture/")
                            && ("limited".equals(text)
                                    || "limited"
                                            .equals(sent.at("/messages/0/content/0/text")
                                                    .stringValue("")))) {
                status = 429;
                result.putObject("error").put("message", "private provider error");
            } else if (path.endsWith("/invoke") && path.contains("anthropic.claude-")) {
                result.put("type", "message")
                        .put("id", "msg_1")
                        .put("role", "assistant")
                        .put("model", CLAUDE)
                        .put("stop_reason", "end_turn")
                        .putArray("content")
                        .addObject()
                        .put("type", "text")
                        .put("text", "{\"name\":\"Ada\"}");
                result.putObject("usage").put("input_tokens", 5).put("output_tokens", 2);
            } else if (path.endsWith("/invoke")) {
                boolean second = "two".equals(text);
                result.put("inputTextTokenCount", second ? 3 : 2);
                var vector = result.putArray("embedding");
                int size = "bad".equals(text)
                        ? 255
                        : sent.path("dimensions").asInt(path.contains("text-v1/") ? 1536 : 1024);
                for (int i = 0; i < size; i++) vector.add(second ? 0.5 : 0.25);
            } else if (path.endsWith("/converse-stream")) {
                byte[] stream = streamedProfile();
                exchange.getResponseHeaders().set("Content-Type", BedrockEventStream.CONTENT_TYPE);
                exchange.sendResponseHeaders(status, stream.length);
                exchange.getResponseBody().write(stream);
                return;
            } else if (path.endsWith("/converse")) {
                result.put("stopReason", "end_turn")
                        .putObject("output")
                        .putObject("message")
                        .put("role", "assistant")
                        .putArray("content")
                        .addObject()
                        .put("text", "{\"name\":\"Ada\"}");
                result.putObject("usage")
                        .put("inputTokens", 5)
                        .put("outputTokens", 2)
                        .put("totalTokens", 7);
            } else if (path.endsWith("/chat/completions")) {
                result.put("id", "chat-1")
                        .put("created", 1)
                        .put("model", "provider")
                        .put("object", "chat.completion")
                        .putArray("choices")
                        .addObject()
                        .put("index", 0)
                        .put("finish_reason", "stop")
                        .putObject("message")
                        .put("role", "assistant")
                        .put("content", "{\"name\":\"Fallback\"}");
                result.putObject("usage")
                        .put("prompt_tokens", 5)
                        .put("completion_tokens", 2)
                        .put("total_tokens", 7);
            } else if (path.endsWith("/embeddings")) {
                var data = result.put("model", "fallback-model")
                        .put("object", "list")
                        .putArray("data");
                for (int i = 0; i < sent.path("input").size(); i++)
                    data.addObject()
                            .put("object", "embedding")
                            .put("index", i)
                            .put(
                                    "embedding",
                                    Base64.getEncoder()
                                            .encodeToString(
                                                    new byte
                                                            [sent.path("dimensions")
                                                                            .intValue()
                                                                    * 4]));
                result.putObject("usage").put("prompt_tokens", 9).put("total_tokens", 9);
            } else status = 500;
            if ("broken".equals(sent.at("/messages/0/content/0/text").stringValue("")))
                result.putObject("error").put("message", "private provider error");
            if (onReply != null) onReply.run();
            var reply = JSON.writeValueAsBytes(result);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, reply.length);
            exchange.getResponseBody().write(reply);
        }
    }

    private static byte[] streamedProfile() throws IOException {
        var stream = new ByteArrayOutputStream();
        try {
            stream.writeBytes(BedrockLlmTest.event("messageStart", "{\"role\":\"assistant\"}"));
            stream.writeBytes(BedrockLlmTest.event("contentBlockStart", "{\"contentBlockIndex\":0,\"start\":{}}"));
            stream.writeBytes(BedrockLlmTest.event(
                    "contentBlockDelta",
                    "{\"contentBlockIndex\":0,\"delta\":{\"text\":\"{\\\"name\\\":\\\"Ada\\\"}\"}}"));
            stream.writeBytes(BedrockLlmTest.event("contentBlockStop", "{\"contentBlockIndex\":0}"));
            stream.writeBytes(BedrockLlmTest.event("messageStop", "{\"stopReason\":\"end_turn\"}"));
            stream.writeBytes(BedrockLlmTest.event(
                    "metadata", "{\"usage\":{\"inputTokens\":5,\"outputTokens\":2,\"totalTokens\":7}}"));
        } catch (Exception failure) {
            throw new IOException(failure);
        }
        return stream.toByteArray();
    }
}
