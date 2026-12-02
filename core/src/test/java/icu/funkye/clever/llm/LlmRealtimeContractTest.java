package icu.funkye.clever.llm;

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
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.Test;

import java.io.IOException;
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

import static icu.funkye.clever.llm.LlmRealtimeSocketTest.take;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmRealtimeContractTest {
    private static final LocalJwtService JWT = new LocalJwtService(Optional.of("fixture-only-realtime-caller-auth"));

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
            session.close(1000, "");
            take(fixture.supplier.disconnected);
            var usage = fixture.settled();
            assertThat(usage.succeeded()).isEqualTo(1);
            assertThat(usage.requests()).isEqualTo(1);
            assertThat(usage.reported()).isEqualTo(1);
            assertThat(usage.total()).isEqualByComparingTo("5");
            assertThat(usage.cached()).isEqualByComparingTo("1");
        }
    }

    @Test
    void rechecksRevokedGrantBeforeAPricedEventAndRejectsFutureUpgrades() throws Exception {
        try (var fixture = new Fixture(Duration.ofMinutes(1), Duration.ofMinutes(1))) {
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
        private volatile boolean open = true;

        @Override
        public CompletionStage<Void> text(String message) {
            inbound.add(message);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<Void> binary(byte[] message) {
            throw new AssertionError("No raw binary supplier frames should be forwarded");
        }

        @Override
        public void close(int status, String reason) {
            open = false;
            closed.add(status);
        }

        @Override
        public boolean isOpen() {
            return open;
        }
    }

    private static final class Fixture implements AutoCloseable {
        final LlmRealtimeSocketTest.Supplier supplier = new LlmRealtimeSocketTest.Supplier();
        final HikariDataSource db;
        final JdbcApiTokenStore tokens;
        final ApiTokenRecord token;
        final String bearer;
        final String team;
        final LlmRegistry.Model model;
        final LlmUsageStore usage;
        final LlmRealtime realtime;

        Fixture(Duration sessionLimit, Duration idleLimit) throws Exception {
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
            var identity = new JdbcIdentityStore(db);
            identity.ensureBuiltInRoles();
            var owner = identity.createUser("realtime-owner", null, null, "hash", false, List.of());
            team = identity.createTeam("realtime-fixture", "", owner.id(), List.of())
                    .id();
            var provider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(), team, "mock", supplier.base().toString(), "openai", true, true, 0);
            registry.createProvider(provider, LlmRealtimeSocketTest.SECRET);
            model = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "alias",
                    provider.id(),
                    "supplier",
                    true,
                    0,
                    LlmRegistry.Capability.REALTIME);
            registry.createModel(model);
            var chat = new LlmRegistry.Model(
                    UUID.randomUUID().toString(), team, "chat", provider.id(), "supplier", true, 0);
            registry.createModel(chat);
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
            grants.issue(token, Set.of(model.id(), chat.id()));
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
                    Duration.ofSeconds(3),
                    1);
        }

        WebSocketEndpoint.Session connect(Peer peer) {
            var result = realtime.open(request(bearer, "model=alias"), peer);
            assertThat(result.rejection()).isNull();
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
                    realtime) {
                // Release the gateway before closing its usage store and supplier fixture.
            }
        }
    }
}
