package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.LlmSpendStore.AlertStatus.DELIVERED;
import static icu.funkye.clever.llm.LlmSpendStore.AlertStatus.FAILED;
import static icu.funkye.clever.llm.LlmSpendStore.AlertStatus.PENDING;
import static icu.funkye.clever.llm.LlmSpendStore.Scope.PROVIDER;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmBudgetDeliveryTest {
    private static final UpstreamTargetPolicy TARGETS = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);

    private record Post(
            String method, String contentType, List<String> keys, List<String> authorization, String body) {}

    private final LinkedBlockingQueue<Post> requests = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<Integer> replies = new LinkedBlockingQueue<>();
    private final AtomicInteger settlements = new AtomicInteger();
    private HikariDataSource db;
    private ApacheLlmTransport http;
    private HttpServer receiver;
    private JdbcLlmUsageStore usage;
    private LlmSpendStore peer;
    private String team;
    private LlmRegistry.Model model;
    private String timezone;
    private String url;
    private LlmSpendStore.Alert alert;

    @BeforeEach
    void settleOneThreshold() throws Exception {
        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        pool.setUsername("sa");
        db = new HikariDataSource(pool);
        new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
        usage = new JdbcLlmUsageStore(db);
        peer = new JdbcLlmUsageStore(db).spend();
        usage.observeSettledUsage(key -> settlements.incrementAndGet());
        team = new JdbcIdentityStore(db)
                .createTeam("budget", "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        registry.createProvider(
                new LlmRegistry.Provider(
                        "provider", team, "provider", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        model = new LlmRegistry.Model("model", team, "chat", "provider", "wire", true, 0);
        registry.createModel(model);
        new JdbcLlmQuotaStore(db)
                .replace(team, LlmQuotaStore.Scope.MODEL, "model", 0, new LlmQuotaStore.Limits(null, null, null, 10L));
        var rate = new BigDecimal("1000000");
        var usd = LlmSpendStore.Currency.USD;
        usage.spend()
                .replacePricing("provider", "wire", 0, new LlmSpendStore.Price(usd, rate, null, rate, BigDecimal.ONE));
        // Keep the daily budget away from midnight even when this test runs at the end of the UTC day.
        timezone = LocalTime.now(ZoneOffset.UTC).getHour() == 23 ? "Asia/Tokyo" : "UTC";
        peer.replaceScopedBudget(
                team,
                PROVIDER,
                "provider",
                new LlmSpendStore.ScopedBudget(
                        0,
                        usd,
                        BigDecimal.ONE,
                        LlmSpendStore.Enforcement.BLOCK,
                        List.of(100),
                        LlmSpendStore.Period.DAY,
                        timezone));
        var key = new LlmUsageStore.Key("private-attempt", 1);
        assertThat(usage.begin(key, "private-caller", model, false, System.currentTimeMillis()))
                .isTrue();
        assertThat(peer.alerts(team, 2)).isEmpty();
        var counts = new LlmUsageStore.Counts(1, 0, null, 1);
        assertThat(usage.finish(key, SUCCESS, counts, 1, null)).isTrue();
        assertThat(usage.finish(key, SUCCESS, counts, 1, null)).isFalse();
        var next = new LlmUsageStore.Key("denied", 1);
        assertThatThrownBy(() -> usage.begin(next, "private-caller", model, false, System.currentTimeMillis()))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        alert = peer.alerts(team, 2).getFirst();
        assertThat(alert.status()).isEqualTo(PENDING);
        assertThat(alert.attempts()).isZero();

        http = new ApacheLlmTransport(1, Duration.ofSeconds(2));
        receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/alerts", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                requests.add(new Post(
                        exchange.getRequestMethod(),
                        headers.getFirst("Content-Type"),
                        headers.get("Idempotency-Key"),
                        headers.get("Authorization"),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                Integer reply = replies.poll(12, TimeUnit.SECONDS);
                if (reply != null) exchange.sendResponseHeaders(reply, -1);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        receiver.start();
        url = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/alerts";
    }

    @AfterEach
    void stop() throws Exception {
        try (var database = db;
                var transport = http) {
            replies.offer(204);
            if (receiver != null) receiver.stop(0);
        }
    }

    @Test
    void transientFailureRetriesTheSameEventWithoutAnotherChargeOrConcurrentLease() throws Exception {
        try (var worker = LlmBudgetNotifier.configured(usage.spend(), http, TARGETS, url, "fixture")) {
            worker.start();
            worker.start();
            Post first = receive();
            assertThat(first.authorization()).containsExactly("Bearer fixture");
            assertThat(peer.claimPendingAlerts(1, 60_000)).isEmpty();
            replies.add(503);
            assertThat(receive()).isEqualTo(first);
            assertThat(peer.completeAlert(alert.id(), 1, true)).isFalse();
            replies.add(204);
            awaitStatus(DELIVERED, 2);
        }
        verifyAccounting(1);
    }

    @Test
    void closeDuringDeliveryRetainsTheLeaseAndAnotherWorkerCanResumeAfterExpiry() throws Exception {
        Post before;
        try (var worker = LlmBudgetNotifier.configured(usage.spend(), http, TARGETS, url, null)) {
            worker.start();
            before = receive();
            assertThat(before.authorization()).isNull();
        }
        replies.add(204);
        assertThat(peer.claimPendingAlerts(1, 60_000)).isEmpty();
        // Advance only this fixture's outstanding lease, as after a worker exit.
        update("UPDATE clever_llm_budget_alert SET next_attempt_ms=0 WHERE attempts=1 AND lease_active=TRUE");
        try (var recovered = LlmBudgetNotifier.configured(peer, http, TARGETS, url, " ")) {
            recovered.start();
            assertThat(receive()).isEqualTo(before);
            assertThat(usage.spend().completeAlert(alert.id(), 1, true)).isFalse();
            replies.add(200);
            awaitStatus(DELIVERED, 2);
        }
        verifyAccounting(1);
    }

    @Test
    void warningAllowsAnotherChargeWithoutReissuingTheWindowThreshold() throws Exception {
        peer.replaceScopedBudget(
                team,
                PROVIDER,
                "provider",
                new LlmSpendStore.ScopedBudget(
                        1,
                        LlmSpendStore.Currency.USD,
                        BigDecimal.ONE,
                        LlmSpendStore.Enforcement.WARN,
                        List.of(100),
                        LlmSpendStore.Period.DAY,
                        timezone));
        var next = new LlmUsageStore.Key("allowed", 1);
        assertThat(usage.begin(next, "private-caller", model, false, System.currentTimeMillis()))
                .isTrue();
        assertThat(usage.finish(next, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1), 1, null))
                .isTrue();
        assertThat(peer.alerts(team, 2)).containsExactly(alert);
        try (var worker = LlmBudgetNotifier.configured(peer, http, TARGETS, url, null)) {
            worker.start();
            receive();
            replies.add(202);
            awaitStatus(DELIVERED, 1);
        }
        verifyAccounting(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"policy", "refused", "timeout"})
    void finalFailureStopsRedelivery(String failure) throws Exception {
        update("UPDATE clever_llm_budget_alert SET attempts=5 WHERE attempts=0 AND lease_active=FALSE");
        boolean blocked = failure.equals("policy");
        var policy = blocked ? new UpstreamTargetPolicy(Set.of(), false) : TARGETS;
        try (var worker = LlmBudgetNotifier.configured(peer, http, policy, url, null)) {
            worker.start();
            if (!blocked) receive();
            if (failure.equals("refused")) replies.add(403);
            awaitStatus(FAILED, 6);
        }
        verifyAccounting(1);
    }

    private Post receive() throws Exception {
        var request = requests.poll(10, TimeUnit.SECONDS);
        assertThat(request).isNotNull();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.contentType()).isEqualTo("application/json");
        assertThat(request.keys()).containsExactly(alert.id());
        var body = OpenAiChatJson.JSON.readTree(request.body());
        assertThat(body)
                .isEqualTo(OpenAiChatJson.JSON
                        .createObjectNode()
                        .put("event", "llm.budget.threshold")
                        .put("id", alert.id())
                        .put("team_id", team)
                        .put("scope", "provider")
                        .put("subject_id", "provider")
                        .put("threshold_percent", 100)
                        .put("period", "day")
                        .put("starts_at_ms", alert.startsAtMs())
                        .put("resets_at_ms", alert.resetsAtMs())
                        .put("currency", "USD")
                        .put("limit", alert.limit().toPlainString())
                        .put("charged", alert.charged().toPlainString())
                        .put("created_at_ms", alert.createdAtMs()));
        return request;
    }

    private void update(String sql) throws Exception {
        try (var c = db.getConnection();
                var statement = c.createStatement()) {
            assertThat(statement.executeUpdate(sql)).isOne();
        }
    }

    private void awaitStatus(LlmSpendStore.AlertStatus status, int attempts) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(9);
        LlmSpendStore.Alert current;
        do {
            current = peer.alerts(team, 2).getFirst();
            if (current.status() == status) break;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        assertThat(current.id()).isEqualTo(alert.id());
        assertThat(current.status()).isEqualTo(status);
        assertThat(current.attempts()).isEqualTo(attempts);
        assertThat(current.nextAttemptAtMs()).isZero();
        assertThat(peer.completeAlert(current.id(), attempts, true)).isFalse();
    }

    private void verifyAccounting(int count) throws Exception {
        assertThat(requests).isEmpty();
        assertThat(peer.claimPendingAlerts(1, 60_000)).isEmpty();
        assertThat(peer.alerts(team, 2)).hasSize(1);
        assertThat(settlements).hasValue(count);
        var summary = usage.aggregate(team, null, null);
        assertThat(summary.requests()).isEqualTo(count);
        assertThat(summary.attempts()).isEqualTo(count);
        assertThat(summary.reported()).isEqualTo(count);
        assertThat(summary.total()).isEqualByComparingTo(BigDecimal.valueOf(count));
        var totals = peer.totals(team, null, null, "provider").getFirst();
        assertThat(totals.estimated()).isEqualByComparingTo(BigDecimal.valueOf(count));
        assertThat(totals.uncertain()).isZero();
        assertThat(totals.held()).isZero();
        // Only admissions in the current quota slot count if the second request crossed UTC midnight.
        try (var c = db.getConnection();
                var query = c.createStatement();
                var rows = query.executeQuery(
                        """
                SELECT q.day_used,COUNT(*) FROM clever_llm_quota q JOIN clever_llm_usage u
                ON u.model_id=q.target_id AND u.started_ms>=q.day_slot*86400000
                AND u.started_ms<(q.day_slot+1)*86400000 GROUP BY q.day_used
                """)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getBigDecimal(1)).isEqualByComparingTo(rows.getBigDecimal(2));
            assertThat(rows.next()).isFalse();
        }
    }
}
