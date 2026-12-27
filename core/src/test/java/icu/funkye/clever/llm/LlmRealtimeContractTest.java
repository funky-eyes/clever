package icu.funkye.clever.llm;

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
import icu.funkye.clever.persistence.JdbcStoreContext;
import icu.funkye.clever.persistence.LlmJdbcModule;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.WebSocketEndpoint;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.Http1WebSocketUpgradeTest;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.LlmRealtimeSocketTest.take;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmRealtimeContractTest {
    private static final LocalJwtService JWT = new LocalJwtService(Optional.of("fixture-only-realtime-caller-auth"));
    private static final Duration MINUTE = Duration.ofMinutes(1);

    @Test
    void dialsAzureGaAndDatedRealtimeUsingTheProviderApiKey() throws Exception {
        var endpoints = Map.of(
                "?api-version=v1", "/openai/v1/realtime?model=supplier",
                "?api-version=2025-04-01-preview",
                        "/openai/realtime?api-version=2025-04-01-preview&deployment=supplier",
                "", "/openai/realtime?api-version=2024-10-01-preview&deployment=supplier");
        for (var entry : endpoints.entrySet()) {
            try (var fixture = new Fixture(MINUTE, MINUTE, entry.getKey(), LlmRealtimeSocketTest.SECRET, null, 1)) {
                var session = fixture.connect(new Peer());
                var handshake = take(fixture.supplier.opened);
                assertThat(handshake.requestUri()).isEqualTo(entry.getValue());
                assertThat(handshake.requestHeaders().getAll("api-key")).containsExactly(LlmRealtimeSocketTest.SECRET);
                assertThat(handshake.requestHeaders().getAll("Authorization")).isEmpty();
                assertThat(handshake.requestHeaders().getAll("Cookie")).isEmpty();
                assertThat(handshake.requestHeaders().getAll("OpenAI-Beta")).isEmpty();
                assertThat(handshake.requestHeaders().getAll("Sec-WebSocket-Protocol"))
                        .isEmpty();
                session.close(1000, "");
                take(fixture.supplier.disconnected);
            }
        }
    }

    @Test
    void exchangesAzureEntraCredentialAndRechecksBeforeOpeningTheWebSocket() throws Exception {
        var forms = new LinkedBlockingQueue<String>();
        var beforeReply = new AtomicReference<Runnable>();
        var service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        service.createContext("/00000000-0000-0000-0000-000000000001/oauth2/v2.0/token", exchange -> {
            try (exchange) {
                forms.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                Runnable change = beforeReply.getAndSet(null);
                if (change != null) change.run();
                byte[] token = "{\"token_type\":\"Bearer\",\"access_token\":\"exchanged\",\"expires_in\":600}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, token.length);
                exchange.getResponseBody().write(token);
            }
        });
        service.start();
        URI authority = URI.create("http://127.0.0.1:" + service.getAddress().getPort());
        String secret =
                """
                {"tenant_id":"00000000-0000-0000-0000-000000000001","client_id":"00000000-0000-0000-0000-000000000002","client_secret":"fixture-secret"}
                """;
        try (var fixture = new Fixture(MINUTE, MINUTE, "?api-version=v1", secret, authority, 2)) {
            var session = fixture.connect(new Peer());
            var handshake = take(fixture.supplier.opened);
            assertThat(take(forms))
                    .contains("scope=https%3A%2F%2Fai.azure.com%2F.default", "client_secret=fixture-secret");
            assertThat(handshake.requestHeaders().getAll("Authorization")).containsExactly("Bearer exchanged");
            assertThat(handshake.requestHeaders().getAll("api-key")).isEmpty();
            session.close(1000, "");
            take(fixture.supplier.disconnected);
            fixture.settled();
            beforeReply.set(() -> {
                try {
                    fixture.tokens.revoke(
                            fixture.token.jti(),
                            fixture.token.subject(),
                            false,
                            Instant.now().getEpochSecond());
                } catch (Exception error) {
                    throw new IllegalStateException(error);
                }
            });
            var denied = fixture.realtime.open(request(fixture.bearer, "model=alias"), new Peer());
            assertThat(denied.rejection().status()).isEqualTo(401);
            assertThat(forms).hasSize(1);
            assertThat(fixture.supplier.opened).isEmpty();
        } finally {
            service.stop(0);
        }
    }

    @Test
    void gatesAdmissionAndSettlesMeasuredUsageOnceAcrossRealUpstreamFrames() throws Exception {
        try (var fixture = new Fixture(Duration.ofMinutes(1), Duration.ofMinutes(1))) {
            var peer = new Peer();
            var unauthorized = fixture.realtime
                    .open(request("bad-bearer", "model=alias"), peer)
                    .rejection();
            assertThat(unauthorized.status()).isEqualTo(401);
            assertThat(unauthorized.headers())
                    .containsEntry("www-authenticate", "Bearer")
                    .containsEntry("cache-control", "no-store");
            assertThat(fixture.realtime
                            .open(request(fixture.bearer, "model=alias&call_id=other"), peer)
                            .rejection()
                            .status())
                    .isEqualTo(400);
            assertThat(fixture.realtime
                            .open(request(fixture.bearer, "model=hidden"), peer)
                            .rejection()
                            .status())
                    .isEqualTo(403);
            assertThat(fixture.realtime
                            .open(request(fixture.bearer, "model=chat"), peer)
                            .rejection()
                            .status())
                    .isEqualTo(403);
            assertThat(fixture.supplier.opened).isEmpty();

            var session = fixture.connect(peer);
            var handshake = take(fixture.supplier.opened);
            assertThat(handshake.requestUri()).isEqualTo("/v1/realtime?model=supplier");
            assertThat(handshake.requestHeaders().getAll("Authorization"))
                    .containsExactly("Bearer " + LlmRealtimeSocketTest.SECRET);
            assertThat(handshake.requestHeaders().getAll("Cookie")).isEmpty();
            assertThat(handshake.requestHeaders().getAll("OpenAI-Beta")).isEmpty();
            assertThat(handshake.requestHeaders().getAll("Sec-WebSocket-Protocol"))
                    .isEmpty();
            assertThat(peer.inbound).isEmpty();
            assertThat(fixture.realtime
                            .open(request(fixture.bearer, "model=alias"), new Peer())
                            .rejection()
                            .status())
                    .isEqualTo(429);
            session.connected();
            assertThat(take(peer.inbound)).contains("\"model\":\"alias\"");

            session.text("{\"type\":\"session.update\",\"session\":{\"model\":\"alias\"}}")
                    .toCompletableFuture()
                    .get(3, TimeUnit.SECONDS);
            assertThat(take(fixture.supplier.inbound)).contains("\"model\":\"supplier\"");
            String audio = "{\"type\":\"input_audio_buffer.append\",\"audio\":\"AQD/fw==\"}";
            session.text(audio).toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertThat(take(fixture.supplier.inbound)).isEqualTo(audio);
            String output = "{\"type\":\"response.output_audio.delta\",\"delta\":\"AQD/fw==\"}";
            fixture.supplier.send(new TextWebSocketFrame(output));
            assertThat(take(peer.inbound)).isEqualTo(output);
            String done =
                    """
                    {"type":"response.done","response":{"id":"resp_1","usage":{"input_tokens":3,
                    "output_tokens":2,"total_tokens":5,"input_token_details":{"cached_tokens":1}}}}
                    """;
            for (int replay = 0; replay < 2; replay++) {
                fixture.supplier.send(new TextWebSocketFrame(done));
                assertThat(take(peer.inbound)).isEqualTo(done);
            }
            String transcription =
                    """
                    {"type":"conversation.item.input_audio_transcription.completed","event_id":"evt_1",
                    "item_id":"audio_1","content_index":0,"transcript":"hello world",
                    "usage":{"type":"tokens","input_tokens":8,"output_tokens":3,"total_tokens":11}}
                    """;
            for (int replay = 0; replay < 2; replay++) {
                fixture.supplier.send(new TextWebSocketFrame(transcription));
                assertThat(take(peer.inbound)).isEqualTo(transcription);
            }
            session.close(1000, "");
            take(fixture.supplier.disconnected);
            var usage = fixture.settled();
            assertThat(usage.succeeded()).isEqualTo(1);
            assertThat(usage.requests()).isEqualTo(1);
            assertThat(usage.reported()).isEqualTo(1);
            assertThat(usage.total()).isEqualByComparingTo("16");
            assertThat(usage.cached()).isEqualByComparingTo("1");
        }
    }

    @ParameterizedTest(name = "provider close {0} maps to {1}")
    @CsvSource({"-1,1000", "1000,1000", "1001,1000", "1008,1011", "3000,3000", "4001,4001", "4999,4999", "5000,1011"})
    void preservesProviderCloseCodeAndSettlesUsageWithoutForwardingTheReason(int code, int expected) throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE)) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            take(fixture.supplier.opened);
            session.connected();
            take(peer.inbound);

            String done =
                    """
                    {"type":"response.done","response":{"id":"resp_final","usage":
                    {"input_tokens":3,"output_tokens":2,"total_tokens":5}}}
                    """;
            fixture.supplier.send(new TextWebSocketFrame(done));
            assertThat(take(peer.inbound)).isEqualTo(done);
            // A close without a status has no payload. Netty reports it as -1 on receipt.
            fixture.supplier.send(
                    code == -1
                            ? new CloseWebSocketFrame()
                            : new CloseWebSocketFrame(code, "private fixture close detail"));

            assertThat(take(peer.closed)).isEqualTo(expected);
            assertThat(peer.closeReason.get()).isEqualTo("Realtime upstream closed");
            take(fixture.supplier.disconnected);
            assertThat(peer.inbound).isEmpty();
            var usage = fixture.settled();
            assertThat(usage.requests()).isOne();
            assertThat(usage.attempts()).isOne();
            assertThat(usage.succeeded()).isEqualTo(expected == 1000 ? 1 : 0);
            assertThat(usage.upstreamErrors()).isEqualTo(expected == 1000 ? 0 : 1);
            assertThat(usage.total()).isEqualByComparingTo("5");
        }
    }

    @Test
    void sendsOnlyTheExplicitBetaOptInWithTheProviderCredential() throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE)) {
            var peer = new Peer();
            var result = fixture.realtime.open(
                    request(fixture.bearer, "model=alias")
                            .withHeaders(Map.of(
                                    "authorization", List.of("Bearer " + fixture.bearer),
                                    "openai-beta", List.of("realtime=v1"))),
                    peer);
            assertThat(result.rejection()).isNull();
            var headers = take(fixture.supplier.opened).requestHeaders();
            assertThat(headers.getAll("OpenAI-Beta")).containsExactly("realtime=v1");
            assertThat(headers.getAll("Authorization")).containsExactly("Bearer " + LlmRealtimeSocketTest.SECRET);
            assertThat(headers.getAll("Sec-WebSocket-Protocol")).isEmpty();
            result.session().close(1000, "");
        }
    }

    @Test
    void rechecksRevokedGrantBeforeAPricedEventAndRejectsFutureUpgrades() throws Exception {
        // Leave a slot for authorization while the first session releases its own slot asynchronously.
        try (var fixture = new Fixture(MINUTE, MINUTE, 2)) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            take(fixture.supplier.opened);
            session.connected();
            take(peer.inbound);
            assertThat(fixture.tokens.revoke(
                            fixture.token.jti(),
                            fixture.token.subject(),
                            false,
                            Instant.now().getEpochSecond()))
                    .isTrue();
            assertThatThrownBy(() -> session.text("{\"type\":\"response.create\"}")
                            .toCompletableFuture()
                            .get(3, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IOException.class);
            assertThat(take(peer.closed)).isEqualTo(1008);
            take(fixture.supplier.disconnected);
            assertThat(fixture.supplier.inbound).isEmpty();
            assertThat(fixture.settled().clientClosed()).isEqualTo(1);
            assertThat(fixture.realtime
                            .open(request(fixture.bearer, "model=alias"), new Peer())
                            .rejection()
                            .status())
                    .isEqualTo(401);
            assertThat(fixture.supplier.opened).isEmpty();
        }
    }

    @Test
    void settlesAHeldUsageEventOnceWhenTheGrantIsRevokedBeforeDownstreamDeliveryCompletes() throws Exception {
        String done =
                """
                {"type":"response.done","response":{"id":"resp_held","usage":
                {"input_tokens":3,"output_tokens":2,"total_tokens":5}}}
                """;
        var held = new CompletableFuture<Void>();
        try (var fixture = new Fixture(MINUTE, MINUTE, 2)) {
            var peer = new Peer();
            try {
                var session = fixture.connect(peer);
                take(fixture.supplier.opened);
                session.connected();
                assertThat(take(peer.inbound)).contains("session.created");

                peer.nextDelivery.set(held);
                fixture.supplier.send(new TextWebSocketFrame(done));
                assertThat(take(peer.inbound)).isEqualTo(done);
                assertThat(peer.nextDelivery).hasValue(null);
                assertThat(held).isNotDone();
                assertThat(fixture.tokens.revoke(
                                fixture.token.jti(),
                                fixture.token.subject(),
                                false,
                                Instant.now().getEpochSecond()))
                        .isTrue();
                assertThat(peer.closed.poll(10, TimeUnit.SECONDS)).isEqualTo(1008);
                assertThat(peer.closeReason).hasValue("Realtime grant no longer valid");
                take(fixture.supplier.disconnected);

                assertThat(held.completeExceptionally(new IOException("downstream write failed")))
                        .isTrue();
                var usage = fixture.settled();
                assertThat(usage.requests()).isOne();
                assertThat(usage.attempts()).isOne();
                assertThat(usage.total()).isEqualByComparingTo("5");
                assertThat(usage.clientClosed()).isOne();
                assertThat(usage.upstreamErrors()).isZero();
                assertThat(usage.succeeded()).isZero();
                assertThat(peer.closed).isEmpty();
                assertThat(peer.inbound).isEmpty();
            } finally {
                held.completeExceptionally(new IOException("fixture cleanup"));
            }
        }
    }

    @Test
    void closesARealtimeSessionBeforeItsNextUpstreamFrameWhenTheModelSourcePolicyChanges() throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE, 2)) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            take(fixture.supplier.opened);
            session.connected();
            take(peer.inbound);
            try (var connection = fixture.db.getConnection();
                    var write = connection.prepareStatement("UPDATE clever_llm_model SET allowed_cidrs=? WHERE id=?")) {
                write.setString(1, "[\"10.0.0.0/8\"]");
                write.setString(2, fixture.model.id());
                assertThat(write.executeUpdate()).isOne();
            }
            assertThatThrownBy(() -> session.text("{\"type\":\"response.create\"}")
                            .toCompletableFuture()
                            .get(3, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IOException.class);
            assertThat(take(peer.closed)).isEqualTo(1008);
            take(fixture.supplier.disconnected);
            assertThat(fixture.supplier.inbound).isEmpty();
            assertThat(fixture.realtime
                            .open(request(fixture.bearer, "model=alias"), new Peer())
                            .rejection()
                            .status())
                    .isEqualTo(403);
            assertThat(fixture.supplier.opened).isEmpty();
        }
    }

    @Test
    void modelConcurrencyBlocksOnlyTheExtraRealtimeUpgradeUntilSettlement() throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE, 2)) {
            fixture.quotas.replace(
                    fixture.team,
                    LlmQuotaStore.Scope.MODEL,
                    fixture.model.id(),
                    0,
                    new LlmQuotaStore.Limits(null, 1L, null, null));
            var first = new Peer();
            var active = fixture.connect(first);
            take(fixture.supplier.opened);
            active.connected();
            take(first.inbound);

            var refusal = fixture.realtime
                    .open(request(fixture.bearer, "model=alias"), new Peer())
                    .rejection();
            assertThat(refusal.status()).isEqualTo(429);
            assertThat(refusal.headers())
                    .containsEntry("x-ratelimit-scope", "concurrency")
                    .containsEntry("x-ratelimit-limit", "1")
                    .containsEntry("x-ratelimit-remaining", "0")
                    .containsEntry("cache-control", "no-store");
            assertThat(new String(refusal.body(), StandardCharsets.UTF_8))
                    .contains("quota_exceeded")
                    .doesNotContain(fixture.bearer, LlmRealtimeSocketTest.SECRET, fixture.model.id());
            assertThat(fixture.supplier.opened).isEmpty();
            assertThat(fixture.aggregate().pending()).isOne();
            active.close(1000, "");
            take(fixture.supplier.disconnected);
            assertThat(fixture.settled().requests()).isOne();

            var next = new Peer();
            var resumed = fixture.connect(next);
            take(fixture.supplier.opened);
            resumed.connected();
            take(next.inbound);
            resumed.close(1000, "");
            take(fixture.supplier.disconnected);
            assertThat(fixture.settled().requests()).isEqualTo(2);
        }
    }

    @Test
    void funAsrTargetConcurrencyRejectsTheNewTaskAndPreservesTheActiveOne() throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE, null, LlmRealtimeSocketTest.SECRET, null, 2, true)) {
            fixture.quotas.replace(
                    fixture.team,
                    LlmQuotaStore.Scope.TARGET,
                    fixture.model.providerId(),
                    0,
                    new LlmQuotaStore.Limits(null, 1L, null, null));
            var first = new Peer();
            var active =
                    fixture.realtime.open(funAsrRequest(fixture.bearer), first).session();
            active.connected();
            String id = UUID.randomUUID().toString();
            runFunAsr(fixture, active, first, id);

            assertFunAsrAdmissionRejected(fixture);
            assertThat(fixture.aggregate().pending()).isOne();
            active.text(finishFunAsr(id)).toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertThat(take(fixture.supplier.inbound)).isEqualTo(finishFunAsr(id));
            relayFunAsr(fixture, first, id, "task-finished", "2.5");
            take(fixture.supplier.disconnected);
            var settled = fixture.settled();
            assertThat(settled.requests()).isOne();
            assertThat(settled.succeeded()).isOne();
            assertThat(settled.audioDurationMillis()).isEqualByComparingTo("2500");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsAnUnaffordableHoldBeforeTheProviderHandshake(boolean funAsr) throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE, null, LlmRealtimeSocketTest.SECRET, null, 1, funAsr)) {
            var spend = fixture.usage.spend();
            var currency = LlmSpendStore.Currency.USD;
            spend.replacePricing(
                    fixture.model.providerId(),
                    fixture.model.providerModel(),
                    0,
                    new LlmSpendStore.Price(
                            currency,
                            funAsr ? BigDecimal.ZERO : BigDecimal.ONE,
                            null,
                            BigDecimal.ZERO,
                            BigDecimal.ONE,
                            funAsr ? BigDecimal.ONE : null));
            spend.replaceBudget(fixture.team, new LlmSpendStore.Budget(0, currency, new BigDecimal("0.50")));
            if (funAsr) {
                assertFunAsrAdmissionRejected(fixture);
            } else {
                var rejection = fixture.realtime
                        .open(request(fixture.bearer, "model=alias"), new Peer())
                        .rejection();
                assertThat(rejection.status()).isEqualTo(429);
                assertThat(rejection.headers())
                        .containsEntry("cache-control", "no-store")
                        .containsEntry("x-clever-budget-period", "day")
                        .containsKey("retry-after");
                assertThat(new String(rejection.body(), StandardCharsets.UTF_8))
                        .contains("spend_exceeded")
                        .doesNotContain(fixture.bearer, LlmRealtimeSocketTest.SECRET, fixture.model.id());
                assertThat(fixture.supplier.opened).isEmpty();
            }
            assertThat(fixture.aggregate().requests()).isZero();
            assertThat(spend.totals(fixture.team, null, null, null)).isEmpty();
        }
    }

    @Test
    void funAsrChecksTheCurrentProviderBudgetForTheNextTaskOnTheSameConnection() throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE, null, LlmRealtimeSocketTest.SECRET, null, 1, true)) {
            var spend = fixture.usage.spend();
            var currency = LlmSpendStore.Currency.USD;
            spend.replacePricing(
                    fixture.model.providerId(),
                    fixture.model.providerModel(),
                    0,
                    new LlmSpendStore.Price(
                            currency, BigDecimal.ZERO, null, BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.01")));
            var peer = new Peer();
            var session =
                    fixture.realtime.open(funAsrRequest(fixture.bearer), peer).session();
            session.connected();
            String id = UUID.randomUUID().toString();
            runFunAsr(fixture, session, peer, id);
            session.text(finishFunAsr(id)).toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertThat(take(fixture.supplier.inbound)).isEqualTo(finishFunAsr(id));
            relayFunAsr(fixture, peer, id, "task-finished", "2");
            take(fixture.supplier.disconnected);
            assertThat(fixture.settled().succeeded()).isOne();

            spend.replaceScopedBudget(
                    fixture.team,
                    LlmSpendStore.Scope.PROVIDER,
                    fixture.model.providerId(),
                    new LlmSpendStore.ScopedBudget(
                            0, currency, new BigDecimal("0.50"), LlmSpendStore.Enforcement.BLOCK, List.of()));
            assertFunAsrTaskRejected(fixture, session, peer);
            assertThat(fixture.aggregate().requests()).isOne();
            assertThat(spend.totals(fixture.team, null, null, null))
                    .singleElement()
                    .satisfies(totals -> {
                        assertThat(totals.estimated()).isEqualByComparingTo("0.02");
                        assertThat(totals.held()).isZero();
                    });
        }
    }

    private static void assertFunAsrAdmissionRejected(Fixture fixture) throws Exception {
        var peer = new Peer();
        var upgrade = fixture.realtime.open(funAsrRequest(fixture.bearer), peer);
        assertThat(upgrade.rejection()).isNull();
        upgrade.session().connected();
        assertFunAsrTaskRejected(fixture, upgrade.session(), peer);
    }

    private static void assertFunAsrTaskRejected(Fixture fixture, WebSocketEndpoint.Session session, Peer peer)
            throws Exception {
        assertThat(fixture.supplier.opened).isEmpty();
        String id = UUID.randomUUID().toString();
        session.text(startFunAsr(id)).toCompletableFuture().get(3, TimeUnit.SECONDS);
        assertThat(take(peer.inbound))
                .contains(id, "task-failed", "quota_exceeded")
                .doesNotContain(fixture.bearer, LlmRealtimeSocketTest.SECRET, fixture.model.id());
        assertThat(take(peer.closed)).isEqualTo(1008);
        assertThat(fixture.supplier.opened).isEmpty();
        assertThat(fixture.supplier.inbound).isEmpty();
    }

    @Test
    void relaysSequentialFunAsrTasksAndSettlesOnlyProviderReportedAudioDuration() throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE, null, LlmRealtimeSocketTest.SECRET, null, 1, true)) {
            var spend = fixture.usage.spend();
            spend.replacePricing(
                    fixture.model.providerId(),
                    fixture.model.providerModel(),
                    0,
                    new LlmSpendStore.Price(
                            LlmSpendStore.Currency.USD,
                            BigDecimal.ZERO,
                            null,
                            BigDecimal.ZERO,
                            new BigDecimal("0.001"),
                            new BigDecimal("0.00009")));
            fixture.quotas.replace(
                    fixture.team,
                    LlmQuotaStore.Scope.MODEL,
                    fixture.model.id(),
                    0,
                    new LlmQuotaStore.Limits(null, null, 1L, 1L));
            var peer = new Peer();
            assertThat(fixture.realtime
                            .open(funAsrRequest("invalid"), peer)
                            .rejection()
                            .status())
                    .isEqualTo(401);
            var result = fixture.realtime.open(funAsrRequest(fixture.bearer), peer);
            assertThat(result.rejection()).isNull();
            assertThat(fixture.supplier.opened).isEmpty();
            var session = result.session();
            session.connected();

            String first = UUID.randomUUID().toString();
            var started = runFunAsr(fixture, session, peer, first);
            assertThat(started).contains("\"model\":\"supplier\"").doesNotContain("\"model\":\"alias\"");
            byte[] pcm = new byte[] {1, 2, 3, 4};
            session.binary(pcm).toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertThat(take(fixture.supplier.binary)).containsExactly(pcm);
            relayFunAsr(fixture, peer, first, "result-generated", "2.75");
            relayFunAsr(fixture, peer, first, "result-generated", "1.75");
            session.text(finishFunAsr(first)).toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertThat(take(fixture.supplier.inbound)).isEqualTo(finishFunAsr(first));
            relayFunAsr(fixture, peer, first, "task-finished", "4.25");
            take(fixture.supplier.disconnected);

            String second = UUID.randomUUID().toString().replace("-", "");
            runFunAsr(fixture, session, peer, second);
            relayFunAsr(fixture, peer, second, "result-generated", "2.5");
            session.close(1000, "");
            take(fixture.supplier.disconnected);
            var usage = fixture.settled();
            assertThat(usage.requests()).isEqualTo(2);
            assertThat(usage.succeeded()).isEqualTo(1);
            assertThat(usage.incomplete()).isEqualTo(1);
            assertThat(usage.audioDurationMillis()).isEqualByComparingTo("6750");
            assertThat(usage.total()).isNull();
            assertThat(spend.totals(fixture.team, null, null, null))
                    .singleElement()
                    .satisfies(totals -> {
                        assertThat(totals.estimated()).isEqualByComparingTo("0.0006075");
                        assertThat(totals.held()).isZero();
                        assertThat(totals.uncertain()).isZero();
                    });
        }
    }

    @ParameterizedTest
    @CsvSource({
        "2.75,1.75,false,2750,5.50",
        "2.75,2.75,false,2750,5.50",
        "2.75,,false,2750,5.50",
        "2.75,1.75,true,2750,5.50",
        ",,true,,",
        ",,false,,"
    })
    void funAsrKeepsTheGreatestCumulativeSecondsAndNeverBillsTheSameTaskTwice(
            String interim, String terminal, boolean failed, Long millis, String amount) throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE, null, LlmRealtimeSocketTest.SECRET, null, 1, true)) {
            var spend = fixture.usage.spend();
            spend.replacePricing(
                    fixture.model.providerId(),
                    fixture.model.providerModel(),
                    0,
                    new LlmSpendStore.Price(
                            LlmSpendStore.Currency.USD,
                            BigDecimal.ZERO,
                            null,
                            BigDecimal.ZERO,
                            BigDecimal.TEN,
                            BigDecimal.valueOf(2)));
            var peer = new Peer();
            var session =
                    fixture.realtime.open(funAsrRequest(fixture.bearer), peer).session();
            session.connected();
            String id = UUID.randomUUID().toString();
            runFunAsr(fixture, session, peer, id);
            byte[] audio = {0, -1, -128, 9};
            session.binary(audio).toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertThat(take(fixture.supplier.binary)).containsExactly(audio);
            if (interim != null) relayFunAsr(fixture, peer, id, "result-generated", interim);
            session.text(finishFunAsr(id)).toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertThat(take(fixture.supplier.inbound)).isEqualTo(finishFunAsr(id));

            String event = failed ? "task-failed" : "task-finished";
            String detail = failed ? ",\"error_code\":\"BadRequest\",\"error_message\":\"fixture-detail\"" : "";
            String report = terminal == null ? "{}" : "{\"usage\":{\"duration\":" + terminal + "}}";
            var frame = "{\"header\":{\"task_id\":\"" + id + "\",\"event\":\"" + event + "\"" + detail
                    + "},\"payload\":" + report + "}";
            fixture.supplier.send(new TextWebSocketFrame(frame));
            String reply = take(peer.inbound);
            if (failed) {
                assertThat(reply).contains(id, "task-failed", "upstream_error").doesNotContain("fixture-detail");
                assertThat(take(peer.closed)).isEqualTo(1011);
            } else {
                assertThat(reply).isEqualTo(frame);
                session.close(1000, "");
            }
            take(fixture.supplier.disconnected);
            var usage = fixture.settled();
            assertThat(usage.requests()).isOne();
            assertThat(usage.attempts()).isOne();
            assertThat(usage.succeeded()).isEqualTo(failed ? 0 : 1);
            assertThat(usage.upstreamErrors()).isEqualTo(failed ? 1 : 0);
            assertThat(usage.total()).isNull();
            if (millis == null) assertThat(usage.audioDurationMillis()).isNull();
            else assertThat(usage.audioDurationMillis()).isEqualByComparingTo(BigDecimal.valueOf(millis));
            assertThat(spend.totals(fixture.team, null, null, null))
                    .singleElement()
                    .satisfies(totals -> {
                        assertThat(totals.estimated()).isEqualByComparingTo(amount == null ? "0" : amount);
                        assertThat(totals.held()).isZero();
                        assertThat(totals.uncertain()).isEqualByComparingTo(amount == null ? "10" : "0");
                    });
        }
    }

    @Test
    void aFunAsrProviderCloseFailsTheSessionAndRetainsTheReportedDuration() throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE, null, LlmRealtimeSocketTest.SECRET, null, 1, true)) {
            var peer = new Peer();
            var session =
                    fixture.realtime.open(funAsrRequest(fixture.bearer), peer).session();
            session.connected();
            String id = UUID.randomUUID().toString();
            runFunAsr(fixture, session, peer, id);
            relayFunAsr(fixture, peer, id, "result-generated", "2.5");
            fixture.supplier.send(new CloseWebSocketFrame(4001, "private fixture close detail"));

            assertThat(take(peer.inbound))
                    .contains(id, "task-failed", "upstream_error")
                    .doesNotContain("private fixture close detail");
            take(fixture.supplier.disconnected);
            assertThat(take(peer.closed)).isEqualTo(1011);
            var usage = fixture.settled();
            assertThat(usage.requests()).isOne();
            assertThat(usage.attempts()).isOne();
            assertThat(usage.upstreamErrors()).isOne();
            assertThat(usage.audioDurationMillis()).isEqualByComparingTo("2500");
            assertThat(usage.total()).isNull();
        }
    }

    @Test
    void revokesFunAsrBeforeTheNextTaskOnAnAlreadyUpgradedConnection() throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE, null, LlmRealtimeSocketTest.SECRET, null, 1, true)) {
            var peer = new Peer();
            var session =
                    fixture.realtime.open(funAsrRequest(fixture.bearer), peer).session();
            session.connected();
            String first = UUID.randomUUID().toString();
            runFunAsr(fixture, session, peer, first);
            session.text(finishFunAsr(first)).toCompletableFuture().get(3, TimeUnit.SECONDS);
            take(fixture.supplier.inbound);
            relayFunAsr(fixture, peer, first, "task-finished", "2");
            take(fixture.supplier.disconnected);
            assertThat(fixture.tokens.revoke(
                            fixture.token.jti(),
                            fixture.token.subject(),
                            false,
                            Instant.now().getEpochSecond()))
                    .isTrue();
            String next = UUID.randomUUID().toString();
            session.text(startFunAsr(next)).toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertThat(take(peer.inbound)).contains(next, "task-failed", "model_access_denied");
            assertThat(take(peer.closed)).isEqualTo(1008);
            assertThat(fixture.supplier.opened).isEmpty();
            assertThat(fixture.settled().requests()).isEqualTo(1);
        }
    }

    @Test
    void rejectsMalformedFunAsrTextBeforeOpeningProvider() throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE, null, LlmRealtimeSocketTest.SECRET, null, 1, true)) {
            var peer = new Peer();
            var session =
                    fixture.realtime.open(funAsrRequest(fixture.bearer), peer).session();
            session.connected();

            // A lone surrogate escape anywhere inside an optional payload field rejects the run-task.
            String malformed = UUID.randomUUID().toString();
            session.text(startFunAsr(malformed)
                            .replace("\"alias\"}", "\"alias\",\"options\":{\"format\":\"\\uD800\"}}"))
                    .toCompletableFuture()
                    .get(3, TimeUnit.SECONDS);
            assertThat(fixture.supplier.opened).isEmpty();
            assertThat(take(peer.inbound))
                    .contains("task-failed", "invalid_request")
                    .doesNotContain(malformed);
            assertThat(take(peer.closed)).isEqualTo(1008);
            assertThat(fixture.supplier.inbound).isEmpty();

            assertThat(fixture.aggregate().requests()).isZero();
        }
    }

    @Test
    void rejectsMalformedFunAsrTranscriptBeforeRelayAndUsage() throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE, null, LlmRealtimeSocketTest.SECRET, null, 1, true)) {
            var peer = new Peer();
            var session =
                    fixture.realtime.open(funAsrRequest(fixture.bearer), peer).session();
            session.connected();
            String id = UUID.randomUUID().toString();
            runFunAsr(fixture, session, peer, id);
            relayFunAsr(fixture, peer, id, "result-generated", "2.5");
            String malformedResult = "{\"header\":{\"event\":\"result-generated\",\"task_id\":\"" + id
                    + "\"},\"payload\":{\"output\":{\"sentence\":{\"text\":\"\\uDC00\"}},\"usage\":{\"duration\":3}}}";
            fixture.supplier.send(new TextWebSocketFrame(malformedResult));
            assertThat(take(peer.inbound))
                    .contains(id, "task-failed", "upstream_error")
                    .doesNotContain("sentence", "\\uDC00", "text");
            assertThat(take(peer.closed)).isEqualTo(1011);
            take(fixture.supplier.disconnected);
            var usage = fixture.settled();
            assertThat(usage.requests()).isOne();
            assertThat(usage.audioDurationMillis()).isEqualByComparingTo("2500");
            assertThat(usage.upstreamErrors()).isOne();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void inspectsDecodedFunAsrCommandsBeforeDialOrFinish(boolean start) throws Exception {
        var verdicts = new LinkedBlockingQueue<LlmChatGuardrails.Event>();
        try (var fixture = new Fixture(true, socketPolicy("fun_asr", "enforce", "input", "team"), verdicts::add)) {
            var peer = new Peer();
            var session =
                    fixture.realtime.open(funAsrRequest(fixture.bearer), peer).session();
            session.connected();
            String id = UUID.randomUUID().toString();
            if (!start) runFunAsr(fixture, session, peer, id);
            String command = (start ? startFunAsr(id) : finishFunAsr(id))
                    .replace("\"payload\":{", "\"payload\":{\"options\":[\"red fl\\u0061g sensitive-command\"],");
            session.text(command).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(fixture.supplier.opened).isEmpty();
            assertThat(fixture.supplier.inbound).isEmpty();
            assertThat(take(peer.inbound))
                    .isEqualTo(
                            "{\"header\":{\"task_id\":\"" + id + "\",\"event\":\"task-failed\","
                                    + "\"error_code\":\"content_filtered\",\"error_message\":\"Content rejected by policy\"},\"payload\":{}}");
            assertThat(take(peer.closed)).isEqualTo(1008);
            assertThat(verdicts)
                    .containsExactly(new LlmChatGuardrails.Event(
                            LlmChatGuardrails.Direction.INPUT,
                            LlmChatGuardrails.Mode.ENFORCE,
                            LlmChatGuardrails.Outcome.BLOCK));
            var usage = fixture.settled();
            assertThat(usage.attempts()).isEqualTo(start ? 0 : 1);
            assertThat(usage.upstreamErrors()).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"repeat", "task_id", "action"})
    void rejectsInvalidFunAsrTransitionsBeforeCheckingCommandContent(String invalid) throws Exception {
        var verdicts = new LinkedBlockingQueue<LlmChatGuardrails.Event>();
        try (var fixture = new Fixture(true, socketPolicy("fun_asr", "enforce", "input", "team"), verdicts::add)) {
            var peer = new Peer();
            var session =
                    fixture.realtime.open(funAsrRequest(fixture.bearer), peer).session();
            session.connected();
            String id = UUID.randomUUID().toString();
            runFunAsr(fixture, session, peer, id);
            if (invalid.equals("repeat")) {
                session.text(finishFunAsr(id)).toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertThat(take(fixture.supplier.inbound)).isEqualTo(finishFunAsr(id));
            }
            String command = finishFunAsr(
                            invalid.equals("task_id") ? UUID.randomUUID().toString() : id)
                    .replace("\"input\":{}", "\"input\":{\"value\":\"red flag private-finish\"}");
            if (invalid.equals("action")) command = command.replace("finish-task", "run-task");
            session.text(command).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(take(peer.inbound))
                    .contains(id, "task-failed", "invalid_request")
                    .doesNotContain("private-finish", "content_filtered");
            assertThat(take(peer.closed)).isEqualTo(1008);
            assertThat(verdicts).isEmpty();
            assertThat(fixture.supplier.inbound).isEmpty();
            assertThat(fixture.settled().attempts()).isOne();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"sentence", "extension"})
    void filtersFunAsrTranscriptAndFallbackOverBothSocketsRetainingDuration(String field) throws Exception {
        var verdicts = new LinkedBlockingQueue<LlmChatGuardrails.Event>();
        try (var fixture = new Fixture(true, socketPolicy("fun_asr", "enforce", "output", "model"), verdicts::add);
                var server = Http1WebSocketUpgradeTest.TcpFixture.http(fixture.realtime);
                var client = HttpClient.newHttpClient()) {
            var events = new ClientEvents();
            var socket = client.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + fixture.bearer)
                    .buildAsync(URI.create(server.origin().replace("http:", "ws:") + LlmFunAsrWire.PATH), events)
                    .get(5, TimeUnit.SECONDS);
            try {
                String id = UUID.randomUUID().toString();
                socket.sendText(startFunAsr(id), true).get(5, TimeUnit.SECONDS);
                take(fixture.supplier.opened);
                assertThat(take(fixture.supplier.inbound)).contains(id, "supplier");
                String started = "{\"header\":{\"event\":\"task-started\",\"task_id\":\"" + id + "\"}}";
                fixture.supplier.send(new TextWebSocketFrame(started));
                assertThat(take(events.text)).isEqualTo(started);
                byte[] audio = {1, 2, 3};
                socket.sendBinary(ByteBuffer.wrap(audio), true).get(5, TimeUnit.SECONDS);
                assertThat(take(fixture.supplier.binary)).isEqualTo(audio);
                String result =
                        """
                        {"header":{"event":"result-generated","task_id":"%s"},
                        "payload":{"output":{"%s":{"text":"%s"}},"usage":{"duration":%s}}}
                        """;
                String safe = result.formatted(id, field, "中文", 1);
                fixture.supplier.send(new TextWebSocketFrame(safe));
                assertThat(take(events.text)).isEqualTo(safe);
                String blocked = result.formatted(id, field, "RED fl\\u0061g private-speech", "2.5");
                int split = blocked.indexOf("fl\\u");
                fixture.supplier.send(new TextWebSocketFrame(false, 0, blocked.substring(0, split)));
                fixture.supplier.send(new ContinuationWebSocketFrame(true, 0, blocked.substring(split)));
                assertThat(take(events.text))
                        .contains(id, "task-failed", "content_filtered")
                        .doesNotContain("RED", "private-speech", fixture.bearer, LlmRealtimeSocketTest.SECRET);
                assertThat(events.closed.get(5, TimeUnit.SECONDS)).isEqualTo(1008);
                take(fixture.supplier.disconnected);
                assertThat(events.text).isEmpty();
                assertThat(verdicts)
                        .containsExactly(new LlmChatGuardrails.Event(
                                LlmChatGuardrails.Direction.OUTPUT,
                                LlmChatGuardrails.Mode.ENFORCE,
                                LlmChatGuardrails.Outcome.BLOCK));
                var usage = fixture.settled();
                assertThat(usage.attempts()).isOne();
                assertThat(usage.upstreamErrors()).isZero();
                assertThat(usage.audioDurationMillis()).isEqualByComparingTo("2500");
            } finally {
                socket.abort();
            }
        }
    }

    @Test
    void closesFunAsrOnAnEnforcedInspectionLimitAsAServerErrorWithoutDialing() throws Exception {
        var verdicts = new LinkedBlockingQueue<LlmChatGuardrails.Event>();
        try (var fixture = new Fixture(true, socketPolicy("fun_asr", "enforce", "input", "team"), verdicts::add)) {
            var peer = new Peer();
            var session =
                    fixture.realtime.open(funAsrRequest(fixture.bearer), peer).session();
            session.connected();
            String id = UUID.randomUUID().toString();
            String command = startFunAsr(id)
                    .replace("\"payload\":{", "\"payload\":{\"prompt\":\"private-" + "x".repeat(65536) + "\",");
            session.text(command).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(take(peer.inbound))
                    .contains("task-failed", id, "guardrail_unavailable")
                    .doesNotContain("private-", "content_filtered");
            assertThat(take(peer.closed)).isEqualTo(1011);
            assertThat(verdicts)
                    .containsExactly(new LlmChatGuardrails.Event(
                            LlmChatGuardrails.Direction.INPUT,
                            LlmChatGuardrails.Mode.ENFORCE,
                            LlmChatGuardrails.Outcome.ERROR));
            assertThat(fixture.supplier.opened).isEmpty();
            assertThat(fixture.supplier.inbound).isEmpty();
            assertThat(fixture.settled().attempts()).isZero();
        }
    }

    @Test
    void reportsRealtimeInspectionBudgetExhaustionWithoutEchoingTheFrame() throws Exception {
        String policy = socketPolicy("realtime", "enforce", "input", "model")
                .replace("\"literal\":\"red flag\",\"case_sensitive\":false", "\"regex\":\"" + "z".repeat(128) + "\"");
        var verdicts = new LinkedBlockingQueue<LlmChatGuardrails.Event>();
        try (var fixture = new Fixture(false, policy, verdicts::add)) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            session.connected();
            take(peer.inbound);
            String message = "{\"type\":\"conversation.item.create\",\"item\":{\"text\":\"private-" + "w".repeat(180000)
                    + "\"}}";
            session.text(message).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(take(peer.inbound))
                    .contains("guardrail_unavailable", "server_error")
                    .doesNotContain("private-", "content_filtered");
            assertThat(take(peer.closed)).isEqualTo(1011);
            assertThat(verdicts)
                    .containsExactly(new LlmChatGuardrails.Event(
                            LlmChatGuardrails.Direction.INPUT,
                            LlmChatGuardrails.Mode.ENFORCE,
                            LlmChatGuardrails.Outcome.ERROR));
            take(fixture.supplier.disconnected);
            assertThat(fixture.supplier.inbound).isEmpty();
            assertThat(fixture.settled().upstreamErrors()).isZero();
        }
    }

    @Test
    void aFilteredFunAsrFinalReportRetainsBillableDurationAndCannotStartTheNextTask() throws Exception {
        var verdicts = new LinkedBlockingQueue<LlmChatGuardrails.Event>();
        try (var fixture = new Fixture(true, socketPolicy("fun_asr", "enforce", "output", "team"), verdicts::add)) {
            var peer = new Peer();
            var session =
                    fixture.realtime.open(funAsrRequest(fixture.bearer), peer).session();
            session.connected();
            String id = UUID.randomUUID().toString();
            runFunAsr(fixture, session, peer, id);
            session.text(finishFunAsr(id)).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(take(fixture.supplier.inbound)).isEqualTo(finishFunAsr(id));
            String report =
                    """
                    {"header":{"event":"task-finished","task_id":"%s"},
                    "payload":{"usage":{"duration":4.25},"note":"red flag private-finish"}}
                    """
                            .formatted(id);
            fixture.supplier.send(new TextWebSocketFrame(report));
            assertThat(take(peer.inbound))
                    .contains(id, "task-failed", "content_filtered")
                    .doesNotContain("private-finish");
            assertThat(take(peer.closed)).isEqualTo(1008);
            take(fixture.supplier.disconnected);
            assertThatThrownBy(() -> session.text(startFunAsr(UUID.randomUUID().toString()))
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IOException.class);
            assertThat(fixture.supplier.opened).isEmpty();
            var usage = fixture.settled();
            assertThat(usage.succeeded()).isZero();
            assertThat(usage.clientClosed()).isOne();
            assertThat(usage.audioDurationMillis()).isEqualByComparingTo("4250");
        }
    }

    @Test
    void clientCancellationDuringRealtimeMonitoringPreventsLateDispatch() throws Exception {
        var scanning = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        try (var fixture = new Fixture(false, socketPolicy("realtime", "monitor", "input", "team"), event -> {
            scanning.complete(null);
            release.orTimeout(10, TimeUnit.SECONDS).join();
        })) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            session.connected();
            take(peer.inbound);
            var send = session.text("{\"type\":\"response.create\",\"response\":{\"instructions\":\"red flag\"}}");
            try {
                scanning.get(5, TimeUnit.SECONDS);
                session.close(1001, "");
                take(fixture.supplier.disconnected);
            } finally {
                release.complete(null);
            }
            assertThatThrownBy(() -> send.toCompletableFuture().get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IOException.class);
            assertThat(fixture.supplier.inbound).isEmpty();
            assertThat(peer.inbound).isEmpty();
            assertThat(fixture.settled().clientClosed()).isOne();
        }
    }

    @Test
    void aChatBindingAloneNeverScreensRealtimeEvenWithAMatchingTeam() throws Exception {
        var verdicts = new LinkedBlockingQueue<LlmChatGuardrails.Event>();
        try (var fixture = new Fixture(false, socketPolicy("chat", "enforce", "both", "team"), verdicts::add)) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            session.connected();
            take(peer.inbound);
            String message = "{\"type\":\"conversation.item.create\",\"item\":{\"text\":\"red flag\"}}";
            session.text(message).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(take(fixture.supplier.inbound)).isEqualTo(message);
            fixture.supplier.send(new TextWebSocketFrame(message));
            assertThat(take(peer.inbound)).isEqualTo(message);
            assertThat(verdicts).isEmpty();
            session.close(1000, "");
        }
    }

    private static String runFunAsr(Fixture fixture, WebSocketEndpoint.Session session, Peer peer, String id)
            throws Exception {
        session.text(startFunAsr(id)).toCompletableFuture().get(3, TimeUnit.SECONDS);
        var upstream = take(fixture.supplier.opened);
        assertThat(upstream.requestUri()).isEqualTo(LlmFunAsrWire.PATH);
        assertThat(upstream.requestHeaders().getAll("Authorization"))
                .containsExactly("Bearer " + LlmRealtimeSocketTest.SECRET);
        var run = take(fixture.supplier.inbound);
        relayFunAsr(fixture, peer, id, "task-started", "null");
        return run;
    }

    private static GatewayRequest funAsrRequest(String token) {
        return new GatewayRequest(
                "GET",
                LlmFunAsrWire.PATH,
                null,
                Map.of("Authorization", List.of("Bearer " + token)),
                new byte[0],
                null);
    }

    private static String startFunAsr(String id) {
        return """
                {"header":{"action":"run-task","task_id":"%s","streaming":"duplex"},
                "payload":{"task_group":"audio","task":"asr","function":"recognition","model":"alias"}}
                """
                .formatted(id);
    }

    private static String finishFunAsr(String id) {
        return """
                {"header":{"action":"finish-task","task_id":"%s","streaming":"duplex"},"payload":{"input":{}}}
                """
                .formatted(id);
    }

    private static void relayFunAsr(Fixture fixture, Peer peer, String id, String event, String seconds)
            throws Exception {
        String wire =
                """
                {"header":{"event":"%s","task_id":"%s"},"payload":{"usage":{"duration":%s}}}
                """
                        .formatted(event, id, seconds);
        fixture.supplier.send(new TextWebSocketFrame(wire));
        assertThat(take(peer.inbound)).isEqualTo(wire);
    }

    @Test
    void downstreamAbortBeforeSessionCloseIsNotAnUpstreamError() throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE)) {
            var peer = new Peer();
            var aborted = new CompletableFuture<Void>();
            var abort = new icu.funkye.clever.routing.RequestAbortSignal() {
                @Override
                public boolean isAborted() {
                    return aborted.isDone();
                }

                @Override
                public CompletionStage<Void> whenAborted() {
                    return aborted;
                }
            };
            var original = request(fixture.bearer, "model=alias");
            var req = new GatewayRequest(
                    "GET", "/v1/realtime", "model=alias", original.headers(), new byte[0], null, Map.of(), null, abort);
            var session = fixture.realtime.open(req, peer).session();
            session.connected();
            take(fixture.supplier.opened);
            assertThat(take(peer.inbound)).contains("session.created");

            // The abort signal closes the supplier socket on its event loop before the
            // downstream bridge delivers its own session-close callback.
            peer.open = false;
            aborted.complete(null);
            take(fixture.supplier.disconnected);
            var usage = fixture.settled();
            session.close(1006, "");
            assertThat(usage.attempts()).isOne();
            assertThat(usage.clientClosed()).as("settled usage %s", usage).isOne();
            assertThat(usage.upstreamErrors()).isZero();
            var after = fixture.settled();
            assertThat(after.attempts()).isOne();
            assertThat(after.clientClosed()).isOne();
            assertThat(after.upstreamErrors()).isZero();
        }
    }

    @Test
    void closesIdleAndAbsoluteSessionsAndWaitsForShutdownSettlement() throws Exception {
        try (var fixture = new Fixture(Duration.ofSeconds(2), Duration.ofMillis(400))) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            take(fixture.supplier.opened);
            session.connected();
            take(peer.inbound);
            assertThat(take(peer.closed)).isEqualTo(1001);
            take(fixture.supplier.disconnected);
            assertThat(fixture.settled().timedOut()).isEqualTo(1);
        }
        try (var fixture = new Fixture(Duration.ofMillis(400), Duration.ofSeconds(2))) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            session.connected();
            take(peer.inbound);
            assertThat(take(peer.closed)).isEqualTo(1001);
            assertThat(fixture.settled().timedOut()).isEqualTo(1);
        }
        try (var fixture = new Fixture(Duration.ofMinutes(1), Duration.ofMinutes(1))) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            session.connected();
            take(peer.inbound);
            fixture.realtime.close();
            assertThat(take(peer.closed)).isEqualTo(1001);
            assertThat(fixture.aggregate().shutdown()).isEqualTo(1);
            assertThat(fixture.realtime
                            .open(request(fixture.bearer, "model=alias"), new Peer())
                            .rejection()
                            .status())
                    .isEqualTo(503);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsMalformedUnicodeBeforeForwardingOrCountingTheEvent(boolean fromClient) throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE);
                var server = Http1WebSocketUpgradeTest.TcpFixture.http(fixture.realtime);
                var client = HttpClient.newHttpClient()) {
            var events = new ClientEvents();
            var socket = connectClient(fixture, server, client, events);
            try {
                take(fixture.supplier.opened);
                assertThat(take(events.text)).contains("session.created");
                String valid =
                        """
                        {"type":"conversation.item.create","item":{"text":"中文\\uD83D\\uDE80"}}
                        """;
                socket.sendText(valid, true).get(5, TimeUnit.SECONDS);
                assertThat(take(fixture.supplier.inbound)).isEqualTo(valid);
                String done =
                        """
                        {"type":"response.done","response":{"id":"resp_ok","usage":
                        {"input_tokens":3,"output_tokens":2,"total_tokens":5}}}
                        """;
                fixture.supplier.send(new TextWebSocketFrame(done));
                assertThat(take(events.text)).isEqualTo(done);

                if (fromClient) {
                    // A JSON escape can span fragments of a valid UTF-8 message.
                    socket.sendText("{\"type\":\"conversation.item.create\",\"item\":{\"text\":\"private\\uD", false)
                            .get(5, TimeUnit.SECONDS);
                    socket.sendText("800\"}}", true).get(5, TimeUnit.SECONDS);
                } else {
                    fixture.supplier.send(
                            new TextWebSocketFrame(
                                    """
                            {"type":"response.done","response":{"id":"resp_bad","output":[{"text":"private\\uDC00"}],
                            "usage":{"input_tokens":3,"output_tokens":2,"total_tokens":5}}}
                            """));
                }
                assertThat(events.closed
                                .completeOnTimeout(-1, 5, TimeUnit.SECONDS)
                                .get())
                        .as(
                                "close status, supplier received %d events and client received %d",
                                fixture.supplier.inbound.size(), events.text.size())
                        .isEqualTo(1008);
                assertThat(events.closeReason)
                        .isEqualTo(fromClient ? "Invalid Realtime event" : "Invalid Realtime upstream event");
                take(fixture.supplier.disconnected);
                assertThat(fixture.supplier.inbound).isEmpty();
                assertThat(events.text).isEmpty();
                var usage = fixture.settled();
                assertThat(usage.attempts()).isOne();
                assertThat(usage.total()).isEqualByComparingTo("5");
                assertThat(usage.clientClosed()).isEqualTo(fromClient ? 1 : 0);
                assertThat(usage.upstreamErrors()).isEqualTo(fromClient ? 0 : 1);
            } finally {
                socket.abort();
            }
        }
    }

    private static String socketPolicy(String surface, String mode, String direction, String scope) {
        return """
                {"definitions":[{"id":"guard","local":{"mode":"%s","rules":[
                {"direction":"%s","action":"block","literal":"red flag","case_sensitive":false}]}}],
                "bindings":[{"guardrail_id":"guard","surface":"%s","scope":"%s","scope_id":"{%s}"}]}
                """
                .formatted(mode, direction, surface, scope, scope);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void inspectsReassembledRealtimeTextBeforeEitherRelayAndSettlesReportedUsage(boolean input) throws Exception {
        var verdicts = new LinkedBlockingQueue<LlmChatGuardrails.Event>();
        try (var fixture = new Fixture(false, socketPolicy("realtime", "enforce", "both", "caller"), verdicts::add);
                var server = Http1WebSocketUpgradeTest.TcpFixture.http(fixture.realtime);
                var client = HttpClient.newHttpClient()) {
            var events = new ClientEvents();
            var socket = connectClient(fixture, server, client, events);
            try {
                take(fixture.supplier.opened);
                assertThat(take(events.text)).contains("session.created", "\"model\":\"alias\"");
                String safe = "{\"type\":\"conversation.item.create\",\"item\":{\"text\":\"hello\"}}";
                socket.sendText(safe, true).get(5, TimeUnit.SECONDS);
                assertThat(take(fixture.supplier.inbound)).isEqualTo(safe);
                String done =
                        """
                        {"type":"response.done","response":{"id":"r1","usage":
                        {"input_tokens":3,"output_tokens":2,"total_tokens":5},"text":"%s"}}
                        """;
                if (input) {
                    fixture.supplier.send(new TextWebSocketFrame(done.formatted("hello")));
                    assertThat(take(events.text)).isEqualTo(done.formatted("hello"));
                    socket.sendText("{\"type\":\"conversation.item.create\",\"item\":{\"text\":\"RED ", false)
                            .get(5, TimeUnit.SECONDS);
                    socket.sendText("fl\\u0061g private-input\"}}", true).get(5, TimeUnit.SECONDS);
                } else {
                    String blocked = done.formatted("RED FLAG private-output");
                    int split = blocked.indexOf("FLAG");
                    fixture.supplier.send(new TextWebSocketFrame(false, 0, blocked.substring(0, split)));
                    fixture.supplier.send(new ContinuationWebSocketFrame(true, 0, blocked.substring(split)));
                }
                var error = take(events.text);
                assertThat(error)
                        .contains("\"type\":\"error\"", "\"code\":\"content_filtered\"")
                        .doesNotContain(
                                "private-", "RED", fixture.bearer, fixture.model.id(), LlmRealtimeSocketTest.SECRET);
                assertThat(events.closed.get(5, TimeUnit.SECONDS)).isEqualTo(1011);
                assertThat(events.closeReason).isEqualTo("content policy");
                take(fixture.supplier.disconnected);
                assertThat(events.text).isEmpty();
                assertThat(fixture.supplier.inbound).isEmpty();
                assertThat(verdicts)
                        .containsExactly(new LlmChatGuardrails.Event(
                                input ? LlmChatGuardrails.Direction.INPUT : LlmChatGuardrails.Direction.OUTPUT,
                                LlmChatGuardrails.Mode.ENFORCE,
                                LlmChatGuardrails.Outcome.BLOCK));
                var usage = fixture.settled();
                assertThat(usage.requests()).isOne();
                assertThat(usage.attempts()).isOne();
                assertThat(usage.total()).isEqualByComparingTo("5");
                assertThat(usage.upstreamErrors()).isZero();
                assertThat(usage.succeeded()).isZero();
            } finally {
                socket.abort();
            }
        }
    }

    @Test
    void realtimeMonitorReportsDecodedInputWithoutChangingTheWireOrInspectingOutput() throws Exception {
        var verdicts = new LinkedBlockingQueue<LlmChatGuardrails.Event>();
        try (var fixture = new Fixture(false, socketPolicy("realtime", "monitor", "input", "model"), verdicts::add)) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            session.connected();
            take(peer.inbound);
            String message =
                    "{\"type\":\"conversation.item.create\",\"item\":{\"arguments\":\"{\\\"text\\\":\\\"red fl\\\\u0061g\\\"}\"}}";
            session.text(message).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(take(fixture.supplier.inbound)).isEqualTo(message);
            String output = "{\"type\":\"response.output_text.delta\",\"delta\":\"red flag\"}";
            fixture.supplier.send(new TextWebSocketFrame(output));
            assertThat(take(peer.inbound)).isEqualTo(output);
            assertThat(verdicts)
                    .containsExactly(new LlmChatGuardrails.Event(
                            LlmChatGuardrails.Direction.INPUT,
                            LlmChatGuardrails.Mode.MONITOR,
                            LlmChatGuardrails.Outcome.BLOCK));
            session.close(1000, "");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rechecksRealtimeGrantAfterMonitoringBeforeTextDelivery(boolean input) throws Exception {
        var revoked = new CompletableFuture<Boolean>();
        var current = new AtomicReference<Fixture>();
        try (var fixture = new Fixture(false, socketPolicy("realtime", "monitor", "both", "team"), event -> {
            var self = current.get();
            try {
                revoked.complete(self.tokens.revoke(
                        self.token.jti(),
                        self.token.subject(),
                        false,
                        Instant.now().getEpochSecond()));
            } catch (Exception failure) {
                revoked.completeExceptionally(failure);
            }
        })) {
            current.set(fixture);
            var peer = new Peer();
            var session = fixture.connect(peer);
            session.connected();
            take(peer.inbound);
            if (input) {
                String message = "{\"type\":\"conversation.item.create\",\"item\":{\"text\":\"red flag\"}}";
                session.text(message);
            } else {
                fixture.supplier.send(
                        new TextWebSocketFrame("{\"type\":\"response.output_text.delta\",\"delta\":\"red flag\"}"));
            }
            assertThat(revoked.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(take(peer.closed)).isEqualTo(1008);
            take(fixture.supplier.disconnected);
            assertThat(fixture.supplier.inbound).isEmpty();
            assertThat(peer.inbound).isEmpty();
            assertThat(fixture.settled().clientClosed()).isOne();
        }
    }

    private static Fixture binaryFixture() throws Exception {
        return new Fixture(MINUTE, MINUTE, null, LlmRealtimeSocketTest.SECRET, null, 1, false, true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void relaysAuthorizedBinaryAndTextInOrderWithOnlyJsonUsage(boolean clientFirst) throws Exception {
        try (var fixture = binaryFixture();
                var server = Http1WebSocketUpgradeTest.TcpFixture.http(fixture.realtime);
                var client = HttpClient.newHttpClient()) {
            var events = new ClientEvents();
            var socket = connectClient(fixture, server, client, events);
            try {
                take(fixture.supplier.opened);
                assertThat(take(events.text)).contains("session.created");
                byte[] input = {0, (byte) 0xff, 0x41, (byte) 0x80};
                byte[] output = {(byte) 0xfe, 0, (byte) 0x80, 0x42};
                String request = "{\"type\":\"input_audio_buffer.commit\"}";
                String done =
                        """
                        {"type":"response.done","response":{"id":"r1","usage":
                        {"input_tokens":3,"output_tokens":2,"total_tokens":5}}}
                        """;
                if (clientFirst) sendPartialBinaryAndAwaitPong(socket, events);
                else fixture.supplier.sendPartialBinaryAndAwaitPong();

                if (clientFirst) {
                    fixture.supplier.send(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(output)));
                    assertThat(take(events.messages)).containsExactly(output);
                    socket.sendBinary(ByteBuffer.wrap(input, 2, 2), true).get(5, TimeUnit.SECONDS);
                } else {
                    socket.sendBinary(ByteBuffer.wrap(input), true).get(5, TimeUnit.SECONDS);
                    assertThat(take(fixture.supplier.binary)).containsExactly(input);
                    fixture.supplier.send(
                            new ContinuationWebSocketFrame(true, 0, Unpooled.wrappedBuffer(output, 2, 2)));
                }
                if (clientFirst) assertThat(take(fixture.supplier.binary)).containsExactly(input);
                else assertThat(take(events.messages)).containsExactly((byte) 0, (byte) 0xff, output[2], output[3]);
                socket.sendText(request, true).get(5, TimeUnit.SECONDS);
                socket.sendBinary(ByteBuffer.allocate(0), true).get(5, TimeUnit.SECONDS);
                assertThat(take(fixture.supplier.inbound)).isEqualTo(request);
                assertThat(take(fixture.supplier.binary)).isEmpty();
                fixture.supplier.send(new TextWebSocketFrame(done));
                fixture.supplier.send(new BinaryWebSocketFrame());
                assertThat(take(events.text)).isEqualTo(done);
                assertThat(take(events.messages)).isEmpty();
                // JSON-looking bytes remain opaque. They must neither update usage nor enter the text queue.
                byte[] opaque = done.replace("r1", "not-billed").getBytes(StandardCharsets.UTF_8);
                fixture.supplier.send(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(opaque)));
                assertThat(take(events.messages)).containsExactly(opaque);
                assertThat(events.order).containsExactly("text", "binary", "text", "binary", "binary");
                assertThat(fixture.supplier.order).containsExactly("binary", "text", "binary");
                socket.sendClose(1000, "").get(5, TimeUnit.SECONDS);
                assertThat(events.closed.get(5, TimeUnit.SECONDS)).isEqualTo(1000);
                take(fixture.supplier.disconnected);
                var usage = fixture.settled();
                assertThat(usage.attempts()).isOne();
                assertThat(usage.succeeded()).isOne();
                assertThat(usage.total()).isEqualByComparingTo("5");
            } finally {
                socket.abort();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rechecksGrantWhenCompletingAuthorizedBinaryInEitherDirection(boolean fromClient) throws Exception {
        try (var fixture = binaryFixture();
                var server = Http1WebSocketUpgradeTest.TcpFixture.http(fixture.realtime);
                var client = HttpClient.newHttpClient()) {
            var events = new ClientEvents();
            var socket = connectClient(fixture, server, client, events);
            try {
                take(fixture.supplier.opened);
                assertThat(take(events.text)).contains("session.created");
                if (fromClient) sendPartialBinaryAndAwaitPong(socket, events);
                else fixture.supplier.sendPartialBinaryAndAwaitPong();
                assertThat(fixture.tokens.revoke(
                                fixture.token.jti(),
                                fixture.token.subject(),
                                false,
                                Instant.now().getEpochSecond()))
                        .isTrue();
                if (fromClient) socket.sendBinary(ByteBuffer.allocate(0), true).get(5, TimeUnit.SECONDS);
                else fixture.supplier.send(new ContinuationWebSocketFrame(true, 0, Unpooled.EMPTY_BUFFER));
                assertThat(events.closed.get(5, TimeUnit.SECONDS)).isEqualTo(1008);
                assertThat(events.closeReason).isEqualTo("Realtime grant no longer valid");
                take(fixture.supplier.disconnected);
                assertThat(fixture.supplier.binary).isEmpty();
                assertThat(events.binary).isFalse();
                assertThat(fixture.settled().clientClosed()).isOne();
            } finally {
                socket.abort();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"true,0", "false,0", "true,1", "false,1"})
    void boundsAuthorizedBinaryAfterReassembly(boolean fromClient, int excess) throws Exception {
        try (var fixture = binaryFixture();
                var server = Http1WebSocketUpgradeTest.TcpFixture.http(fixture.realtime);
                var client = HttpClient.newHttpClient()) {
            var events = new ClientEvents();
            var socket = connectClient(fixture, server, client, events);
            try {
                take(fixture.supplier.opened);
                assertThat(take(events.text)).contains("session.created");
                byte[] payload = new byte[WebSocketEndpoint.MAX_MESSAGE_BYTES + excess];
                payload[payload.length - 1] = (byte) 0xff;
                int half = payload.length / 2;
                if (fromClient) {
                    socket.sendBinary(ByteBuffer.wrap(payload, 0, half), false).get(5, TimeUnit.SECONDS);
                    socket.sendBinary(ByteBuffer.wrap(payload, half, payload.length - half), true)
                            .get(5, TimeUnit.SECONDS);
                } else {
                    fixture.supplier.send(new BinaryWebSocketFrame(false, 0, Unpooled.wrappedBuffer(payload, 0, half)));
                    fixture.supplier.send(new ContinuationWebSocketFrame(
                            true, 0, Unpooled.wrappedBuffer(payload, half, payload.length - half)));
                }
                if (excess == 0) {
                    assertThat(take(fromClient ? fixture.supplier.binary : events.messages))
                            .isEqualTo(payload);
                    socket.sendClose(1000, "").get(5, TimeUnit.SECONDS);
                }
                assertThat(events.closed.get(5, TimeUnit.SECONDS)).isEqualTo(excess == 0 ? 1000 : 1009);
                take(fixture.supplier.disconnected);
                assertThat(events.messages).isEmpty();
                assertThat(fixture.supplier.binary).isEmpty();
                var usage = fixture.settled();
                assertThat(usage.requests()).isOne();
                assertThat(usage.reported()).isZero();
                assertThat(usage.succeeded()).isEqualTo(excess == 0 ? 1 : 0);
            } finally {
                socket.abort();
            }
        }
    }

    @Test
    void rechecksProviderVersionBeforeDeliveringBinaryAfterAHeldTextWrite() throws Exception {
        var held = new CompletableFuture<Void>();
        try (var fixture = binaryFixture()) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            take(fixture.supplier.opened);
            session.connected();
            take(peer.inbound);
            peer.nextDelivery.set(held);
            String done =
                    """
                    {"type":"response.done","response":{"id":"final","usage":
                    {"input_tokens":3,"output_tokens":2,"total_tokens":5}}}
                    """;
            fixture.supplier.send(new TextWebSocketFrame(done));
            assertThat(take(peer.inbound)).isEqualTo(done);
            fixture.supplier.send(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(new byte[] {42})));
            try (var connection = fixture.db.getConnection();
                    var write = connection.prepareStatement(
                            "UPDATE clever_llm_provider SET version=version+1 WHERE id=?")) {
                write.setString(1, fixture.model.providerId());
                assertThat(write.executeUpdate()).isOne();
            }
            held.complete(null);
            assertThat(take(peer.closed)).isEqualTo(1008);
            assertThat(peer.closeReason).hasValue("Realtime grant no longer valid");
            take(fixture.supplier.disconnected);
            var usage = fixture.settled();
            assertThat(usage.clientClosed()).isOne();
            assertThat(usage.total()).isEqualByComparingTo("5");
            assertThat(peer.inbound).isEmpty();
            assertThat(fixture.supplier.binary).isEmpty();
        } finally {
            held.cancel(false);
        }
    }

    @Test
    void binaryCannotBypassTheResponseLimitAndIsRejectedAfterClosure() throws Exception {
        try (var fixture = binaryFixture()) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            take(fixture.supplier.opened);
            session.connected();
            take(peer.inbound);
            for (int i = 0; i < 512; i++) {
                String done = "{\"type\":\"response.done\",\"response\":{\"id\":\"r" + i + "\"}}";
                fixture.supplier.send(new TextWebSocketFrame(done));
                assertThat(take(peer.inbound)).isEqualTo(done);
            }
            assertThatThrownBy(() ->
                            session.binary(new byte[] {1}).toCompletableFuture().get(3, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IOException.class);
            assertThat(take(peer.closed)).isEqualTo(1008);
            assertThat(peer.closeReason).hasValue("Realtime response limit reached");
            take(fixture.supplier.disconnected);
            assertThatThrownBy(() ->
                            session.binary(new byte[] {2}).toCompletableFuture().get(3, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IOException.class);
            assertThat(fixture.supplier.binary).isEmpty();
            assertThat(fixture.settled().clientClosed()).isOne();
            assertThat(peer.closed).isEmpty();
        }
    }

    @Test
    void authorizationStorageFailureStopsBinaryWithoutLeakingDetails() throws Exception {
        try (var fixture = binaryFixture()) {
            var peer = new Peer();
            var session = fixture.connect(peer);
            take(fixture.supplier.opened);
            session.connected();
            take(peer.inbound);
            try (var connection = fixture.db.getConnection();
                    var ddl = connection.createStatement()) {
                ddl.execute("ALTER TABLE clever_llm_provider RENAME TO offline_provider");
                try {
                    assertThatThrownBy(() -> session.binary(new byte[] {1})
                                    .toCompletableFuture()
                                    .get(3, TimeUnit.SECONDS))
                            .hasCauseInstanceOf(IOException.class)
                            .cause()
                            .hasMessage("Realtime session unavailable")
                            .hasNoCause();
                    assertThat(take(peer.closed)).isEqualTo(1011);
                    assertThat(peer.closeReason).hasValue("Realtime session unavailable");
                } finally {
                    ddl.execute("ALTER TABLE offline_provider RENAME TO clever_llm_provider");
                }
            }
            take(fixture.supplier.disconnected);
            assertThat(fixture.supplier.binary).isEmpty();
            assertThat(fixture.settled().upstreamErrors()).isOne();
        }
    }

    @Test
    void newProviderVersionRequiresFreshOptInEvenAfterAClientSessionUpdate() throws Exception {
        try (var fixture = binaryFixture()) {
            try (var connection = fixture.db.getConnection();
                    var write = connection.prepareStatement(
                            "UPDATE clever_llm_provider SET version=version+1 WHERE id=?")) {
                write.setString(1, fixture.model.providerId());
                assertThat(write.executeUpdate()).isOne();
            }
            var peer = new Peer();
            var session = fixture.connect(peer);
            take(fixture.supplier.opened);
            session.connected();
            take(peer.inbound);
            session.text("{\"type\":\"session.update\",\"session\":{\"binary\":true}}")
                    .toCompletableFuture()
                    .get(3, TimeUnit.SECONDS);
            assertThat(take(fixture.supplier.inbound)).contains("session.update");
            assertThatThrownBy(() ->
                            session.binary(new byte[] {1}).toCompletableFuture().get(3, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IOException.class);
            assertThat(take(peer.closed)).isEqualTo(1003);
            take(fixture.supplier.disconnected);
            assertThat(fixture.supplier.binary).isEmpty();
            assertThat(fixture.settled().clientClosed()).isOne();
        }
    }

    private enum BinaryMessage {
        SINGLE,
        FRAGMENTED,
        OPPOSITE_FRAGMENT_PENDING,
        AT_LIMIT,
        OVERSIZED,
        EMPTY,
        EMPTY_FINAL
    }

    @ParameterizedTest(name = "binary from client={0}, {1}, close {2}")
    @CsvSource({
        "true,SINGLE,1003",
        "true,FRAGMENTED,1003",
        "true,OPPOSITE_FRAGMENT_PENDING,1003",
        "true,AT_LIMIT,1003",
        "true,OVERSIZED,1009",
        "true,EMPTY,1003",
        "true,EMPTY_FINAL,1003",
        "false,SINGLE,1003",
        "false,FRAGMENTED,1003",
        "false,OPPOSITE_FRAGMENT_PENDING,1003",
        "false,AT_LIMIT,1003",
        "false,OVERSIZED,1009",
        "false,EMPTY,1003",
        "false,EMPTY_FINAL,1003"
    })
    void rejectsBinaryOverBothRealtimeConnectionsAndKeepsBilledUsage(
            boolean fromClient, BinaryMessage message, int expected) throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE);
                var server = Http1WebSocketUpgradeTest.TcpFixture.http(fixture.realtime);
                var client = HttpClient.newHttpClient()) {
            var events = new ClientEvents();
            var socket = connectClient(fixture, server, client, events);
            try {
                take(fixture.supplier.opened);
                assertThat(take(events.text)).contains("session.created");
                String done =
                        """
                        {"type":"response.done","response":{"id":"resp_final","usage":
                        {"input_tokens":3,"output_tokens":2,"total_tokens":5}}}
                        """;
                fixture.supplier.send(new TextWebSocketFrame(done));
                assertThat(take(events.text)).isEqualTo(done);

                // Confirm the opposite fragment reached the gateway before completing this message.
                if (message == BinaryMessage.OPPOSITE_FRAGMENT_PENDING) {
                    if (fromClient) fixture.supplier.sendPartialBinaryAndAwaitPong();
                    else sendPartialBinaryAndAwaitPong(socket, events);
                }
                byte[] payload =
                        switch (message) {
                            case SINGLE, FRAGMENTED, OPPOSITE_FRAGMENT_PENDING, EMPTY_FINAL ->
                                new byte[] {0, (byte) 0xff, 0x41, (byte) 0x80};
                            case AT_LIMIT -> new byte[WebSocketEndpoint.MAX_MESSAGE_BYTES];
                            case OVERSIZED -> new byte[WebSocketEndpoint.MAX_MESSAGE_BYTES + 1];
                            case EMPTY -> new byte[0];
                        };
                boolean single = message == BinaryMessage.SINGLE || message == BinaryMessage.EMPTY;
                int first = single || message == BinaryMessage.EMPTY_FINAL ? payload.length : payload.length / 2;
                if (fromClient) {
                    socket.sendBinary(ByteBuffer.wrap(payload, 0, first), single)
                            .get(5, TimeUnit.SECONDS);
                    if (!single)
                        socket.sendBinary(ByteBuffer.wrap(payload, first, payload.length - first), true)
                                .get(5, TimeUnit.SECONDS);
                } else {
                    fixture.supplier.send(
                            new BinaryWebSocketFrame(single, 0, Unpooled.wrappedBuffer(payload, 0, first)));
                    if (!single)
                        fixture.supplier.send(new ContinuationWebSocketFrame(
                                true, 0, Unpooled.wrappedBuffer(payload, first, payload.length - first)));
                }
                assertThat(events.closed.get(5, TimeUnit.SECONDS)).isEqualTo(expected);
                if (fromClient) {
                    assertThat(events.closeReason)
                            .isEqualTo(
                                    expected == 1003 ? "Realtime audio uses JSON events" : "WebSocket frame rejected");
                } else assertThat(events.closeReason).isEqualTo("Realtime upstream closed");
                take(fixture.supplier.disconnected);
                assertThat(events.text).isEmpty();
                assertThat(events.binary).isFalse();
                assertThat(fixture.supplier.inbound).isEmpty();
                assertThat(fixture.supplier.binary).isEmpty();
                var usage = fixture.settled();
                assertThat(usage.requests()).isOne();
                assertThat(usage.attempts()).isOne();
                assertThat(usage.total()).isEqualByComparingTo("5");
                assertThat(usage.clientClosed()).isEqualTo(fromClient ? 1 : 0);
                assertThat(usage.upstreamErrors()).isEqualTo(fromClient ? 0 : 1);
            } finally {
                socket.abort();
            }
        }
    }

    @ParameterizedTest(name = "partial from client={0}, revoke={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void discardsUnfinishedBinaryWhenTheGrantIsRevokedOrTheClientLeaves(boolean fromClient, boolean revoke)
            throws Exception {
        try (var fixture = new Fixture(MINUTE, MINUTE);
                var server = Http1WebSocketUpgradeTest.TcpFixture.http(fixture.realtime);
                var client = HttpClient.newHttpClient()) {
            var events = new ClientEvents();
            var socket = connectClient(fixture, server, client, events);
            try {
                take(fixture.supplier.opened);
                assertThat(take(events.text)).contains("session.created");
                // Leave one message incomplete and verify that text still flows in the opposite direction.
                if (fromClient) {
                    sendPartialBinaryAndAwaitPong(socket, events);
                    String event = "{\"type\":\"response.created\",\"response\":{\"id\":\"r1\"}}";
                    fixture.supplier.send(new TextWebSocketFrame(event));
                    assertThat(take(events.text)).isEqualTo(event);
                } else {
                    fixture.supplier.sendPartialBinaryAndAwaitPong();
                    String event = "{\"type\":\"input_audio_buffer.append\",\"audio\":\"AQD/fw==\"}";
                    socket.sendText(event, true).get(5, TimeUnit.SECONDS);
                    assertThat(take(fixture.supplier.inbound)).isEqualTo(event);
                }
                if (revoke) {
                    assertThat(fixture.tokens.revoke(
                                    fixture.token.jti(),
                                    fixture.token.subject(),
                                    false,
                                    Instant.now().getEpochSecond()))
                            .isTrue();
                    assertThat(events.closed.get(10, TimeUnit.SECONDS)).isEqualTo(1008);
                    assertThat(events.closeReason).isEqualTo("Realtime grant no longer valid");
                } else {
                    socket.abort();
                }
                take(fixture.supplier.disconnected);
                assertThat(fixture.supplier.inbound).isEmpty();
                assertThat(fixture.supplier.binary).isEmpty();
                assertThat(events.text).isEmpty();
                assertThat(events.binary).isFalse();
                var usage = fixture.settled();
                assertThat(usage.requests()).isOne();
                assertThat(usage.attempts()).isOne();
                assertThat(usage.clientClosed()).isOne();
            } finally {
                socket.abort();
            }
        }
    }

    private static void sendPartialBinaryAndAwaitPong(WebSocket socket, ClientEvents events) throws Exception {
        socket.sendBinary(ByteBuffer.wrap(new byte[] {0, (byte) 0xff}), false).get(5, TimeUnit.SECONDS);
        socket.sendPing(ByteBuffer.wrap(new byte[] {17})).get(5, TimeUnit.SECONDS);
        assertThat(events.pong.get(5, TimeUnit.SECONDS)).isEqualTo((byte) 17);
    }

    private static WebSocket connectClient(
            Fixture fixture, Http1WebSocketUpgradeTest.TcpFixture server, HttpClient client, ClientEvents events)
            throws Exception {
        return client.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + fixture.bearer)
                .buildAsync(URI.create(server.origin().replace("http:", "ws:") + "/v1/realtime?model=alias"), events)
                .get(5, TimeUnit.SECONDS);
    }

    private static final class ClientEvents implements WebSocket.Listener {
        final BlockingQueue<String> text = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        final CompletableFuture<Byte> pong = new CompletableFuture<>();
        private final StringBuilder pending = new StringBuilder();
        final BlockingQueue<byte[]> messages = new LinkedBlockingQueue<>();
        final BlockingQueue<String> order = new LinkedBlockingQueue<>();
        final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        volatile boolean binary;
        String closeReason;

        @Override
        public void onOpen(WebSocket socket) {
            socket.request(Long.MAX_VALUE);
        }

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            pending.append(data);
            if (last) {
                order.add("text");
                text.add(pending.toString());
                pending.setLength(0);
            }
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket socket, ByteBuffer data, boolean last) {
            binary = true;
            byte[] part = new byte[data.remaining()];
            data.get(part);
            bytes.writeBytes(part);
            if (last) {
                order.add("binary");
                messages.add(bytes.toByteArray());
                bytes.reset();
            }
            return null;
        }

        @Override
        public CompletionStage<?> onPong(WebSocket socket, ByteBuffer data) {
            pong.complete(data.get());
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
            closeReason = reason;
            closed.complete(status);
            return null;
        }

        @Override
        public void onError(WebSocket socket, Throwable failure) {
            closed.completeExceptionally(failure);
        }
    }

    private static GatewayRequest request(String token, String query) {
        return new GatewayRequest(
                "GET",
                "/v1/realtime",
                query,
                Map.of("Authorization", List.of("Bearer " + token), "Cookie", List.of("private=fixture")),
                new byte[0],
                null);
    }

    private static final class Peer implements WebSocketEndpoint.Peer {
        final BlockingQueue<String> inbound = new LinkedBlockingQueue<>();
        final BlockingQueue<Integer> closed = new LinkedBlockingQueue<>();
        final AtomicReference<String> closeReason = new AtomicReference<>();
        private volatile boolean open = true;
        final AtomicReference<CompletableFuture<Void>> nextDelivery = new AtomicReference<>();

        @Override
        public CompletionStage<Void> text(String message) {
            var held = nextDelivery.getAndSet(null);
            inbound.add(message);
            return held == null ? CompletableFuture.completedFuture(null) : held;
        }

        @Override
        public CompletionStage<Void> binary(byte[] message) {
            throw new AssertionError("No raw binary supplier frames should be forwarded");
        }

        @Override
        public void close(int status, String reason) {
            open = false;
            closeReason.set(reason);
            closed.add(status);
        }

        @Override
        public boolean isOpen() {
            return open;
        }
    }

    private static final class Fixture implements AutoCloseable {
        final LlmRealtimeSocketTest.Supplier supplier;
        final ApacheLlmTransport http = new ApacheLlmTransport(1, Duration.ofSeconds(3));
        final HikariDataSource db;
        final JdbcApiTokenStore tokens;
        final ApiTokenRecord token;
        final String bearer;
        final String team;
        final LlmRegistry.Model model;
        final LlmUsageStore usage;
        final LlmQuotaStore quotas;
        final LlmRealtime realtime;

        Fixture(Duration sessionLimit, Duration idleLimit) throws Exception {
            this(sessionLimit, idleLimit, 1);
        }

        Fixture(Duration sessionLimit, Duration idleLimit, int sessionCapacity) throws Exception {
            this(sessionLimit, idleLimit, null, LlmRealtimeSocketTest.SECRET, null, sessionCapacity);
        }

        Fixture(
                Duration sessionLimit,
                Duration idleLimit,
                String azureQuery,
                String secret,
                URI authority,
                int sessionCapacity)
                throws Exception {
            this(sessionLimit, idleLimit, azureQuery, secret, authority, sessionCapacity, false);
        }

        Fixture(
                Duration sessionLimit,
                Duration idleLimit,
                String azureQuery,
                String secret,
                URI authority,
                int sessionCapacity,
                boolean funAsr)
                throws Exception {
            this(sessionLimit, idleLimit, azureQuery, secret, authority, sessionCapacity, funAsr, false);
        }

        Fixture(
                Duration sessionLimit,
                Duration idleLimit,
                String azureQuery,
                String secret,
                URI authority,
                int sessionCapacity,
                boolean funAsr,
                boolean allowBinary)
                throws Exception {
            this(
                    sessionLimit,
                    idleLimit,
                    azureQuery,
                    secret,
                    authority,
                    sessionCapacity,
                    funAsr,
                    allowBinary,
                    null,
                    null);
        }

        Fixture(boolean funAsr, String policy, java.util.function.Consumer<LlmChatGuardrails.Event> events)
                throws Exception {
            this(MINUTE, MINUTE, null, LlmRealtimeSocketTest.SECRET, null, 1, funAsr, false, policy, events);
        }

        Fixture(
                Duration sessionLimit,
                Duration idleLimit,
                String azureQuery,
                String secret,
                URI authority,
                int sessionCapacity,
                boolean funAsr,
                boolean allowBinary,
                String policy,
                java.util.function.Consumer<LlmChatGuardrails.Event> events)
                throws Exception {
            supplier = funAsr
                    ? new LlmRealtimeSocketTest.Supplier(LlmFunAsrWire.PATH, false)
                    : azureQuery == null
                            ? new LlmRealtimeSocketTest.Supplier()
                            : new LlmRealtimeSocketTest.Supplier("/openai");
            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            config.setPassword("");
            config.setMaximumPoolSize(3);
            db = new HikariDataSource(config);
            var dialect = StandardDatabaseDialect.H2;
            new JdbcSchemaMigrator(db, dialect).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var builder = StoreRegistry.builder();
            new LlmJdbcModule().register(builder, new JdbcStoreContext(db, dialect, cipher));
            var stores = builder.build();
            var registry = stores.require(LlmRegistry.class);
            var grants = stores.require(LlmCallerStore.class);
            usage = stores.require(LlmUsageStore.class);
            quotas = stores.require(LlmQuotaStore.class);
            var identity = new JdbcIdentityStore(db);
            identity.ensureBuiltInRoles();
            var owner = identity.createUser("realtime-owner", null, null, "hash", false, List.of());
            team = identity.createTeam("realtime-fixture", "", owner.id(), List.of())
                    .id();
            String wire = funAsr ? LlmFunAsrWire.CHINA_ADAPTER : azureQuery == null ? "openai" : AzureOpenAi.ADAPTER;
            String base = funAsr
                    ? supplier.base().resolve("/api/v1").toString()
                    : azureQuery == null
                            ? supplier.base().toString()
                            : supplier.base().resolve("/") + azureQuery;
            var provider =
                    new LlmRegistry.Provider(UUID.randomUUID().toString(), team, "mock", base, wire, true, true, 0);
            registry.createProvider(provider, secret);
            model = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "alias",
                    provider.id(),
                    "supplier",
                    true,
                    0,
                    funAsr ? LlmRegistry.Capability.FUN_ASR : LlmRegistry.Capability.REALTIME);
            registry.createModel(model);
            var chat = new LlmRegistry.Model(
                    UUID.randomUUID().toString(), team, "chat", provider.id(), "supplier", true, 0);
            if (!funAsr) registry.createModel(chat);
            tokens = new JdbcApiTokenStore(db);
            long now = Instant.now().getEpochSecond();
            token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    owner.id(),
                    "fixture",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 600,
                    null);
            grants.issue(token, funAsr ? Set.of(model.id()) : Set.of(model.id(), chat.id()));
            bearer = JWT.issueApiToken(token);
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    JWT,
                    tokens,
                    identity,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var callers = new LlmCallerAccess(auth, grants, LlmRealtimeSocketTest.POLICY);
            realtime = new LlmRealtime(
                    callers,
                    LlmRealtimeSocketTest.POLICY,
                    usage,
                    new PlatformRuntimeMetrics(),
                    Duration.ofSeconds(3),
                    sessionLimit,
                    idleLimit,
                    allowBinary ? MINUTE : Duration.ofSeconds(3),
                    sessionCapacity,
                    LlmRealtimeBinaryPolicy.parse(
                            allowBinary ? team + "/" + model.id() + "@0/" + provider.id() + "@0" : null),
                    authority == null ? new AzureOpenAi(http) : new AzureOpenAi(http, authority),
                    policy == null
                            ? new LlmChatGuardrails()
                            : new LlmChatGuardrails(
                                    null,
                                    events,
                                    LlmGuardrailBindings.parse(policy.replace("{team}", team)
                                            .replace("{model}", model.id())
                                            .replace("{caller}", token.jti()))));
        }

        WebSocketEndpoint.Session connect(Peer peer) {
            var result = realtime.open(request(bearer, "model=alias"), peer);
            if (result.rejection() != null) {
                var failure = result.rejection();
                throw new AssertionError("Realtime upgrade returned HTTP " + failure.status() + " "
                        + new String(failure.body(), StandardCharsets.UTF_8));
            }
            return result.session();
        }

        LlmUsageStore.Aggregate aggregate() throws Exception {
            return usage.aggregate(team, token.jti(), model.id());
        }

        LlmUsageStore.Aggregate settled() throws Exception {
            long expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            var counts = aggregate();
            while (counts.pending() > 0 && System.nanoTime() < expiry) {
                Thread.sleep(10);
                counts = aggregate();
            }
            assertThat(counts.pending()).isZero();
            return counts;
        }

        @Override
        public void close() throws Exception {
            try (supplier;
                    db;
                    http;
                    realtime) {
                // Release the gateway before closing its usage store and supplier fixture.
            }
        }
    }
}
