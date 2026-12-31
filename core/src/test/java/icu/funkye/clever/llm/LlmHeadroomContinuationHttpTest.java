package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LlmOidcCallers;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmProviderAccountStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static icu.funkye.clever.llm.LlmHeadroomTranscript.RETRIEVE;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LlmHeadroomContinuationHttpTest {
    private static final String HASH = "d124ed96c0a9";
    private static final String TURN = "9f5db45e547b4f93a159320d6d30fd6c";
    private static final String EXCERPT = "only the retrieved context";
    private static final String PROVIDER_REASONING = "provider reasoning token";
    private static final String APPLICATION_TOOL = "existing_tool";
    private static final String HISTORY = "A long original input to be compressed. ".repeat(25);
    private static final String SIDECAR = "headroom-fixture-credential";
    private static final String PROVIDER = "provider-fixture-credential";
    private static final String SECONDARY = "secondary-fixture-credential";
    private static final String PRIVATE_THROTTLE_DETAIL = "fixture-only provider error detail";
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final String AFFINITY = "X-Clever-Headroom-Affinity";

    @Test
    @Timeout(35)
    void cachesOnlyFullyRetrievedChatAndRechecksTheCaller() throws Exception {
        try (var mock = new Mock(Surface.CHAT, Outcome.TOTALS);
                var gateway = new Gateway(mock.enableCache(), true, false)) {
            var request = (ObjectNode) JSON.readTree(Surface.CHAT.request());
            request.remove("tools");
            var path = Surface.CHAT.path;
            var first = gateway.server.post(path, gateway.bearer, request.toString());
            assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
            var again = gateway.server.post(path, gateway.bearer, request.toString());
            assertThat(again.statusCode()).as(again.body()).isEqualTo(200);
            assertThat(again.headers().firstValue("x-clever-cache")).contains("hit");
            assertThat(again.body()).contains("final answer").doesNotContain(RETRIEVE, HASH, EXCERPT, TURN, SIDECAR);
            var body = JSON.readTree(again.body());
            assertThat(body.get("id")).isNotEqualTo(JSON.readTree(first.body()).get("id"));
            assertThat(body.path("usage")).isEqualTo(JSON.readTree(first.body()).path("usage"));
            assertThat(body.at("/usage/prompt_tokens").longValue()).isEqualTo(54);
            assertThat(body.at("/usage/completion_tokens").longValue()).isEqualTo(10);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.requests()).isOne();
            assertThat(total.attempts()).isEqualTo(2);
            assertThat(total.total()).isEqualByComparingTo("64");
            assertThat(new JdbcApiTokenStore(gateway.database)
                            .revoke(
                                    gateway.token.jti(),
                                    gateway.token.subject(),
                                    false,
                                    Instant.now().getEpochSecond()))
                    .isTrue();
            var denied = gateway.server.post(path, gateway.bearer, request.toString());
            assertThat(denied.statusCode()).isIn(401, 403);
            assertThat(denied.body()).doesNotContain("final answer");
            assertThat(mock.compression).hasSize(1);
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.relays).hasSize(2);
        }
    }

    @Test
    @Timeout(60)
    void estimatesMissingReceiptsAndSkippedCompressionsNeverBecomeRetrievalHits() throws Exception {
        for (var outcome : List.of(
                Outcome.NO_INITIAL_USAGE,
                Outcome.NO_FINAL_USAGE,
                Outcome.ESTIMATE_FIRST,
                Outcome.ESTIMATE_LAST,
                Outcome.COMPRESSION_SKIPPED,
                Outcome.NO_MARKERS,
                Outcome.INVALID_TURN_ID)) {
            try (var mock = new Mock(Surface.CHAT, outcome);
                    var gateway = new Gateway(mock.enableCache(), true, false)) {
                var request = (ObjectNode) JSON.readTree(Surface.CHAT.request());
                request.remove("tools");
                var first = gateway.server.post(Surface.CHAT.path, gateway.bearer, request.toString());
                assertThat(first.statusCode())
                        .as("%s %s", outcome, first.body())
                        .isEqualTo(200);
                if (outcome == Outcome.ESTIMATE_FIRST || outcome == Outcome.ESTIMATE_LAST)
                    assertThat(first.headers().firstValue("x-clever-usage-estimated"))
                            .contains("true");
                int attempts = mock.sent.size();
                var next = gateway.server.post(Surface.CHAT.path, gateway.bearer, request.toString());
                assertThat(next.statusCode()).as("%s %s", outcome, next.body()).isEqualTo(200);
                assertThat(mock.compression).as(outcome.name()).hasSize(2);
                assertThat(mock.sent).hasSizeGreaterThan(attempts);
            }
        }
    }

    @Test
    @Timeout(45)
    void checksEveryIntermediateGuardAndNeverReusesAPurgedTurn() throws Exception {
        for (String literal : List.of("brief", EXCERPT, "final answer", "absent string")) {
            var rules = JSON.createObjectNode().put("mode", "monitor");
            rules.putArray("rules")
                    .addObject()
                    .put("direction", "both")
                    .put("action", "block")
                    .put("literal", literal);
            try (var mock = new Mock(Surface.CHAT, Outcome.TOTALS);
                    var gateway = new Gateway(mock.enableCache(), true, false, false, rules)) {
                var body = (ObjectNode) JSON.readTree(Surface.CHAT.request());
                body.remove("tools");
                var first = gateway.server.post(Surface.CHAT.path, gateway.bearer, body.toString());
                assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
                assertThat(mock.sent).hasSize(2);
                if (literal.equals("absent string")) {
                    var current = gateway.registry.chatPolicy(gateway.team, gateway.model.id());
                    gateway.registry.replaceChatPolicy(gateway.team, gateway.model.id(), current);
                }
                var second = gateway.server.post(Surface.CHAT.path, gateway.bearer, body.toString());
                assertThat(second.statusCode()).as(second.body()).isEqualTo(200);
                assertThat(mock.compression).as(literal).hasSize(2);
                assertThat(mock.sent).hasSize(3);
            }
        }
    }

    @Test
    @Timeout(40)
    void explicitBypassAndApplicationToolsCannotPopulateTheRetrievalCache() throws Exception {
        for (boolean tools : List.of(true, false)) {
            try (var mock = new Mock(Surface.CHAT, Outcome.TOTALS);
                    var gateway = new Gateway(mock.enableCache(), true, false)) {
                var body = (ObjectNode) JSON.readTree(Surface.CHAT.request());
                if (!tools) body.remove("tools");
                for (int i = 0; i < 3; i++) {
                    Map<String, List<String>> headers =
                            !tools && i == 0 ? Map.of("Cache-Control", List.of("no-store")) : Map.of();
                    var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, body.toString(), headers);
                    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
                    assertThat(answer.headers().firstValue("x-clever-cache").orElse(""))
                            .isNotEqualTo("hit");
                }
                // Only the first request includes retrieval. Later replies are single-round and cannot be cached.
                assertThat(mock.compression).hasSize(3);
                assertThat(mock.sent).hasSize(4);
                assertThat(mock.relays).hasSize(4);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(30)
    void malformedProviderCountsAreRejectedBeforeRelayOrAggregation(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.TOTALS);
                var gateway = new Gateway(mock, true, false)) {
            var valid = JSON.createObjectNode()
                    .put(surface == Surface.CHAT ? "prompt_tokens" : "input_tokens", 5)
                    .put(surface.outputTokens, 3);
            if (surface != Surface.MESSAGES) valid.put("total_tokens", 8);
            var invalid = new java.util.ArrayList<ObjectNode>();
            invalid.add(JSON.createObjectNode());
            for (String key : valid.propertyNames()) {
                var missing = valid.deepCopy();
                missing.remove(key);
                invalid.add(missing);
                invalid.add(valid.deepCopy().put(key, -1));
            }
            for (var counts : invalid) {
                mock.invalidUsage = counts;
                var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
                assertThat(answer.statusCode()).as(answer.body()).isEqualTo(502);
                assertThat(answer.body()).doesNotContain(RETRIEVE, HASH, PROVIDER, SIDECAR);
            }
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).hasSize(invalid.size());
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .reported())
                    .isZero();
        }
    }

    @Test
    @Timeout(25)
    void staleCompressionCannotRewriteAStoredContinuationAfterPolicyRemoval() throws Exception {
        try (var mock = new Mock(Surface.RESPONSES, Outcome.STATEFUL);
                var gateway = new Gateway(mock, true, false);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var request = (ObjectNode) JSON.readTree(Surface.RESPONSES.request());
            var first = gateway.server.post(Surface.RESPONSES.path, gateway.bearer, request.toString());
            assertThat(first.statusCode()).isEqualTo(200);
            request.set("previous_response_id", JSON.readTree(first.body()).get("id"));
            mock.holdCompression = true;
            var pending = workers.submit(
                    () -> gateway.server.post(Surface.RESPONSES.path, gateway.bearer, request.toString()));
            try {
                assertThat(mock.stalled.await(5, TimeUnit.SECONDS)).isTrue();
                gateway.registry.replaceChatPolicy(
                        gateway.team, gateway.model.id(), new LlmRegistry.ChatPolicy(1, null, 0));
            } finally {
                mock.release.countDown();
            }
            var stale = pending.get(8, TimeUnit.SECONDS);
            assertThat(stale.statusCode()).as(stale.body()).isEqualTo(409);
            assertThat(stale.body()).contains("chat_policy_changed").doesNotContain(PROVIDER, SIDECAR, "out-0");
            assertThat(mock.sent).hasSize(1);
            assertThat(mock.compression).hasSize(2);
            var fresh = gateway.server.post(Surface.RESPONSES.path, gateway.bearer, request.toString());
            assertThat(fresh.statusCode()).as(fresh.body()).isEqualTo(200);
            assertThat(mock.compression).hasSize(2);
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.sent.getLast().path("previous_response_id").textValue())
                    .isEqualTo("out-0");
            assertThat(mock.sent.getLast().at("/input/0/content").textValue()).isEqualTo(HISTORY);
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isEqualTo(2);
        }
    }

    @Test
    @Timeout(25)
    void revokedBridgeCallerCannotStartASecondProviderAttemptOrReuseTheSidecar() throws Exception {
        try (var mock = new Mock(Surface.RESPONSES, Surface.CHAT, Outcome.TOTALS, StandardDatabaseDialect.H2);
                var gateway = new Gateway(mock, true, false);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            mock.holdRelay = true;
            var pending = workers.submit(
                    () -> gateway.server.post(Surface.RESPONSES.path, gateway.bearer, Surface.RESPONSES.request()));
            try {
                assertThat(mock.stalled.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(new JdbcApiTokenStore(gateway.database)
                                .revoke(
                                        gateway.token.jti(),
                                        gateway.token.subject(),
                                        false,
                                        Instant.now().getEpochSecond()))
                        .isTrue();
            } finally {
                mock.release.countDown();
            }
            var stale = pending.get(8, TimeUnit.SECONDS);
            assertThat(stale.statusCode()).as(stale.body()).isEqualTo(401);
            assertThat(stale.body()).doesNotContain(RETRIEVE, HASH, EXCERPT, SIDECAR, PROVIDER);
            var denied = gateway.server.post(Surface.RESPONSES.path, gateway.bearer, Surface.RESPONSES.request());
            assertThat(denied.statusCode()).isEqualTo(401);
            assertThat(mock.sent).hasSize(1);
            assertThat(mock.compression).hasSize(1);
            assertThat(mock.relays).hasSize(1);
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isOne();
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Surface.class,
            names = {"CHAT", "RESPONSES"})
    @Timeout(40)
    void reportedComponentsRemainBillableAndVisibleWhenOnlyTheTotalIsMissing(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.DERIVE_TOTAL);
                var gateway = new Gateway(mock, true, false)) {
            var spend = gateway.usage.spend();
            var usd = LlmSpendStore.Currency.USD;
            spend.replacePricing(
                    gateway.providerId,
                    "actual-model",
                    0,
                    new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            spend.replaceBudget(gateway.team, new LlmSpendStore.Budget(0, usd, new BigDecimal("2")));
            var reply = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(reply.statusCode()).as("%s", reply.body()).isEqualTo(200);
            assertThat(reply.headers().allValues("X-Clever-Usage-Estimated")).isEmpty();
            assertThat(JSON.readTree(reply.body()).at("/usage/total_tokens").asLong(-1))
                    .isEqualTo(64);
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.relays).hasSize(2);
            assertThat(mock.relays.getFirst().at("/usage/total_tokens").asLong(-1))
                    .isEqualTo(20);
            assertThat(mock.relays.getLast().at("/usage/total_tokens").asLong(-1))
                    .isEqualTo(44);
            var row = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(row.attempts()).isEqualTo(2);
            assertThat(row.reported()).isEqualTo(2);
            assertThat(row.pending()).isZero();
            assertThat(row.estimates().attempts()).isZero();
            assertThat(row.total()).isEqualByComparingTo("64");
            assertThat(spend.totals(gateway.team, null, null, null))
                    .singleElement()
                    .satisfies(total -> {
                        assertThat(total.estimated()).isEqualByComparingTo("0.000064");
                        assertThat(total.uncertain()).isZero();
                        assertThat(total.held()).isZero();
                    });
        }
    }

    @Test
    @Timeout(25)
    void missingInputWithExplicitZeroCompletionAcceptsAnEmptyFinalChatMessage() throws Exception {
        try (var mock = new Mock(Surface.CHAT, Outcome.EMPTY_ZERO_LAST);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            var body = JSON.readTree(answer.body());
            assertThat(body.at("/choices/0/message/content").textValue()).isEmpty();
            assertThat(body.at("/usage/completion_tokens").asLong(-1)).isEqualTo(3);
            assertThat(answer.headers().firstValue("X-Clever-Usage-Estimated")).contains("true");
            assertThat(mock.relays).hasSize(2);
            var relay = mock.relays.getLast();
            assertThat(relay.path("usage").isNull()).isTrue();
            assertThat(relay.path("response").has("usage")).isFalse();
            var row = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(row.succeeded()).isEqualTo(2);
            assertThat(row.reported()).isOne();
            assertThat(row.estimates().attempts()).isOne();
            assertThat(row.estimates().input()).isPositive();
            assertThat(row.estimates().output()).isZero();
            assertThat(row.total().longValueExact())
                    .isEqualTo(body.at("/usage/total_tokens").asLong(-1));
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(40)
    void optedInEstimatesUseThePhysicalRoundAndPreserveReportedZeros(Surface surface) throws Exception {
        for (var outcome : List.of(
                Outcome.ESTIMATE_FIRST,
                Outcome.ESTIMATE_LAST,
                Outcome.ESTIMATE_PARTIAL_FIRST,
                Outcome.ESTIMATE_PARTIAL_LAST)) {
            try (var mock = new Mock(surface, outcome);
                    var gateway = new Gateway(mock, true, false)) {
                boolean first = outcome == Outcome.ESTIMATE_FIRST || outcome == Outcome.ESTIMATE_PARTIAL_FIRST;
                boolean explicitZero =
                        outcome == Outcome.ESTIMATE_PARTIAL_FIRST || outcome == Outcome.ESTIMATE_PARTIAL_LAST;
                var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
                assertThat(answer.statusCode())
                        .as("%s %s %s", surface, outcome, answer.body())
                        .isEqualTo(200);
                assertThat(answer.body())
                        .contains("final answer")
                        .doesNotContain(HASH, RETRIEVE, EXCERPT, "sidecar answer");
                assertThat(mock.sent).hasSize(2);
                assertThat(mock.sent.getLast().toString()).contains(EXCERPT).doesNotContain(HISTORY);
                assertThat(mock.relays).hasSize(2);
                assertThat(mock.relays.get(first ? 0 : 1).hasNonNull("usage")).isFalse();
                var row = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
                assertThat(row.attempts()).isEqualTo(2);
                assertThat(row.reported()).isOne();
                assertThat(row.pending()).isZero();
                assertThat(row.succeeded()).isEqualTo(2);
                assertThat(row.estimates().attempts()).isOne();
                assertThat(row.estimates().input()).isPositive();
                if (explicitZero) assertThat(row.estimates().output()).isZero();
                else assertThat(row.estimates().output()).isPositive();
                var body = JSON.readTree(answer.body());
                var actual = body.path("usage");
                String input = surface == Surface.CHAT ? "prompt_tokens" : "input_tokens";
                assertThat(actual.path(input).asLong(-1)).isEqualTo(row.input().longValueExact());
                assertThat(actual.path(surface.outputTokens).asLong(-1))
                        .isEqualTo(row.output().longValueExact());
                if (surface != Surface.MESSAGES)
                    assertThat(actual.path("total_tokens").asLong(-1))
                            .isEqualTo(row.total().longValueExact());
                assertThat(row.input().subtract(row.estimates().input())).isEqualByComparingTo(first ? "37" : "17");
                assertThat(row.output().subtract(row.estimates().output())).isEqualByComparingTo(first ? "7" : "3");
                assertThat(answer.headers().firstValue("X-Clever-Usage-Estimated"))
                        .contains("true");
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(30)
    void estimatingMissingCountsStillRejectsMalformedReportsBeforeRelay(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.ESTIMATE_FIRST);
                var gateway = new Gateway(mock, true, false)) {
            String input = surface == Surface.CHAT ? "prompt_tokens" : "input_tokens";
            for (var invalid : List.of(
                    JSON.createObjectNode().put(input, -1),
                    JSON.createObjectNode().putNull(input),
                    JSON.createObjectNode().put(surface.outputTokens, "0"),
                    JSON.createObjectNode().put(input, Long.MAX_VALUE).put(surface.outputTokens, 2))) {
                mock.invalidUsage = invalid;
                var reply = gateway.server.post(surface.path, gateway.bearer, surface.request());
                assertThat(reply.statusCode()).as(reply.body()).isEqualTo(502);
                assertThat(mock.relays).isEmpty();
            }
            assertThat(mock.sent).hasSize(4);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.estimates().attempts()).isZero();
            assertThat(total.succeeded()).isZero();
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Outcome.class,
            names = {"NO_INITIAL_USAGE", "NO_FINAL_USAGE"})
    @Timeout(20)
    void omitsIncompleteAggregatesAndSeparatesLocalEstimates(Outcome outcome) throws Exception {
        try (var mock = new Mock(Surface.CHAT, outcome);
                var gateway = new Gateway(mock, true, false)) {
            var reply = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
            assertThat(reply.body()).contains("final answer").doesNotContain(RETRIEVE, "sidecar answer");
            assertThat(JSON.readTree(reply.body()).has("usage")).isFalse();
            assertThat(mock.relays).hasSize(2);
            assertThat(mock.relays
                            .get(outcome == Outcome.NO_INITIAL_USAGE ? 0 : 1)
                            .hasNonNull("usage"))
                    .isFalse();
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.attempts()).isEqualTo(2);
            assertThat(total.reported()).isOne();
            assertThat(total.estimates().attempts()).isOne();
            assertThat(total.estimates().output()).isPositive();
            assertThat(total.output().subtract(total.estimates().output()))
                    .isEqualByComparingTo(outcome == Outcome.NO_INITIAL_USAGE ? "7" : "3");
        }
    }

    @Test
    @Timeout(20)
    void slowRelayConsumesGlobalTimeButDoesNotUseTheNextTargetAttemptBudget() throws Exception {
        try (var mock = new Mock(Surface.CHAT, Outcome.SLOW_RELAY);
                var gateway = new Gateway(mock, true, false)) {
            assertThat(gateway.phase()).isEqualTo(LlmHealthStore.Phase.HEALTHY);
            long started = System.nanoTime();
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.body()).contains("final answer").doesNotContain(RETRIEVE, HASH, EXCERPT);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThan(Duration.ofMillis(2000));
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.relays).hasSize(2);
            assertThat(gateway.phase()).isEqualTo(LlmHealthStore.Phase.HEALTHY);
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isEqualTo(2);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Outcome.class,
            names = {"SLOW_CONTINUATION_HEADERS", "SLOW_INITIAL_BODY"})
    @Timeout(20)
    void observesProviderTimeoutsSeparatelyFromSidecarFailures(Outcome outcome) throws Exception {
        verifyProviderTimeout(StandardDatabaseDialect.H2, outcome);
    }

    private static void verifyProviderTimeout(StandardDatabaseDialect dialect, Outcome outcome) throws Exception {
        boolean continuation = outcome == Outcome.SLOW_CONTINUATION_HEADERS;
        try (var mock = new Mock(Surface.CHAT, outcome, dialect);
                var gateway = new Gateway(mock, true, false)) {
            assertThat(gateway.phase()).isEqualTo(LlmHealthStore.Phase.HEALTHY);
            long started = System.nanoTime();
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(mock.stalled.getCount()).isZero();
            assertThat(mock.finished.getCount()).isOne();
            // Both failures should stop at the 2 s target timeout inside the 8 s request deadline.
            assertThat(Duration.ofNanos(System.nanoTime() - started))
                    .isBetween(Duration.ofSeconds(1), Duration.ofSeconds(6));
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(504);
            assertThat(JSON.readTree(answer.body()).at("/error/code").textValue())
                    .isEqualTo("upstream_timeout");
            assertThat(answer.body()).doesNotContain(RETRIEVE, HASH, EXCERPT, PROVIDER, SIDECAR, "unfinished provider");
            assertThat(mock.compression).hasSize(1);
            assertThat(mock.sent).hasSize(continuation ? 2 : 1);
            assertThat(mock.relays).hasSize(continuation ? 1 : 0);
            assertThat(gateway.phase()).isEqualTo(LlmHealthStore.Phase.COOLDOWN);
            var id = answer.headers().firstValue("x-clever-request-id").orElseThrow();
            var rows = gateway.usage.diagnostics(gateway.team, id);
            assertThat(rows).hasSize(mock.sent.size());
            assertThat(rows).extracting(LlmUsageStore.Attempt::providerId).containsOnly(gateway.providerId);
            if (continuation) {
                assertThat(rows.getFirst().outcome()).isEqualTo("SUCCESS");
                assertThat(rows.getFirst().totalTokens()).isEqualTo(20L);
            }
            assertThat(rows.getLast().outcome()).isEqualTo("TIMEOUT");
            assertThat(rows.getLast().totalTokens()).isNull();
            var totals = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(totals.requests()).isOne();
            assertThat(totals.pending()).isZero();
            assertThat(totals.reported()).isEqualTo(continuation ? 1L : 0L);
        }
    }

    @Test
    @Timeout(30)
    void routesEachTurnToOneOfTwoSidecarsWithoutTrustingOrForwardingClientAffinity() throws Exception {
        try (var provider = new Mock(Surface.CHAT, Outcome.AFFINITY);
                var first = new Mock(Surface.CHAT, Outcome.AFFINITY);
                var second = new Mock(Surface.CHAT, Outcome.AFFINITY);
                var pool = new TurnPool(provider, first, second);
                var gateway = new Gateway(provider, true, false)) {
            String forged = id();
            for (int attempt = 0; attempt < 2; attempt++) {
                var reply = gateway.server.post(
                        Surface.CHAT.path, gateway.bearer, Surface.CHAT.request(), Map.of(AFFINITY, List.of(forged)));
                assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
                assertThat(reply.headers().allValues(AFFINITY)).isEmpty();
                assertThat(reply.body()).contains("final answer").doesNotContain(RETRIEVE, HASH, forged);
            }
            assertThat(pool.owners).hasSize(2).doesNotContainKey(forged);
            for (var replica : List.of(first, second)) {
                assertThat(replica.compression).hasSize(1);
                assertThat(replica.relays).hasSize(2);
                var key = replica.affinity.getFirst();
                assertThat(UUID.fromString(key).version()).isEqualTo(4);
                assertThat(replica.affinity).containsExactly(key, key, key);
                assertThat(pool.owners.get(key)).isSameAs(replica);
                assertThat(replica.sidecarCredentials).containsOnly("Bearer " + SIDECAR);
            }
            assertThat(provider.affinity).hasSize(4).containsOnly("");
            assertThat(provider.providerCredentials).hasSize(4).containsOnly(PROVIDER);
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isEqualTo(4);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Surface.class,
            names = {"CHAT", "MESSAGES"})
    @Timeout(35)
    void bridgeEstimatesOnlyTheMissingPhysicalAttemptAndNeverLabelsItReported(Surface provider) throws Exception {
        var request = (ObjectNode) JSON.readTree(Surface.RESPONSES.request());
        request.put("max_output_tokens", 50);
        for (var outcome : List.of(Outcome.ESTIMATE_FIRST, Outcome.ESTIMATE_LAST)) {
            boolean first = outcome == Outcome.ESTIMATE_FIRST;
            try (var mock = new Mock(Surface.RESPONSES, provider, outcome, StandardDatabaseDialect.H2);
                    var gateway = new Gateway(mock, true, false)) {
                var reply = gateway.server.post(Surface.RESPONSES.path, gateway.bearer, request.toString());
                assertThat(reply.statusCode())
                        .as("%s %s %s", provider, outcome, reply.body())
                        .isEqualTo(200);
                assertThat(reply.body())
                        .contains("final answer")
                        .doesNotContain(HASH, RETRIEVE, EXCERPT, "sidecar answer");
                assertThat(mock.relays).hasSize(2);
                assertThat(mock.relays.get(first ? 0 : 1).hasNonNull("usage")).isFalse();
                assertThat(mock.sent).hasSize(2);
                var row = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
                assertThat(row.reported()).isOne();
                assertThat(row.estimates().attempts()).isOne();
                assertThat(row.succeeded()).isEqualTo(2);
                assertThat(row.pending()).isZero();
                var combined = JSON.readTree(reply.body()).path("usage");
                assertThat(combined.path("input_tokens").asLong(-1))
                        .isEqualTo(row.input().longValueExact());
                assertThat(combined.path("output_tokens").asLong(-1))
                        .isEqualTo(row.output().longValueExact());
                assertThat(combined.path("total_tokens").asLong(-1))
                        .isEqualTo(row.total().longValueExact());
                assertThat(reply.headers().firstValue("X-Clever-Usage-Estimated"))
                        .contains("true");
            }
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Surface.class,
            names = {"CHAT", "MESSAGES"})
    @Timeout(30)
    void retrievesThroughExplicitResponsesBridgesAndSumsOnlyProviderUsage(Surface provider) throws Exception {
        var request = (ObjectNode) JSON.readTree(Surface.RESPONSES.request());
        request.put("max_output_tokens", 50);
        try (var mock = new Mock(Surface.RESPONSES, provider, Outcome.TOTALS, StandardDatabaseDialect.H2);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(Surface.RESPONSES.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.body())
                    .contains("final answer", "logical", APPLICATION_TOOL)
                    .doesNotContain(RETRIEVE, HASH, EXCERPT, "sidecar answer", "provider text", "actual-model");
            assertThat(mock.compression).singleElement().satisfies(payload -> {
                assertThat(payload.at("/gateway/can_redrive").booleanValue()).isTrue();
                assertThat(payload.path("messages").size()).isEqualTo(3);
                assertThat(payload.toString()).doesNotContain("protected assistant", "latest question");
            });
            assertThat(mock.relays).hasSize(2);
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.sent.getFirst().toString())
                    .contains(RETRIEVE, HASH, APPLICATION_TOOL)
                    .doesNotContain(EXCERPT);
            assertThat(mock.sent.getLast().toString())
                    .contains(
                            RETRIEVE,
                            HASH,
                            EXCERPT,
                            APPLICATION_TOOL,
                            "protected assistant",
                            "latest question",
                            "actual-model")
                    .doesNotContain("altered-model");
            assertThat(mock.providerCredentials).containsExactly(PROVIDER, PROVIDER);
            assertThat(mock.sidecarCredentials)
                    .containsExactly("Bearer " + SIDECAR, "Bearer " + SIDECAR, "Bearer " + SIDECAR);
            var usage = JSON.readTree(answer.body()).path("usage");
            long input = provider == Surface.MESSAGES ? 74 : 54;
            assertThat(usage.path("input_tokens").longValue()).isEqualTo(input);
            assertThat(usage.path("output_tokens").longValue()).isEqualTo(10);
            assertThat(usage.path("total_tokens").longValue()).isEqualTo(input + 10);
            assertThat(usage.at("/input_tokens_details/cached_tokens").longValue())
                    .isEqualTo(8);
            assertThat(usage.at("/input_tokens_details/cache_write_tokens").longValue())
                    .isEqualTo(12);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.requests()).isOne();
            assertThat(total.attempts()).isEqualTo(2);
            assertThat(total.input()).isEqualByComparingTo(Long.toString(input));
            assertThat(total.output()).isEqualByComparingTo("10");
            assertThat(total.cacheCreation()).isEqualByComparingTo("12");
            assertThat(total.cached()).isEqualByComparingTo("8");
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Surface.class,
            names = {"CHAT", "MESSAGES"})
    @Timeout(30)
    void legacyResponsesBridgesStayMarkerFreeEvenWithCcrEnabled(Surface provider) throws Exception {
        try (var mock = new Mock(Surface.RESPONSES, provider, Outcome.NO_BRIDGE_RETRIEVAL, StandardDatabaseDialect.H2);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(Surface.RESPONSES.path, gateway.bearer, Surface.RESPONSES.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(mock.compression).singleElement().satisfies(payload -> assertThat(
                            payload.at("/gateway/can_redrive").booleanValue())
                    .isFalse());
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(payload -> assertThat(payload.toString())
                    .contains("brief", APPLICATION_TOOL)
                    .doesNotContain(RETRIEVE, HASH));
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Surface.class,
            names = {"CHAT", "MESSAGES"})
    @Timeout(30)
    void bridgeCannotReplayAMixedParallelCallOnTheResponsesSurface(Surface provider) throws Exception {
        try (var mock = new Mock(Surface.RESPONSES, provider, Outcome.MIXED_TOOLS, StandardDatabaseDialect.H2);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(Surface.RESPONSES.path, gateway.bearer, Surface.RESPONSES.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(502);
            assertThat(answer.body()).doesNotContain(RETRIEVE, HASH, EXCERPT, "deferred-app", "actual-model");
            assertThat(mock.sent).hasSize(1);
            assertThat(mock.relays).hasSizeLessThanOrEqualTo(1);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.requests()).isOne();
            assertThat(total.attempts()).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void exposesCombinedUsageWithoutChangingTheRelaysOrChargingAgain(Surface surface) throws Exception {
        verifyAggregate(surface, StandardDatabaseDialect.H2);
    }

    private static void verifyAggregate(Surface surface, StandardDatabaseDialect dialect) throws Exception {
        try (var mock = new Mock(surface, Outcome.TOTALS, dialect);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.body())
                    .contains("final answer")
                    .doesNotContain(RETRIEVE, HASH, EXCERPT, "sidecar answer");
            var usage = JSON.readTree(answer.body()).path("usage");
            String input = surface == Surface.CHAT ? "prompt_tokens" : "input_tokens";
            assertThat(usage.path(input).longValue()).isEqualTo(54);
            assertThat(usage.path(surface.outputTokens).longValue()).isEqualTo(10);
            if (surface == Surface.MESSAGES) {
                assertThat(usage.has("total_tokens")).isFalse();
                assertThat(usage.path("cache_read_input_tokens").longValue()).isEqualTo(8);
                assertThat(usage.path("cache_creation_input_tokens").longValue())
                        .isEqualTo(12);
                assertThat(usage.at("/cache_creation/ephemeral_5m_input_tokens").longValue())
                        .isEqualTo(5);
                assertThat(usage.at("/cache_creation/ephemeral_1h_input_tokens").longValue())
                        .isEqualTo(7);
                assertThat(usage.at("/cache_creation/final_detail").textValue()).isEqualTo("preserved");
                assertThat(usage.path("cache_creation").has("prior_detail")).isFalse();
            } else {
                assertThat(usage.path("total_tokens").longValue()).isEqualTo(64);
                assertThat(usage.path(input + "_details").path("cached_tokens").longValue())
                        .isEqualTo(8);
                assertThat(usage.path(input + "_details")
                                .path("cache_write_tokens")
                                .longValue())
                        .isEqualTo(12);
                assertThat(usage.path(surface.outputTokens + "_details")
                                .path("reasoning_tokens")
                                .longValue())
                        .isEqualTo(4);
            }
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.relays).hasSize(2);
            assertThat(mock.relays
                            .getFirst()
                            .at("/usage/" + surface.outputTokens)
                            .longValue())
                    .isEqualTo(3);
            assertThat(mock.affinity).containsOnly("");
            assertThat(mock.relays
                            .getLast()
                            .at("/usage/" + surface.outputTokens)
                            .longValue())
                    .isEqualTo(7);
            if (surface == Surface.RESPONSES) {
                var relay = mock.relays.getLast().path("response");
                assertThat(relay.toString()).doesNotContain("final answer");
                assertThat(relay.at("/choices/0/message/content").isNull()).isTrue();
                assertThat(relay.at("/choices/0/message/tool_calls").isArray()).isTrue();
            }
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.requests()).isOne();
            assertThat(total.attempts()).isEqualTo(2);
            assertThat(total.input()).isEqualByComparingTo(surface == Surface.MESSAGES ? "74" : "54");
            assertThat(total.cached()).isEqualByComparingTo("8");
            assertThat(total.cacheCreation()).isEqualByComparingTo("12");
            assertThat(total.output()).isEqualByComparingTo("10");
            assertThat(total.total()).isEqualByComparingTo(surface == Surface.MESSAGES ? "84" : "64");
        }
    }

    @Test
    @Timeout(20)
    void compressesOnlySuppliedStatefulHistoryAndPreservesTheBoundProviderId() throws Exception {
        verifyStateful(StandardDatabaseDialect.H2);
    }

    @Test
    @Timeout(60)
    void postgres() throws Exception {
        verifyStateful(StandardDatabaseDialect.POSTGRESQL);
        verifyAggregate(Surface.RESPONSES, StandardDatabaseDialect.POSTGRESQL);
        verifyEstimateHold(StandardDatabaseDialect.POSTGRESQL);
        verifyProviderTimeout(StandardDatabaseDialect.POSTGRESQL, Outcome.SLOW_CONTINUATION_HEADERS);
        verifyProviderTimeout(StandardDatabaseDialect.POSTGRESQL, Outcome.SLOW_INITIAL_BODY);
    }

    @Test
    @Timeout(60)
    void mysql() throws Exception {
        verifyStateful(StandardDatabaseDialect.MYSQL);
        verifyAggregate(Surface.RESPONSES, StandardDatabaseDialect.MYSQL);
        verifyEstimateHold(StandardDatabaseDialect.MYSQL);
        verifyProviderTimeout(StandardDatabaseDialect.MYSQL, Outcome.SLOW_CONTINUATION_HEADERS);
        verifyProviderTimeout(StandardDatabaseDialect.MYSQL, Outcome.SLOW_INITIAL_BODY);
    }

    @Test
    @Timeout(25)
    void aggregateWithAnEstimateDoesNotChargeTheClientTwiceOrTurnTheHoldIntoReportedSpend() throws Exception {
        verifyEstimateHold(StandardDatabaseDialect.H2);
    }

    private static void verifyEstimateHold(StandardDatabaseDialect dialect) throws Exception {
        try (var mock = new Mock(Surface.RESPONSES, Outcome.ESTIMATE_LAST, dialect);
                var gateway = new Gateway(mock, true, false)) {
            var spend = gateway.usage.spend();
            var usd = LlmSpendStore.Currency.USD;
            var price = new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
            spend.replacePricing(gateway.providerId, "actual-model", 0, price);
            spend.replaceBudget(gateway.team, new LlmSpendStore.Budget(0, usd, new BigDecimal("2")));
            var answer = gateway.server.post(Surface.RESPONSES.path, gateway.bearer, Surface.RESPONSES.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.headers().firstValue("X-Clever-Usage-Estimated")).contains("true");
            var rows = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(rows.attempts()).isEqualTo(2);
            assertThat(rows.reported()).isOne();
            assertThat(rows.estimates().attempts()).isOne();
            assertThat(rows.pending()).isZero();
            assertThat(JSON.readTree(answer.body()).at("/usage/total_tokens").longValue())
                    .isEqualTo(rows.total().longValueExact());
            var totals = spend.totals(gateway.team, null, null, null);
            assertThat(totals).singleElement().satisfies(total -> {
                // Only the first attempt has a provider report of 17 + 3. The second hold stays uncertain.
                assertThat(total.estimated()).isEqualByComparingTo("0.000020");
                assertThat(total.uncertain()).isEqualByComparingTo("1");
                assertThat(total.held()).isZero();
            });
            var again = gateway.server.post(Surface.RESPONSES.path, gateway.bearer, Surface.RESPONSES.request());
            assertThat(again.statusCode()).as(again.body()).isEqualTo(429);
            assertThat(again.body()).contains("budget_exceeded");
            assertThat(mock.sent).hasSize(2);
            assertThat(spend.totals(gateway.team, null, null, null)).isEqualTo(totals);
        }
    }

    private static void verifyStateful(StandardDatabaseDialect dialect) throws Exception {
        var surface = Surface.RESPONSES;
        try (var mock = new Mock(surface, Outcome.STATEFUL, dialect);
                var gateway = new Gateway(mock, true, false)) {
            try (var connection = gateway.database.getConnection();
                    var query = connection.prepareStatement(
                            "SELECT chat_policy_version,chat_headroom,chat_headroom_secret_enc FROM clever_llm_model WHERE id=? AND team_id=?")) {
                query.setString(1, gateway.model.id());
                query.setString(2, gateway.team);
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isOne();
                    assertThat(row.getString(2)).contains(mock.origin()).doesNotContain(SIDECAR);
                    assertThat(row.getString(3)).isNotBlank().doesNotContain(SIDECAR);
                }
            }
            var request = (ObjectNode) JSON.readTree(surface.request());
            var initial = gateway.server.post(surface.path, gateway.bearer, request.toString());
            assertThat(initial.statusCode()).as(initial.body()).isEqualTo(200);
            var previous = JSON.readTree(initial.body()).path("id").textValue();
            assertThat(previous).startsWith("resp_clever");
            assertThat(mock.sent.getFirst().path("store").booleanValue()).isTrue();
            assertThat(mock.sent.getFirst().has("previous_response_id")).isFalse();
            var denied = gateway.server.post(
                    surface.path,
                    gateway.bearer,
                    request.put("previous_response_id", "unknown").toString());
            assertThat(denied.statusCode()).isEqualTo(404);
            assertThat(mock.sent).hasSize(1);
            assertThat(mock.compression).hasSize(1);
            var continued = gateway.server.post(
                    surface.path,
                    gateway.bearer,
                    request.put("previous_response_id", previous).toString());
            assertThat(continued.statusCode()).as(continued.body()).isEqualTo(200);
            assertThat(JSON.readTree(continued.body())
                            .path("previous_response_id")
                            .textValue())
                    .isEqualTo(previous);
            assertThat(mock.sent.getLast().path("previous_response_id").textValue())
                    .isEqualTo("out-0");
            request.remove("previous_response_id");
            var unstored = gateway.server.post(
                    surface.path, gateway.bearer, request.put("store", false).toString());
            assertThat(unstored.statusCode()).as(unstored.body()).isEqualTo(200);
            assertThat(JSON.readTree(unstored.body()).path("id").textValue()).isEqualTo("out-2");
            assertThat(mock.sent.getLast().path("store").booleanValue()).isFalse();
            var stream = gateway.server.post(
                    surface.path, gateway.bearer, request.put("stream", true).toString());
            assertThat(stream.statusCode()).as(stream.body()).isEqualTo(200);
            assertThat(stream.body())
                    .contains("event: response.completed")
                    .doesNotContain(RETRIEVE, HASH, "event: error");
            assertThat(mock.compression).hasSize(4).allSatisfy(body -> {
                assertThat(body.at("/gateway/can_redrive").booleanValue()).isFalse();
                assertThat(body.toString())
                        .contains(HISTORY)
                        .doesNotContain(
                                "store",
                                "previous_response_id",
                                previous,
                                "out-0",
                                "protected assistant",
                                "latest question");
            });
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sidecarCredentials).hasSize(4).containsOnly("Bearer " + SIDECAR);
            assertThat(mock.sent).hasSize(4).allSatisfy(body -> {
                assertThat(body.at("/input/0/content").textValue()).isEqualTo("brief");
                assertThat(body.toString())
                        .contains("protected assistant", "latest question", APPLICATION_TOOL)
                        .doesNotContain(RETRIEVE, HASH, previous);
            });
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            // OpenAiStreams can deliver the last SSE frame before its usage writer commits.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (total.pending() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
                total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            }
            assertThat(total.requests()).isEqualTo(4);
            assertThat(total.attempts()).isEqualTo(4);
            assertThat(total.pending()).isZero();
            assertThat(total.succeeded()).isEqualTo(4);
            assertThat(total.reported()).isEqualTo(4);
            assertThat(total.output()).isEqualByComparingTo("24");
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void redrivesWithEachWireAndBillsTheTwoCallsIndependently(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.REDRIVE);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.body())
                    .contains("final answer")
                    .doesNotContain(RETRIEVE, HASH, "sidecar answer", EXCERPT);
            assertThat(JSON.readTree(answer.body())
                            .path("usage")
                            .path(surface.outputTokens)
                            .longValue())
                    .isEqualTo(7);
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.compression).singleElement().satisfies(request -> {
                assertThat(request.at("/config/mode").stringValue(null)).isEqualTo("ccr");
                assertThat(request.at("/gateway/can_redrive").booleanValue()).isTrue();
                assertThat(request.at("/gateway/can_relay_response").booleanValue())
                        .isFalse();
                assertThat(request.at("/gateway/session_affinity").booleanValue())
                        .isTrue();
                assertThat(request.path("messages").isArray()).isTrue();
                assertThat(request.toString())
                        .doesNotContain(PROVIDER, SIDECAR, "protected assistant", "latest question");
            });
            assertThat(mock.relays).hasSize(2);
            assertThat(mock.relays.getFirst().path("round").intValue()).isZero();
            assertThat(mock.relays).allSatisfy(relay -> {
                assertThat(relay.path("turn_id").stringValue(null)).isEqualTo(TURN);
                assertThat(relay.path("status").intValue()).isEqualTo(200);
                assertThat(relay.path("latency_ms").longValue()).isNotNegative();
            });
            assertThat(mock.relays.getFirst().path("response").toString()).contains(RETRIEVE, HASH);
            assertThat(mock.relays.getLast().path("round").intValue()).isOne();
            assertThat(mock.relays
                            .getLast()
                            .path("usage")
                            .path(surface.outputTokens)
                            .longValue())
                    .isEqualTo(7);
            assertThat(mock.sent
                            .getFirst()
                            .path(surface.history)
                            .path(0)
                            .path("content")
                            .stringValue(null))
                    .isEqualTo("brief <<ccr:" + HASH + ">>");
            assertThat(mock.sent
                            .getLast()
                            .path(surface.history)
                            .path(1)
                            .path("content")
                            .stringValue(null))
                    .isEqualTo("protected assistant");
            assertThat(mock.sent
                            .getLast()
                            .path(surface.history)
                            .path(2)
                            .path("content")
                            .stringValue(null))
                    .isEqualTo("latest question");
            assertThat(mock.sent.getLast().toString())
                    .contains(EXCERPT, APPLICATION_TOOL)
                    .doesNotContain("altered");
            if (surface == Surface.RESPONSES) {
                var tools = JSON.readTree(answer.body()).path("tools");
                assertThat(tools.size()).isOne();
                assertThat(tools.path(0).path("name").stringValue(null)).isEqualTo(APPLICATION_TOOL);
            }
            assertThat(mock.providerCredentials).containsExactly(PROVIDER, PROVIDER);
            assertThat(mock.sidecarCredentials).containsOnly("Bearer " + SIDECAR);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.attempts()).isEqualTo(2);
            assertThat(total.requests()).isOne();
            assertThat(total.output()).isEqualByComparingTo("10");
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Surface.class,
            names = {"CHAT", "MESSAGES"})
    @Timeout(20)
    void replansApplicationCallsOnlyAfterRetrieval(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.MIXED_TOOLS);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(mock.relays.getFirst().path("response").toString())
                    .contains(RETRIEVE, "deferred-app", APPLICATION_TOOL);
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.body())
                    .contains(APPLICATION_TOOL, "final-app")
                    .doesNotContain(RETRIEVE, HASH, "deferred-app", EXCERPT, PROVIDER_REASONING, "sidecar reasoning");
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.relays).hasSize(2);
            var replay = mock.sent.getLast();
            assertThat(replay.path("messages").toString())
                    .contains(RETRIEVE, EXCERPT, "r0")
                    .doesNotContain("deferred-app", APPLICATION_TOOL);
            assertThat(replay.path("tools").toString()).contains(APPLICATION_TOOL);
            if (surface == Surface.CHAT) {
                assertThat(replay.at("/messages/3/reasoning_content").stringValue(null))
                        .isEqualTo(PROVIDER_REASONING);
                assertThat(replay.at("/messages/3/tool_calls/0/id").textValue()).isEqualTo("r0");
                assertThat(replay.at("/messages/4/tool_call_id").textValue()).isEqualTo("r0");
                assertThat(replay.toString()).doesNotContain("sidecar reasoning", "private vendor field");
            } else {
                assertThat(replay.at("/messages/3/content/0/text").textValue()).isEqualTo("provider text");
                assertThat(replay.at("/messages/3/content/1/id").textValue()).isEqualTo("r0");
                assertThat(replay.at("/messages/4/content/0/tool_use_id").textValue())
                        .isEqualTo("r0");
            }
            var requestId = answer.headers().firstValue("x-clever-request-id").orElseThrow();
            assertThat(gateway.usage.diagnostics(gateway.team, requestId))
                    .extracting(LlmUsageStore.Attempt::ordinal)
                    .containsExactly(1, 2);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.requests()).isOne();
            assertThat(total.output()).isEqualByComparingTo("10");
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void rejectsMixedCallsWhenParallelToolsAreDisabled(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.MIXED_TOOLS);
                var gateway = new Gateway(mock, true, false)) {
            var request = (ObjectNode) JSON.readTree(surface.request());
            if (surface == Surface.MESSAGES)
                request.putObject("tool_choice").put("type", "auto").put("disable_parallel_tool_use", true);
            else request.put("parallel_tool_calls", false);
            var answer = gateway.server.post(surface.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(502);
            assertThat(answer.body()).doesNotContain(RETRIEVE, HASH, "deferred-app", EXCERPT);
            assertThat(mock.sent).hasSize(1);
            // The model was offered both tools, so the mixed answer is the provider's choice.
            assertThat(mock.sent.getFirst().path("tools").toString()).contains(RETRIEVE, APPLICATION_TOOL);
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isOne();
        }
    }

    @Test
    @Timeout(20)
    void permitsTextAlongsideOneRetrievalWhenParallelMessagesToolsAreDisabled() throws Exception {
        try (var mock = new Mock(Surface.MESSAGES, Outcome.REDRIVE);
                var gateway = new Gateway(mock, true, false)) {
            var request = (ObjectNode) JSON.readTree(Surface.MESSAGES.request());
            request.putObject("tool_choice").put("type", "auto").put("disable_parallel_tool_use", true);
            var answer = gateway.server.post(Surface.MESSAGES.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.sent.getLast().path("tool_choice")).isEqualTo(request.path("tool_choice"));
            assertThat(mock.sent.getLast().at("/messages/3/content/0/text").textValue())
                    .isEqualTo("provider text");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"output", "input"})
    @Timeout(20)
    void enforcesGuardrailsBeforeRelayAndBeforeRedrive(String direction) throws Exception {
        boolean output = direction.equals("output");
        var guardrails = JSON.createObjectNode().put("mode", "enforce");
        guardrails
                .putArray("rules")
                .addObject()
                .put("direction", direction)
                .put("action", "block")
                .put("literal", output ? PROVIDER_REASONING : EXCERPT);
        try (var mock = new Mock(Surface.CHAT, Outcome.MIXED_TOOLS);
                var gateway = new Gateway(mock, true, false, false, guardrails)) {
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(422);
            assertThat(answer.body())
                    .contains("guardrail_blocked")
                    .doesNotContain(PROVIDER_REASONING, EXCERPT, RETRIEVE);
            assertThat(mock.relays).hasSize(output ? 0 : 1);
            assertThat(mock.sent).hasSize(1);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.attempts()).isOne();
            assertThat(total.output()).isEqualByComparingTo("3");
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Surface.class,
            names = {"CHAT", "MESSAGES"})
    @Timeout(20)
    void rejectsAnApplicationCallInjectedByTheRelay(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.FORGED_RELAY);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(answer.statusCode()).isEqualTo(502);
            assertThat(answer.body())
                    .contains(surface == Surface.MESSAGES ? "api_error" : "headroom_error")
                    .doesNotContain(RETRIEVE, HASH, "deferred-app", "forged-app", EXCERPT);
            assertThat(mock.sent).hasSize(1);
            assertThat(mock.relays).hasSize(1);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.attempts()).isOne();
            assertThat(total.output()).isEqualByComparingTo("3");
        }
    }

    @Test
    @Timeout(20)
    void reorderedParallelResultsFallBackToTheEntireOriginalHistory() throws Exception {
        var surface = Surface.MESSAGES;
        try (var mock = new Mock(surface, Outcome.REORDERED_RESULTS);
                var gateway = new Gateway(mock, false, false)) {
            var request = (ObjectNode) JSON.readTree(surface.request());
            var messages = request.withArray("messages");
            for (var calls : List.of(List.of(1, 2), List.of(3))) {
                var use = messages.addObject().put("role", "assistant").putArray("content");
                var results = messages.addObject().put("role", "user").putArray("content");
                for (int id : calls) {
                    use.add(call(surface, id, false));
                    results.addObject()
                            .put("type", "tool_result")
                            .put("tool_use_id", "r" + id)
                            .put("content", "original result for call " + id);
                }
            }
            messages.addObject().put("role", "assistant").put("content", "done");
            messages.addObject().put("role", "user").put("content", "follow-up");
            var answer = gateway.server.post(surface.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(mock.compression).hasSize(1);
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(body -> assertThat(body.path("messages"))
                    .isEqualTo(messages));
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isOne();
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void malformedTurnIdFallsBackBeforeSendingAnyRetrievalTool(Surface surface) throws Exception {
        assertFallsBackBeforeRetrieval(surface, Outcome.INVALID_TURN_ID);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void hashPrefixFallsBackBeforeRetrieval(Surface surface) throws Exception {
        assertFallsBackBeforeRetrieval(surface, Outcome.HASH_PREFIX);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void invalidToolTextFallsBackBeforeRetrieval(Surface surface) throws Exception {
        assertFallsBackBeforeRetrieval(surface, Outcome.BAD_TOOL_TEXT);
    }

    @ParameterizedTest
    @EnumSource(
            value = Outcome.class,
            names = {"HASH_PREFIX", "BAD_TOOL_TEXT"})
    @Timeout(20)
    void invalidRetrievalReceiptStopsBeforeDispatchWhenFailClosed(Outcome outcome) throws Exception {
        try (var mock = new Mock(Surface.CHAT, outcome);
                var gateway = new Gateway(mock, true, false, false, null, false)) {
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(502);
            assertThat(answer.body()).contains("headroom_error").doesNotContain(RETRIEVE, HASH, SIDECAR, HISTORY);
            assertThat(mock.compression).hasSize(1);
            assertThat(mock.sent).isEmpty();
            assertThat(mock.relays).isEmpty();
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isZero();
        }
    }

    private static void assertFallsBackBeforeRetrieval(Surface surface, Outcome outcome) throws Exception {
        try (var mock = new Mock(surface, outcome);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.body()).contains("final answer").doesNotContain(RETRIEVE, HASH, EXCERPT);
            assertThat(mock.compression).hasSize(1);
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(request -> {
                assertThat(request.toString()).doesNotContain(RETRIEVE, HASH);
                assertThat(request.path(surface.history).path(0).path("content").stringValue(null))
                        .isEqualTo(HISTORY);
                assertThat(request.path("tools").toString()).doesNotContain(RETRIEVE);
            });
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.attempts()).isOne();
            assertThat(total.output()).isEqualByComparingTo("7");
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void usesMarkerFreeWireWhenRetrievalIsDisabled(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.REDRIVE);
                var gateway = new Gateway(mock, false, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(mock.compression).singleElement().satisfies(request -> {
                assertThat(request.at("/gateway/can_redrive").booleanValue()).isFalse();
                assertThat(request.path(surface.history).isArray()).isTrue();
                if (surface == Surface.MESSAGES)
                    assertThat(request.path("system").stringValue(null)).isEmpty();
            });
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(body -> assertThat(
                            body.path(surface.history).path(0).path("content").stringValue(null))
                    .isEqualTo("brief"));
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isOne();
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void forcedToolSelectionKeepsCompressionMarkerFree(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.APPLICATION_TOOL);
                var gateway = new Gateway(mock, true, false)) {
            var request = (ObjectNode) JSON.readTree(surface.request());
            if (surface == Surface.MESSAGES) request.putObject("tool_choice").put("type", "any");
            else request.put("tool_choice", "required");

            var answer = gateway.server.post(surface.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(answer.body()).contains(APPLICATION_TOOL).doesNotContain(RETRIEVE);
            assertThat(mock.compression).singleElement().satisfies(compression -> assertThat(
                            compression.at("/gateway/can_redrive").booleanValue())
                    .isFalse());
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(forwarded -> {
                assertThat(forwarded.path("tool_choice")).isEqualTo(request.path("tool_choice"));
                assertThat(forwarded
                                .path(surface.history)
                                .path(0)
                                .path("content")
                                .stringValue(null))
                        .isEqualTo("brief");
                assertThat(forwarded.path("tools").toString()).doesNotContain(RETRIEVE);
            });
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void providerRateLimitBeforeRedriveDoesNotRelayOrMakeAnotherAttempt(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.INITIAL_THROTTLE);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(429);
            assertThat(answer.body()).doesNotContain(PRIVATE_THROTTLE_DETAIL, RETRIEVE, HASH);
            assertThat(mock.compression).hasSize(1);
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(forwarded -> assertThat(
                            forwarded.path("tools").toString())
                    .contains(RETRIEVE));

            String requestId =
                    answer.headers().firstValue("x-clever-request-id").orElseThrow();
            assertThat(gateway.usage.diagnostics(gateway.team, requestId))
                    .extracting(LlmUsageStore.Attempt::ordinal)
                    .containsExactly(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(20)
    void parallelResponsesToolsNeverEnableRetrieval(boolean explicit) throws Exception {
        try (var mock = new Mock(Surface.RESPONSES, Outcome.REDRIVE);
                var gateway = new Gateway(mock, true, false)) {
            var request = (ObjectNode) JSON.readTree(Surface.RESPONSES.request());
            if (explicit) request.put("parallel_tool_calls", true);
            else request.remove("parallel_tool_calls");
            var answer = gateway.server.post(Surface.RESPONSES.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(mock.compression).singleElement().satisfies(compression -> assertThat(
                            compression.at("/gateway/can_redrive").booleanValue())
                    .isFalse());
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(sent -> {
                assertThat(sent.at("/input/0/content").textValue()).isEqualTo("brief");
                assertThat(sent.path("tools").toString())
                        .contains(APPLICATION_TOOL)
                        .doesNotContain(RETRIEVE);
                assertThat(sent.path("parallel_tool_calls")).isEqualTo(request.path("parallel_tool_calls"));
            });
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void streamingUsesOneMarkerFreeCallWithRetrievalEnabled(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.REDRIVE);
                var gateway = new Gateway(mock, true, false)) {
            var request = ((ObjectNode) JSON.readTree(surface.request())).put("stream", true);
            var answer = gateway.server.post(surface.path, gateway.bearer, request.toString());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            String terminal =
                    switch (surface) {
                        case CHAT -> "data: [DONE]";
                        case MESSAGES -> "event: message_stop";
                        case RESPONSES -> "event: response.completed";
                    };
            assertThat(answer.body())
                    .contains("streamed answer", terminal)
                    .doesNotContain(RETRIEVE, HASH, "event: error");
            assertThat(mock.compression).singleElement().satisfies(compression -> assertThat(
                            compression.at("/gateway/can_redrive").booleanValue())
                    .isFalse());
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(sent -> {
                assertThat(sent.at("/" + surface.history + "/0/content").textValue())
                        .isEqualTo("brief");
                assertThat(sent.path("tools").toString())
                        .contains(APPLICATION_TOOL)
                        .doesNotContain(RETRIEVE);
            });
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Outcome.class,
            names = {"NO_MARKERS", "COMPRESSION_SKIPPED"})
    @Timeout(20)
    void honorsOfficialNoObligationResponsesWithCcrEnabled(Outcome outcome) throws Exception {
        try (var mock = new Mock(Surface.CHAT, outcome);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
            assertThat(mock.compression).singleElement().satisfies(request -> assertThat(
                            request.at("/gateway/can_redrive").booleanValue())
                    .isTrue());
            assertThat(mock.relays).isEmpty();
            assertThat(mock.sent).singleElement().satisfies(request -> assertThat(
                            request.at("/messages/0/content").stringValue(null))
                    .isEqualTo(outcome == Outcome.COMPRESSION_SKIPPED ? HISTORY : "brief"));
            assertThat(answer.body()).contains("final answer").doesNotContain(RETRIEVE, HASH, EXCERPT);
        }
    }

    @Test
    @Timeout(20)
    void rejectsContinuationAtQuotaWithoutAnotherDispatch() throws Exception {
        try (var mock = new Mock(Surface.CHAT, Outcome.REDRIVE);
                var gateway = new Gateway(mock, true, true)) {
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(429);
            assertThat(answer.body()).contains("quota_exceeded").doesNotContain(RETRIEVE, HASH, EXCERPT);
            assertThat(mock.sent).hasSize(1);
            assertThat(mock.relays).hasSize(1);
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isOne();
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void recordsAccountThrottleOnContinuationAndUsesBackupForNextRequest(Surface surface) throws Exception {
        try (var mock = new Mock(surface, Outcome.ACCOUNT_THROTTLED);
                var gateway = new Gateway(mock, true, false, true)) {
            var denied = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(429);
            assertThat(denied.body()).doesNotContain(PRIVATE_THROTTLE_DETAIL, PROVIDER, SECONDARY, RETRIEVE, HASH);
            assertThat(mock.providerCredentials).containsExactly(PROVIDER, PROVIDER);
            assertThat(mock.relays).hasSize(1);

            String requestId =
                    denied.headers().firstValue("x-clever-request-id").orElseThrow();
            var attempts = gateway.usage.diagnostics(gateway.team, requestId);
            assertThat(attempts)
                    .extracting(LlmUsageStore.Attempt::accountId)
                    .containsExactly(gateway.providerId, gateway.providerId);
            String reason = surface == Surface.MESSAGES ? "rate_limited" : "quota_exhausted";
            var status = gateway.accounts.settings(gateway.providerId).accounts();
            var primary = status.getFirst();
            assertThat(primary.rateLimitCount()).isOne();
            assertThat(primary.lastReason()).isEqualTo(reason);
            assertThat(primary.lastRateLimitAtMillis()).isNotNull();
            assertThat(primary.cooldownUntilMillis()).isEqualTo(primary.lastRateLimitAtMillis() + 45_000);
            assertThat(status.getLast().rateLimitCount()).isZero();
            assertThat(status.getLast().cooldownUntilMillis()).isNull();
            var explanation = gateway.usage.explanation(gateway.team, requestId, null, null);
            assertThat(explanation.reason()).isEqualTo("upstream_" + reason);
            assertThat(explanation.attemptFailures())
                    .containsExactly(new LlmUsageStore.RouteAttemptFailure(
                            attempts.getLast().ordinal(), "upstream_" + reason));

            var next = gateway.server.post(surface.path, gateway.bearer, surface.request());
            assertThat(next.statusCode()).as(next.body()).isEqualTo(200);
            assertThat(next.body()).contains("final answer");
            assertThat(mock.providerCredentials).containsExactly(PROVIDER, PROVIDER, SECONDARY);
            String nextId = next.headers().firstValue("x-clever-request-id").orElseThrow();
            assertThat(gateway.usage.diagnostics(gateway.team, nextId))
                    .extracting(LlmUsageStore.Attempt::accountId)
                    .containsExactly(status.getLast().id());
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Outcome.class,
            names = {"WRONG_TURN", "DUPLICATE_RESULT", "RELAY_OUTAGE", "EXPIRED_TURN", "BUSY_TURN", "ROUND_LIMIT"})
    @Timeout(20)
    void holdsInternalRepliesOnInvalidRelayOrAtTheRoundLimit(Outcome outcome) throws Exception {
        try (var mock = new Mock(Surface.CHAT, outcome);
                var gateway = new Gateway(mock, true, false)) {
            var answer = gateway.server.post(Surface.CHAT.path, gateway.bearer, Surface.CHAT.request());
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(502);
            assertThat(answer.body()).contains("headroom_error").doesNotContain(RETRIEVE, HASH, EXCERPT);
            int expected = outcome == Outcome.ROUND_LIMIT ? LlmHeadroomTurn.MAX_ROUNDS + 1 : 1;
            assertThat(mock.sent).hasSize(expected);
            assertThat(mock.relays).hasSize(expected);
            assertThat(gateway.usage
                            .aggregate(gateway.team, null, gateway.model.id())
                            .attempts())
                    .isEqualTo(expected);
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void holdsInternalRepliesWhenTheRelayTruncatesItsResponseAfterRetrieval(Surface surface) throws Exception {
        verifyIncompleteRelay(surface, Outcome.RELAY_TRUNCATED);
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    @Timeout(20)
    void timesOutWhileTheRelayBodyIsStillPending(Surface surface) throws Exception {
        verifyIncompleteRelay(surface, Outcome.RELAY_STALLED);
    }

    private static void verifyIncompleteRelay(Surface surface, Outcome outcome) throws Exception {
        try (var mock = new Mock(surface, outcome);
                var gateway = new Gateway(mock, true, false)) {
            long started = System.nanoTime();
            var answer = gateway.server.post(surface.path, gateway.bearer, surface.request());
            if (outcome == Outcome.RELAY_STALLED) {
                // The 1.5 s sidecar limit must win while the body is held open past the 8 s model budget.
                assertThat(mock.stalled.getCount()).isZero();
                assertThat(mock.finished.getCount()).isOne();
                assertThat(Duration.ofNanos(System.nanoTime() - started))
                        .isBetween(Duration.ofSeconds(1), Duration.ofSeconds(6));
            }
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(502);
            // Anthropic-shaped clients receive the adapter's own error envelope.
            assertThat(answer.body())
                    .contains(surface == Surface.MESSAGES ? "api_error" : "headroom_error")
                    .doesNotContain(
                            RETRIEVE,
                            HASH,
                            EXCERPT,
                            "sidecar answer",
                            "sidecar reasoning",
                            PROVIDER_REASONING,
                            PROVIDER,
                            SIDECAR);
            assertThat(mock.relays).hasSize(1);
            assertThat(mock.relays.getFirst().path("round").intValue()).isZero();
            assertThat(mock.sent).hasSize(1);
            var total = gateway.usage.aggregate(gateway.team, null, gateway.model.id());
            assertThat(total.attempts()).isOne();
            assertThat(total.requests()).isOne();
            assertThat(total.output()).isEqualByComparingTo("3");
        }
    }

    private enum Outcome {
        REDRIVE,
        NO_INITIAL_USAGE,
        NO_FINAL_USAGE,
        DERIVE_TOTAL,
        EMPTY_ZERO_LAST,
        ESTIMATE_FIRST,
        ESTIMATE_LAST,
        ESTIMATE_PARTIAL_FIRST,
        ESTIMATE_PARTIAL_LAST,
        SLOW_RELAY,
        SLOW_CONTINUATION_HEADERS,
        SLOW_INITIAL_BODY,
        AFFINITY,
        NO_BRIDGE_RETRIEVAL,
        TOTALS,
        STATEFUL,
        REORDERED_RESULTS,
        INVALID_TURN_ID,
        HASH_PREFIX,
        BAD_TOOL_TEXT,
        RELAY_TRUNCATED,
        RELAY_STALLED,
        ACCOUNT_THROTTLED,
        INITIAL_THROTTLE,
        APPLICATION_TOOL,
        MIXED_TOOLS,
        FORGED_RELAY,
        NO_MARKERS,
        COMPRESSION_SKIPPED,
        WRONG_TURN,
        DUPLICATE_RESULT,
        RELAY_OUTAGE,
        EXPIRED_TURN,
        BUSY_TURN,
        ROUND_LIMIT
    }

    static String providerStream(String path) {
        for (var surface : Surface.values()) {
            if (surface.path.equals(path)) return Mock.stream(surface);
        }
        throw new IllegalArgumentException(path);
    }

    private enum Surface {
        CHAT("/v1/chat/completions", "openai", "messages", "completion_tokens", LlmRegistry.Capability.CHAT),
        MESSAGES("/v1/messages", "anthropic", "messages", "output_tokens", LlmRegistry.Capability.CHAT),
        RESPONSES("/v1/responses", "openai", "input", "output_tokens", LlmRegistry.Capability.RESPONSES);

        final String path;
        final String adapter;
        final String history;
        final String outputTokens;
        final LlmRegistry.Capability capability;

        Surface(String path, String adapter, String history, String outputTokens, LlmRegistry.Capability capability) {
            this.path = path;
            this.adapter = adapter;
            this.history = history;
            this.outputTokens = outputTokens;
            this.capability = capability;
        }

        String request() {
            var body = JSON.createObjectNode().put("model", "logical");
            var rows = body.putArray(history);
            rows.addObject().put("role", "user").put("content", HISTORY);
            rows.addObject().put("role", "assistant").put("content", "protected assistant");
            rows.addObject().put("role", "user").put("content", "latest question");
            if (this == MESSAGES) body.put("max_tokens", 50).put("system", "protected instruction");
            if (this == RESPONSES) body.put("parallel_tool_calls", false);
            body.putArray("tools").add(tool(APPLICATION_TOOL, this));
            return body.toString();
        }
    }

    private static final class Gateway implements AutoCloseable {
        private final HikariDataSource database;
        private final ApacheLlmTransport transport;
        private final OpenAiChatAdapter adapter;
        private final NettyHttp1TestServer server;
        private final JdbcLlmUsageStore usage;
        private final LlmRegistry.Model model;
        private final JdbcLlmProviderAccountStore accounts;
        private final String providerId;
        private final String team;
        private final String bearer;
        private final ApiTokenRecord token;
        private final JdbcLlmRegistry registry;

        Gateway(Mock mock, boolean retrieval, boolean quota) throws Exception {
            this(mock, retrieval, quota, false);
        }

        Gateway(Mock mock, boolean retrieval, boolean quota, boolean accountPool) throws Exception {
            this(mock, retrieval, quota, accountPool, null);
        }

        Gateway(Mock mock, boolean retrieval, boolean quota, boolean accountPool, ObjectNode guardrails)
                throws Exception {
            this(mock, retrieval, quota, accountPool, guardrails, true);
        }

        Gateway(
                Mock mock,
                boolean retrieval,
                boolean quota,
                boolean accountPool,
                ObjectNode guardrails,
                boolean failOpen)
                throws Exception {
            var config = new HikariConfig();
            config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
            if (mock.dialect == StandardDatabaseDialect.H2) {
                config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
                config.setUsername("sa");
            } else {
                String prefix = mock.dialect == StandardDatabaseDialect.POSTGRESQL
                        ? "CLEVER_TEST_POSTGRES_"
                        : "CLEVER_TEST_MYSQL_";
                String url = System.getenv(prefix + "URL");
                assumeTrue(url != null && !url.isBlank(), mock.dialect + " test database not configured");
                config.setJdbcUrl(url);
                config.setUsername(System.getenv(prefix + "USER"));
                config.setPassword(System.getenv(prefix + "PASSWORD"));
            }
            config.setMaximumPoolSize(4);
            database = new HikariDataSource(config);
            new JdbcSchemaMigrator(database, mock.dialect).migrate();
            var identity = new JdbcIdentityStore(database);
            identity.ensureBuiltInRoles();
            var owner = identity.createUser("ccr-owner-" + id(), null, null, "test-hash", true, List.of());
            team = identity.createTeam("ccr-" + id(), "", owner.id(), List.of()).id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            registry = new JdbcLlmRegistry(database, cipher);
            accounts = new JdbcLlmProviderAccountStore(database, cipher);
            providerId = id();
            String providerScope = accountPool ? LlmRegistry.PLATFORM : team;
            var provider = new LlmRegistry.Provider(
                    providerId, providerScope, "upstream", mock.origin() + "/v1", mock.provider.adapter, true, true, 0);
            registry.createProvider(provider, PROVIDER);
            var registeredModel = new LlmRegistry.Model(
                    id(),
                    providerScope,
                    "logical",
                    providerId,
                    "actual-model",
                    true,
                    0,
                    mock.outcome == Outcome.STATEFUL
                            ? LlmRegistry.Capability.RESPONSES_STATE
                            : mock.provider != mock.surface
                                    ? LlmRegistry.Capability.RESPONSES_BRIDGE
                                    : mock.surface.capability);
            registry.createModel(registeredModel);
            if (accountPool) {
                registry.grantModel(registeredModel.id(), team);
                accounts.replaceSecondary(providerId, 0, 0, true, true, SECONDARY);
                model = registry.models(team, "", 1).getFirst();
            } else model = registeredModel;
            if (mock.outcome == Outcome.SLOW_RELAY
                    || mock.outcome == Outcome.SLOW_CONTINUATION_HEADERS
                    || mock.outcome == Outcome.SLOW_INITIAL_BODY)
                registry.replaceFallbacks(
                        team,
                        model.id(),
                        new LlmRegistry.Fallbacks(
                                0,
                                List.of(),
                                LlmRegistry.RoutingStrategy.FAILOVER,
                                1,
                                LlmRetryPolicy.DEFAULT,
                                new LlmHealthPolicy(1, 60_000),
                                0,
                                LlmRoutingTags.EMPTY,
                                new LlmTargetTimeouts.Policy(new LlmTargetTimeouts(2000, 0), Map.of())));
            long now = Instant.now().getEpochSecond();
            var jwt = new LocalJwtService(Optional.of("only-a-test-headroom-ccr-signing-key-123"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(database));
            var auth = new AuthService(
                    CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(database), identity, sessions);
            token = new ApiTokenRecord(
                    id(), owner.id(), "headroom-ccr", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(token, Set.of(model.id()));
            bearer = jwt.issueApiToken(token);
            if (quota)
                new JdbcLlmQuotaStore(database)
                        .replace(
                                team,
                                LlmQuotaStore.Scope.MODEL,
                                model.id(),
                                0,
                                new LlmQuotaStore.Limits(null, null, null, 20L));
            usage = new JdbcLlmUsageStore(database);
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var router = new Router();
            var audit = new AuditTrailService(new JdbcAuditTrailStore(database), identity);
            new LlmManagementApi(auth, registry, targets, audit).register(router, usage);
            String path = "/teams/" + team + "/llm/models/" + model.id() + "/chat-policy";
            String admin = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            var configBody = JSON.createObjectNode()
                    .put("version", 0)
                    .set("guardrails", guardrails)
                    .put("cache_ttl_seconds", 0);
            configBody
                    .putObject("headroom")
                    .put("api_base", mock.sidecar + "/headroom")
                    .put("credential", SIDECAR)
                    .put("ccr_retrieval", retrieval)
                    .put("fail_open", failOpen);
            if (mock.outcome == Outcome.RELAY_STALLED)
                configBody.withObject("/headroom").put("timeout_ms", 1_500);
            if (mock.outcome == Outcome.TOTALS
                    || mock.outcome == Outcome.NO_INITIAL_USAGE
                    || mock.outcome == Outcome.NO_FINAL_USAGE)
                configBody.withObject("/headroom").put("aggregate_usage", true);
            if (mock.outcome == Outcome.DERIVE_TOTAL
                    || mock.outcome == Outcome.EMPTY_ZERO_LAST
                    || mock.outcome == Outcome.ESTIMATE_FIRST
                    || mock.outcome == Outcome.ESTIMATE_LAST
                    || mock.outcome == Outcome.ESTIMATE_PARTIAL_FIRST
                    || mock.outcome == Outcome.ESTIMATE_PARTIAL_LAST)
                configBody.withObject("/headroom").put("aggregate_usage", true).put("estimate_missing_usage", true);
            if (mock.cacheRetrieval) {
                configBody.put("cache_ttl_seconds", 60);
                configBody.withObject("/headroom").put("aggregate_usage", true).put("cache_retrieval", true);
            }
            if (mock.outcome == Outcome.AFFINITY)
                configBody.withObject("/headroom").put("affinity_header", true);
            if (mock.provider != mock.surface && mock.outcome != Outcome.NO_BRIDGE_RETRIEVAL)
                configBody.withObject("/headroom").put("bridge_retrieval", true);
            var route = router.lookup("PUT", path);
            var registered = route.handler()
                    .handle(new GatewayRequest(
                                    "PUT",
                                    path,
                                    null,
                                    Map.of(
                                            "authorization",
                                            List.of("Bearer " + admin),
                                            "content-type",
                                            List.of("application/json")),
                                    JSON.writeValueAsBytes(configBody),
                                    null)
                            .withPathParams(route.pathParams()));
            assertThat(registered.status())
                    .as(new String(registered.body(), StandardCharsets.UTF_8))
                    .isEqualTo(200);
            assertThat(JSON.readTree(registered.body())
                            .at("/headroom/ccr_retrieval")
                            .booleanValue())
                    .isEqualTo(retrieval);
            transport = new ApacheLlmTransport(2, TIMEOUT);
            adapter =
                    new OpenAiChatAdapter(transport, TIMEOUT, 65_536, 65_536, PlatformRuntimeMetrics.disabled(), usage);
            var requestRegistry = new JdbcLlmRegistry(database, cipher);
            var access = new LlmCallerAccess(
                    auth,
                    requestRegistry,
                    targets,
                    LlmOidcCallers.disabled(),
                    requestRegistry,
                    accountPool ? new JdbcLlmProviderAccountStore(database, cipher) : null);
            new OpenAiApi(access, adapter, 65_536, cipher).register(router);
            server = new NettyHttp1TestServer(router);
        }

        LlmHealthStore.Phase phase() throws Exception {
            var route = registry.resolve(team, model.name());
            assertThat(route.health()).isNotNull();
            assertThat(route.providerId()).isEqualTo(providerId);
            return route.health().phase();
        }

        @Override
        public void close() throws Exception {
            try (database;
                    transport;
                    adapter;
                    server) {
                // Resources close in request-to-database order.
            }
        }
    }

    /** Assign consecutive initial compression requests to different HTTP backends. A relay has no fallback. */
    private static final class TurnPool implements AutoCloseable {
        private final HttpServer server;
        private final HttpClient client =
                HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
        private final Map<String, Mock> owners = new HashMap<>();

        TurnPool(Mock provider, Mock first, Mock second) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/headroom/", exchange -> {
                try (exchange) {
                    var keys = exchange.getRequestHeaders().get(AFFINITY);
                    if (keys == null || keys.size() != 1) {
                        write(exchange, 400, JSON.createObjectNode());
                        return;
                    }
                    String path = exchange.getRequestURI().getPath();
                    String key = keys.getFirst();
                    if (path.endsWith("/compress")) owners.putIfAbsent(key, owners.isEmpty() ? first : second);
                    var owner = owners.get(key);
                    if (owner == null) {
                        write(exchange, 404, JSON.createObjectNode());
                        return;
                    }
                    var request = HttpRequest.newBuilder(URI.create(owner.origin() + path))
                            .timeout(TIMEOUT)
                            .header(AFFINITY, key)
                            .header(
                                    "Authorization",
                                    exchange.getRequestHeaders().getFirst("Authorization"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(
                                    exchange.getRequestBody().readAllBytes()))
                            .build();
                    var reply = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(reply.statusCode(), reply.body().length);
                    exchange.getResponseBody().write(reply.body());
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
            provider.sidecar = "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
            client.close();
        }
    }

    /** Real two-call Chat sidecar shared with the concurrent estimate and quota projection tests. */
    static final class MeteredChat implements AutoCloseable {
        private final Mock mock;
        private final String alias;

        MeteredChat(String alias, boolean partial) throws IOException {
            this.alias = alias;
            mock = new Mock(Surface.CHAT, partial ? Outcome.ESTIMATE_PARTIAL_LAST : Outcome.DERIVE_TOTAL);
            mock.holdFinalRelay = partial;
        }

        void register(LlmRegistry registry, String team) throws Exception {
            registry.createProvider(
                    new LlmRegistry.Provider(alias, team, alias, mock.origin() + "/v1", "openai", true, true, 0),
                    PROVIDER);
            registry.createModel(new LlmRegistry.Model(alias, team, alias, alias, "actual-model", true, 0));
            registry.replaceChatPolicy(
                    team, alias, new LlmRegistry.ChatPolicy(0, null, 0, null, null, null, null, null, policy()));
        }

        private LlmHeadroom.Policy policy() {
            var config = LlmHeadroom.Config.parse(JSON.createObjectNode()
                    .put("api_base", mock.sidecar + "/headroom")
                    .put("ccr_retrieval", true)
                    .put("aggregate_usage", true)
                    .put("estimate_missing_usage", true));
            return new LlmHeadroom.Policy(config, SIDECAR);
        }

        LlmHeadroom.Policy sidecarOnly() {
            // Ask for another round only if the independent provider emitted the retrieval tool.
            mock.enableCache();
            return policy();
        }

        void verifySidecarOnly() {
            assertThat(mock.compression).hasSize(2);
            assertThat(mock.relays).hasSize(2);
            assertThat(mock.sent).isEmpty();
            assertThat(mock.sidecarCredentials).hasSize(4).containsOnly("Bearer " + SIDECAR);
        }

        String question() {
            return question("latest question");
        }

        String question(String latest) {
            var body = (ObjectNode) JSON.readTree(Surface.CHAT.request());
            ((ObjectNode) body.at("/messages/2")).put("content", latest);
            return body.put("model", alias).toString();
        }

        void awaitFinalRelay() throws InterruptedException {
            assertThat(mock.stalled.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(mock.relays).hasSize(2);
            assertThat(mock.relays.getLast().hasNonNull("usage")).isFalse();
        }

        void release() {
            mock.release.countDown();
        }

        void verifyRounds(int count) {
            assertThat(mock.sent).hasSize(count);
            assertThat(mock.relays).hasSize(count);
        }

        void verifyCalls() {
            assertThat(mock.compression).hasSize(1);
            assertThat(mock.sent).hasSize(2);
            assertThat(mock.relays).hasSize(2);
            assertThat(mock.providerCredentials).hasSize(2).containsOnly(PROVIDER);
            assertThat(mock.sidecarCredentials).hasSize(3).containsOnly("Bearer " + SIDECAR);
        }

        @Override
        public void close() {
            mock.close();
        }
    }

    private static final class Mock implements AutoCloseable {
        private final HttpServer server;
        private final Surface surface;
        private final Surface provider;
        private final Outcome outcome;
        private final StandardDatabaseDialect dialect;
        private final List<ObjectNode> compression = new CopyOnWriteArrayList<>();
        private final List<ObjectNode> relays = new CopyOnWriteArrayList<>();
        private final List<ObjectNode> sent = new CopyOnWriteArrayList<>();
        private final List<String> providerCredentials = new CopyOnWriteArrayList<>();
        private final List<String> sidecarCredentials = new CopyOnWriteArrayList<>();
        private final List<String> affinity = new CopyOnWriteArrayList<>();
        private String sidecar;
        private boolean cacheRetrieval;

        Mock enableCache() {
            cacheRetrieval = true;
            return this;
        }

        private volatile boolean holdCompression;
        private volatile boolean holdRelay;
        private volatile boolean holdFinalRelay;
        private volatile ObjectNode invalidUsage;
        private final CountDownLatch stalled = new CountDownLatch(1);
        private final CountDownLatch finished = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        Mock(Surface surface, Outcome outcome) throws IOException {
            this(surface, outcome, StandardDatabaseDialect.H2);
        }

        Mock(Surface surface, Outcome outcome, StandardDatabaseDialect dialect) throws IOException {
            this(surface, surface, outcome, dialect);
        }

        Mock(Surface surface, Surface provider, Outcome outcome, StandardDatabaseDialect dialect) throws IOException {
            this.surface = surface;
            this.provider = provider;
            this.outcome = outcome;
            this.dialect = dialect;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/headroom/v1/compress", this::compress);
            server.createContext("/headroom/v1/compress/response", this::relay);
            server.createContext(provider.path, this::infer);
            server.start();
            sidecar = origin();
        }

        String origin() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void compress(HttpExchange exchange) throws IOException {
            try (exchange) {
                var request = read(exchange);
                compression.add(request);
                if (holdCompression) hold();
                affinity.add(
                        exchange.getRequestHeaders().getFirst(AFFINITY) == null
                                ? ""
                                : exchange.getRequestHeaders().getFirst(AFFINITY));
                sidecarCredentials.add(exchange.getRequestHeaders().getFirst("Authorization"));
                // Match Headroom's gateway capability matrix. relay_usage is returned
                // only when the caller advertises can_relay_response.
                boolean redrive = request.at("/gateway/can_redrive").booleanValue()
                        && outcome != Outcome.NO_MARKERS
                        && outcome != Outcome.COMPRESSION_SKIPPED
                        && (outcome != Outcome.ACCOUNT_THROTTLED || sent.isEmpty());
                String key = request.has("messages") ? "messages" : "input";
                var history = request.path(key).deepCopy();
                if (outcome != Outcome.COMPRESSION_SKIPPED)
                    ((ObjectNode) history.path(0)).put("content", redrive ? "brief <<ccr:" + HASH + ">>" : "brief");
                // Only the marker is lengthened; the receipt below still lists the real HASH.
                if (outcome == Outcome.HASH_PREFIX)
                    ((ObjectNode) history.path(0)).put("content", "brief <<ccr:" + HASH + "x>>");
                ((ObjectNode) history.path(1)).put("content", "altered assistant");
                ((ObjectNode) history.path(2)).put("content", "altered latest");
                if (outcome == Outcome.REORDERED_RESULTS) {
                    var results = (ArrayNode) history.at("/4/content");
                    var first = ((ObjectNode) results.get(0)).put("content", "short first");
                    var second = ((ObjectNode) results.get(1)).put("content", "short second");
                    results.set(0, second);
                    results.set(1, first);
                }
                var answer = JSON.createObjectNode()
                        .put("turn_id", TURN)
                        .put("tokens_before", 100)
                        .put("tokens_after", outcome == Outcome.COMPRESSION_SKIPPED ? 100 : 20)
                        .put("tokens_saved", outcome == Outcome.COMPRESSION_SKIPPED ? 0 : 80)
                        .put("compression_skipped", outcome == Outcome.COMPRESSION_SKIPPED)
                        .put("wire_shape", "input".equals(key) ? "openai_responses" : "messages");
                answer.set("gateway", request.get("gateway"));
                var body = answer.putObject("body").put("model", "altered-model");
                body.set(key, history);
                var obligations = answer.putArray("obligations");
                var hashes = answer.putArray("ccr_hashes");
                if (redrive) {
                    obligations.add("redrive");
                    hashes.add(HASH);
                    body.putArray("tools").add(tool(RETRIEVE, surface == Surface.MESSAGES ? surface : Surface.CHAT));
                }
                if (request.at("/gateway/can_relay_response").booleanValue()) obligations.add("relay_usage");
                if (outcome == Outcome.INVALID_TURN_ID || outcome == Outcome.BAD_TOOL_TEXT) {
                    String invalid = TURN;
                    if (outcome == Outcome.BAD_TOOL_TEXT) {
                        invalid = "malformed-description";
                        var spec = body.at(surface == Surface.MESSAGES ? "/tools/0" : "/tools/0/function");
                        ((ObjectNode) spec).put("description", invalid);
                    }
                    byte[] bytes =
                            answer.toString().replace(invalid, "bad-\\uD800").getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    return;
                }
                write(exchange, 200, answer);
            }
        }

        private void hold() throws IOException {
            stalled.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("Fixture timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Fixture interrupted", interrupted);
            }
        }

        private void relay(HttpExchange exchange) throws IOException {
            try (exchange) {
                var request = read(exchange);
                relays.add(request);
                if (holdRelay || (holdFinalRelay && relays.size() == 2)) hold();
                affinity.add(
                        exchange.getRequestHeaders().getFirst(AFFINITY) == null
                                ? ""
                                : exchange.getRequestHeaders().getFirst(AFFINITY));
                sidecarCredentials.add(exchange.getRequestHeaders().getFirst("Authorization"));
                if (outcome == Outcome.RELAY_OUTAGE
                        || outcome == Outcome.EXPIRED_TURN
                        || outcome == Outcome.BUSY_TURN) {
                    var error = JSON.createObjectNode();
                    int status =
                            switch (outcome) {
                                case EXPIRED_TURN -> 404;
                                case BUSY_TURN -> 409;
                                default -> 503;
                            };
                    error.putObject("error")
                            .put(
                                    "type",
                                    switch (outcome) {
                                        case EXPIRED_TURN -> "unknown_turn";
                                        case BUSY_TURN -> "turn_busy";
                                        default -> "compression_failed";
                                    });
                    write(exchange, status, error);
                    return;
                }
                var answer = JSON.createObjectNode().put("turn_id", outcome == Outcome.WRONG_TURN ? "other" : TURN);
                int round = request.path("round").intValue();
                if (outcome == Outcome.SLOW_RELAY && round == 0) {
                    try {
                        // The 2 s target timer should have expired before a new provider call can begin.
                        release.await(2300, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (round == 0
                                && (!cacheRetrieval
                                        || request.path("response").toString().contains(RETRIEVE))
                        || outcome == Outcome.ROUND_LIMIT) {
                    answer.put("action", "redrive").put("round", round + 1);
                    var followup = answer.putObject("request").put("model", "altered-model");
                    var messages = followup.putArray("messages");
                    if (provider != surface || outcome == Outcome.AFFINITY)
                        for (var message : compression.getLast().path("messages")) messages.add(message);
                    else if (surface == Surface.RESPONSES)
                        messages.addAll(LlmHeadroomTranscript.responsesAsChat(
                                sent.getLast().get("input")));
                    else for (var message : sent.getLast().path("messages")) messages.add(message);
                    var assistant = messages.addObject().put("role", "assistant");
                    var result = messages.addObject();
                    if (surface == Surface.MESSAGES) {
                        assistant.putArray("content").add(call(surface, round, true));
                        result.put("role", "user")
                                .putArray("content")
                                .addObject()
                                .put("type", "tool_result")
                                .put("tool_use_id", "r" + round)
                                .put("content", EXCERPT);
                    } else {
                        assistant.putNull("content").putArray("tool_calls").add(call(Surface.CHAT, round, true));
                        result.put("role", "tool")
                                .put("tool_call_id", "r" + round)
                                .put("content", EXCERPT);
                    }
                    if (surface == Surface.CHAT) assistant.put("reasoning_content", "sidecar reasoning");
                    if (outcome == Outcome.FORGED_RELAY)
                        assistant
                                .withArray(surface == Surface.MESSAGES ? "content" : "tool_calls")
                                .add(call(surface, round, false).put("id", "forged-app"));
                    if (outcome == Outcome.DUPLICATE_RESULT) messages.add(result);
                } else {
                    answer.put("action", "done")
                            .put("frozen_message_count", 0)
                            .put("usage_applied", false)
                            .put("rounds", round);
                    answer.putObject("billed_usage").put("input_tokens", 45).put("output_tokens", 10);
                    var replacement = ((ObjectNode) request.get("response")).deepCopy();
                    replacement.put("fixture_advisory", "sidecar answer");
                    if (replacement.get("usage") instanceof ObjectNode usage) usage.put(surface.outputTokens, 10);
                    answer.set("response", replacement);
                }
                if (outcome == Outcome.RELAY_TRUNCATED) {
                    // Send a valid redrive document with incomplete HTTP framing.
                    byte[] bytes = JSON.writeValueAsBytes(answer);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length + 512);
                    exchange.getResponseBody().write(bytes);
                    exchange.getResponseBody().flush();
                    return;
                }
                if (outcome == Outcome.RELAY_STALLED) {
                    // HTTP 200 with a valid Content-Type, but only the opening bytes of the
                    // internal redrive document arrive before the relay blocks.
                    byte[] bytes = JSON.writeValueAsBytes(answer);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes, 0, 16);
                    exchange.getResponseBody().flush();
                    stalled.countDown();
                    try {
                        release.await(12, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finished.countDown();
                    }
                    return;
                }
                write(exchange, 200, answer);
            }
        }

        private static String stream(Surface surface) {
            return switch (surface) {
                case CHAT ->
                    """
                        data: {"id":"stream","object":"chat.completion.chunk","model":"actual-model","created":1,"choices":[{"index":0,"delta":{"role":"assistant","content":"streamed answer"},"finish_reason":null}]}

                        data: {"id":"stream","object":"chat.completion.chunk","model":"actual-model","created":1,"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                        data: [DONE]

                        """;
                case MESSAGES ->
                    """
                        data: {"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"actual-model","content":[],"stop_reason":null,"usage":{"input_tokens":5,"output_tokens":0}}}

                        data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                        data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"streamed answer"}}

                        data: {"type":"content_block_stop","index":0}

                        data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}

                        data: {"type":"message_stop"}

                        """;
                case RESPONSES ->
                    """
                        data: {"type":"response.created","sequence_number":0,"response":{"id":"resp_1","object":"response","created_at":1,"model":"actual-model","status":"in_progress","output":[]}}

                        data: {"type":"response.output_item.added","sequence_number":1,"output_index":0,"item":{"id":"msg_1","type":"message","role":"assistant","status":"in_progress","content":[]}}

                        data: {"type":"response.content_part.added","sequence_number":2,"output_index":0,"item_id":"msg_1","content_index":0,"part":{"type":"output_text","text":"","annotations":[]}}

                        data: {"type":"response.output_text.delta","sequence_number":3,"output_index":0,"item_id":"msg_1","content_index":0,"delta":"streamed answer"}

                        data: {"type":"response.output_text.done","sequence_number":4,"output_index":0,"item_id":"msg_1","content_index":0,"text":"streamed answer"}

                        data: {"type":"response.content_part.done","sequence_number":5,"output_index":0,"item_id":"msg_1","content_index":0,"part":{"type":"output_text","text":"streamed answer","annotations":[]}}

                        data: {"type":"response.output_item.done","sequence_number":6,"output_index":0,"item":{"id":"msg_1","type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"streamed answer","annotations":[]}]}}

                        data: {"type":"response.completed","sequence_number":7,"response":{"id":"resp_1","object":"response","created_at":1,"model":"actual-model","status":"completed","output":[{"id":"msg_1","type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"streamed answer","annotations":[]}]}],"usage":{"input_tokens":5,"output_tokens":3,"total_tokens":8}}}

                        """;
            };
        }

        private void infer(HttpExchange exchange) throws IOException {
            var surface = provider;
            try (exchange) {
                var request = read(exchange);
                sent.add(request);
                affinity.add(
                        exchange.getRequestHeaders().getFirst(AFFINITY) == null
                                ? ""
                                : exchange.getRequestHeaders().getFirst(AFFINITY));
                String auth = exchange.getRequestHeaders()
                        .getFirst(surface == Surface.MESSAGES ? "x-api-key" : "Authorization");
                providerCredentials.add(auth == null ? "" : auth.replaceFirst("^Bearer ", ""));
                if (request.path("stream").asBoolean(false)) {
                    byte[] events = stream(surface).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, events.length);
                    exchange.getResponseBody().write(events);
                    return;
                }
                int round = sent.size() - 1;
                if (outcome == Outcome.AFFINITY) round %= 2;
                if (outcome == Outcome.SLOW_CONTINUATION_HEADERS && round == 1
                        || outcome == Outcome.SLOW_INITIAL_BODY && round == 0) {
                    if (outcome == Outcome.SLOW_INITIAL_BODY) {
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, 0);
                        exchange.getResponseBody()
                                .write("{\"id\":\"unfinished provider".getBytes(StandardCharsets.UTF_8));
                        exchange.getResponseBody().flush();
                    }
                    try {
                        hold();
                    } finally {
                        finished.countDown();
                    }
                    return;
                }
                if (outcome == Outcome.INITIAL_THROTTLE && round == 0
                        || outcome == Outcome.ACCOUNT_THROTTLED && round == 1) {
                    exchange.getResponseHeaders().set("Retry-After", "45");
                    var error = JSON.createObjectNode();
                    var detail = error.putObject("error").put("message", PRIVATE_THROTTLE_DETAIL);
                    if (surface == Surface.MESSAGES) {
                        error.put("type", "error");
                        detail.put("type", "rate_limit_error");
                    } else detail.put("code", "insufficient_quota");
                    write(exchange, 429, error);
                    return;
                }
                boolean withRetrieval = request.path("tools").toString().contains(RETRIEVE)
                        && (round == 0 || outcome == Outcome.ROUND_LIMIT);
                boolean mixed = outcome == Outcome.MIXED_TOOLS || outcome == Outcome.FORGED_RELAY;
                boolean withToolCall = withRetrieval || outcome == Outcome.APPLICATION_TOOL || mixed;
                var response = JSON.createObjectNode().put("id", "out-" + round).put("model", "actual-model");
                switch (surface) {
                    case CHAT -> {
                        response.put("object", "chat.completion").put("created", 1);
                        var choice = response.putArray("choices")
                                .addObject()
                                .put("index", 0)
                                .put("finish_reason", withToolCall ? "tool_calls" : "stop");
                        var message = choice.putObject("message").put("role", "assistant");
                        if (withRetrieval && mixed)
                            message.put("reasoning_content", PROVIDER_REASONING).put("vendor", "private vendor field");
                        if (withToolCall)
                            message.putNull("content").putArray("tool_calls").add(call(surface, round, withRetrieval));
                        else message.put("content", "final answer");
                    }
                    case MESSAGES -> {
                        response.put("type", "message")
                                .put("role", "assistant")
                                .putNull("stop_sequence")
                                .put("stop_reason", withToolCall ? "tool_use" : "end_turn");
                        var content = response.putArray("content");
                        if (withRetrieval)
                            content.addObject().put("type", "text").put("text", "provider text");
                        if (withToolCall) content.add(call(surface, round, withRetrieval));
                        else content.addObject().put("type", "text").put("text", "final answer");
                    }
                    case RESPONSES -> {
                        response.put("object", "response").put("created_at", 1).put("status", "completed");
                        var output = response.putArray("output");
                        if (withToolCall) output.add(call(surface, round, withRetrieval));
                        else
                            output.addObject()
                                    .put("id", "msg-final")
                                    .put("type", "message")
                                    .put("role", "assistant")
                                    .put("status", "completed")
                                    .putArray("content")
                                    .addObject()
                                    .put("type", "output_text")
                                    .put("text", "final answer")
                                    .putArray("annotations");
                    }
                }
                if (mixed) {
                    var calls = (ArrayNode) response.at(
                            switch (surface) {
                                case MESSAGES -> "/content";
                                case RESPONSES -> "/output";
                                case CHAT -> "/choices/0/message/tool_calls";
                            });
                    if (withRetrieval) {
                        var app = call(surface, round, false).put("id", "deferred-app");
                        if (surface == Surface.RESPONSES) app.put("call_id", "deferred-r" + round);
                        calls.add(app);
                    } else ((ObjectNode) calls.get(0)).put("id", "final-app");
                }
                int output = withRetrieval ? 3 : 7;
                var usage = response.putObject("usage")
                        .put(surface == Surface.CHAT ? "prompt_tokens" : "input_tokens", 17)
                        .put(surface.outputTokens, output);
                if (surface != Surface.MESSAGES) usage.put("total_tokens", 17 + output);
                if (outcome == Outcome.TOTALS) {
                    String input = surface == Surface.CHAT ? "prompt_tokens" : "input_tokens";
                    int prompt = withRetrieval ? 17 : 37;
                    usage.put(input, prompt);
                    if (surface == Surface.MESSAGES) {
                        usage.put("cache_read_input_tokens", 4)
                                .put("cache_creation_input_tokens", withRetrieval ? 5 : 7)
                                .putObject("cache_creation")
                                .put(withRetrieval ? "prior_detail" : "final_detail", "preserved")
                                .put("ephemeral_5m_input_tokens", withRetrieval ? 5 : 0)
                                .put("ephemeral_1h_input_tokens", withRetrieval ? 0 : 7);
                    } else {
                        usage.put("total_tokens", prompt + output);
                        usage.putObject(input + "_details")
                                .put("cached_tokens", 4)
                                .put("cache_write_tokens", 6);
                        usage.putObject(surface.outputTokens + "_details").put("reasoning_tokens", 2);
                    }
                }
                if (outcome == Outcome.NO_INITIAL_USAGE && withRetrieval
                        || outcome == Outcome.NO_FINAL_USAGE && !withRetrieval) response.remove("usage");
                if (outcome == Outcome.ESTIMATE_FIRST
                        || outcome == Outcome.ESTIMATE_LAST
                        || outcome == Outcome.ESTIMATE_PARTIAL_FIRST
                        || outcome == Outcome.ESTIMATE_PARTIAL_LAST) {
                    boolean first = outcome == Outcome.ESTIMATE_FIRST || outcome == Outcome.ESTIMATE_PARTIAL_FIRST;
                    boolean partial =
                            outcome == Outcome.ESTIMATE_PARTIAL_FIRST || outcome == Outcome.ESTIMATE_PARTIAL_LAST;
                    if (withRetrieval == first) {
                        if (partial) response.putObject("usage").put(surface.outputTokens, 0);
                        else response.remove("usage");
                    } else if (!withRetrieval) {
                        usage.put(surface == Surface.CHAT ? "prompt_tokens" : "input_tokens", 37);
                        if (surface != Surface.MESSAGES) usage.put("total_tokens", 44);
                    }
                }
                if (outcome == Outcome.EMPTY_ZERO_LAST && !withRetrieval) {
                    ((ObjectNode) response.at("/choices/0/message")).put("content", "");
                    response.putObject("usage").put("completion_tokens", 0);
                }
                if (outcome == Outcome.DERIVE_TOTAL) {
                    usage.put(surface == Surface.CHAT ? "prompt_tokens" : "input_tokens", withRetrieval ? 17 : 37);
                    usage.remove("total_tokens");
                }
                if (invalidUsage != null) response.set("usage", invalidUsage);
                write(exchange, 200, response);
            }
        }

        @Override
        public void close() {
            release.countDown();
            server.stop(0);
        }
    }

    private static ObjectNode call(Surface surface, int round, boolean retrieval) {
        String name = retrieval ? RETRIEVE : APPLICATION_TOOL;
        var args = JSON.createObjectNode();
        if (retrieval) args.put("hash", HASH);
        return switch (surface) {
            case CHAT -> {
                var call = JSON.createObjectNode().put("id", "r" + round).put("type", "function");
                call.putObject("function").put("name", name).put("arguments", args.toString());
                yield call;
            }
            case MESSAGES ->
                JSON.createObjectNode()
                        .put("id", "r" + round)
                        .put("type", "tool_use")
                        .put("name", name)
                        .set("input", args);
            case RESPONSES ->
                JSON.createObjectNode()
                        .put("id", "fc-" + round)
                        .put("type", "function_call")
                        .put("status", "completed")
                        .put("call_id", "r" + round)
                        .put("name", name)
                        .put("arguments", args.toString());
        };
    }

    private static ObjectNode tool(String name, Surface surface) {
        var tool = JSON.createObjectNode();
        var inner =
                switch (surface) {
                    case CHAT -> tool.put("type", "function").putObject("function");
                    case MESSAGES -> tool;
                    case RESPONSES -> tool.put("type", "function");
                };
        inner.put("name", name)
                .putObject(surface == Surface.MESSAGES ? "input_schema" : "parameters")
                .put("type", "object");
        return tool;
    }

    private static ObjectNode read(HttpExchange exchange) throws IOException {
        return (ObjectNode) JSON.readTree(exchange.getRequestBody().readAllBytes());
    }

    private static void write(HttpExchange exchange, int status, ObjectNode body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
