package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LlmUsageContractTest {
    @Test
    void h2() throws Exception {
        contract(
                StandardDatabaseDialect.H2,
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE",
                "sa",
                "");
    }

    @Test
    void postgres() throws Exception {
        external(StandardDatabaseDialect.POSTGRESQL, "POSTGRES");
    }

    @Test
    void mysql() throws Exception {
        external(StandardDatabaseDialect.MYSQL, "MYSQL");
    }

    private void external(StandardDatabaseDialect dialect, String name) throws Exception {
        String prefix = "CLEVER_TEST_" + name + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        contract(dialect, url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"));
    }

    private void contract(StandardDatabaseDialect dialect, String url, String user, String password) throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(3);
        try (var db = new HikariDataSource(cfg);
                var replica = new HikariDataSource(cfg);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(db, dialect).migrate();
            String requestId = UUID.randomUUID().toString();
            var team = new JdbcIdentityStore(db)
                    .createTeam("usage-" + requestId, "", null, List.of())
                    .id();
            var model = new LlmRegistry.Model("model-a", team, "chat", "provider-a", "vendor-model", true, 1);
            var first = new LlmUsageStore.Key(requestId, 1);
            var retry = new LlmUsageStore.Key(requestId, 2);
            var writer = new JdbcLlmUsageStore(db);
            var reader = new JdbcLlmUsageStore(replica);
            var counts = new LlmUsageStore.Counts(8, 3, 2L, 11, 4L);
            assertThat(writer.begin(first, "caller-a", model, true, 1)).isTrue();
            assertThat(reader.begin(first, "caller-a", model, true, 1)).isFalse();
            assertThat(reader.aggregate(team, null, null).pending()).isOne();
            var gate = new CountDownLatch(1);
            var one = threads.submit(() -> {
                gate.await();
                return writer.finish(first, CLIENT_CLOSED, null, 14L, null);
            });
            var two = threads.submit(() -> {
                gate.await();
                return reader.finish(first, CLIENT_CLOSED, null, 14L, null);
            });
            gate.countDown();
            assertThat(one.get()).isNotEqualTo(two.get());
            assertThat(writer.begin(retry, "caller-a", model, false, 2)).isTrue();
            assertThat(reader.finish(retry, SUCCESS, counts, 50L, 30L)).isTrue();
            assertThat(writer.finish(retry, SUCCESS, counts, 500L, 300L)).isFalse();
            var a = reader.aggregate(team, "caller-a", "model-a");
            assertThat(a.requests()).isOne();
            assertThat(a.attempts()).isEqualTo(2);
            assertThat(a.incomplete()).isOne();
            assertThat(a.clientClosed()).isOne();
            assertThat(a.reported()).isOne();
            assertThat(a.firstContentEvents()).isOne();
            assertThat(a.input()).isEqualByComparingTo("8");
            assertThat(a.output()).isEqualByComparingTo("3");
            assertThat(a.cached()).isEqualByComparingTo("2");
            assertThat(a.cacheCreation()).isEqualByComparingTo("4");
            assertThat(a.total()).isEqualByComparingTo("11");
            assertThat(reader.aggregate(team, "other", null).requests()).isZero();
            assertThat(reader.aggregate(team, null, "other").requests()).isZero();
            assertThat(reader.aggregate("other", "caller-a", "model-a").total()).isNull();
            var recent = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            long recentStarted = System.currentTimeMillis();
            assertThat(writer.begin(recent, "caller-a", model, false, recentStarted))
                    .isTrue();
            assertThat(reader.finish(recent, SUCCESS, counts, 52L, 31L)).isTrue();
            try (var c = db.getConnection();
                    var update = c.prepareStatement(
                            "UPDATE clever_llm_usage SET route_started_ms=NULL WHERE request_id IN (?,?)")) {
                update.setString(1, requestId);
                update.setString(2, recent.requestId());
                assertThat(update.executeUpdate()).isEqualTo(3);
            }
            assertThat(reader.diagnostics(team, requestId)).isEmpty();
            assertThat(reader.aggregate(team, "caller-a", "model-a").attempts()).isEqualTo(3);
            assertThat(reader.diagnostics("other", recent.requestId())).isEmpty();
            assertThat(reader.diagnostics(team, recent.requestId()))
                    .containsExactly(new LlmUsageStore.Attempt(
                            1,
                            null,
                            "chat",
                            "provider-a",
                            "vendor-model",
                            null,
                            false,
                            recentStarted,
                            "SUCCESS",
                            "provider_reported",
                            52L,
                            31L,
                            8L,
                            3L,
                            11L));
            try (var c = replica.getConnection();
                    var q = c.prepareStatement(
                            "SELECT alias_name,provider_id,provider_model,duration_ns,first_content_ns FROM clever_llm_usage WHERE request_id=? AND attempt_no=2")) {
                q.setString(1, requestId);
                try (var r = q.executeQuery()) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getString(1)).isEqualTo("chat");
                    assertThat(r.getString(2)).isEqualTo("provider-a");
                    assertThat(r.getString(3)).isEqualTo("vendor-model");
                    assertThat(r.getLong(4)).isEqualTo(50L);
                    assertThat(r.getLong(5)).isEqualTo(30L);
                }
            }
            exerciseEstimates(db, writer, reader, team);
            exerciseSpending(db, writer, reader, threads, team, counts);
            exerciseRoutingSignals(db, replica, writer, reader, counts);
        }
    }

    private static void exerciseEstimates(HikariDataSource db, LlmUsageStore writer, LlmUsageStore reader, String team)
            throws Exception {
        String provider = UUID.randomUUID().toString();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "estimates", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "estimated", provider, "gpt-4o", true, 0);
        registry.createModel(model);
        new JdbcLlmQuotaStore(db)
                .replace(
                        team,
                        LlmQuotaStore.Scope.MODEL,
                        model.id(),
                        0,
                        new LlmQuotaStore.Limits(null, null, null, 100L));
        String request = UUID.randomUUID().toString();
        var complete = new LlmUsageStore.Key(request, 1);
        var cutoff = new LlmUsageStore.Key(request, 2);
        var estimate = new LlmUsageStore.Counts(12, 4, null, 16, null, true);
        for (var key : List.of(complete, cutoff)) {
            assertThat(writer.begin(key, "estimated-caller", model, true, System.currentTimeMillis()))
                    .isTrue();
            var outcome = key.equals(complete) ? SUCCESS : CLIENT_CLOSED;
            assertThat(reader.finish(key, outcome, estimate, 500, 25L)).isTrue();
            assertThat(writer.finish(key, outcome, estimate, 501, 26L)).isFalse();
        }
        var report = reader.aggregate(team, "estimated-caller", model.id(), model.providerId());
        assertThat(report.requests()).isOne();
        assertThat(report.reported()).isZero();
        assertThat(report.incomplete()).isOne();
        assertThat(report.total()).isEqualByComparingTo("32");
        assertThat(report.cached()).isNull();
        assertThat(report.estimates().successful()).isOne();
        assertThat(report.estimates().attempts()).isEqualTo(2);
        assertThat(report.estimates().input()).isEqualByComparingTo("24");
        assertThat(report.estimates().output()).isEqualByComparingTo("8");
        assertThat(report.estimates().total()).isEqualByComparingTo("32");
        try (var c = db.getConnection();
                var q = c.prepareStatement(
                        "SELECT day_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
            q.setString(1, team);
            q.setString(2, model.id());
            try (var rows = q.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getBigDecimal(1)).isEqualByComparingTo("32");
            }
        }
    }

    private static void exerciseSpending(
            HikariDataSource db,
            LlmUsageStore writer,
            LlmUsageStore reader,
            ExecutorService threads,
            String team,
            LlmUsageStore.Counts counts)
            throws Exception {
        String providerId = UUID.randomUUID().toString();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        registry.createProvider(
                new LlmRegistry.Provider(
                        providerId, team, "priced", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model =
                new LlmRegistry.Model(UUID.randomUUID().toString(), team, "priced", providerId, "wire/Model", true, 0);
        registry.createModel(model);
        new JdbcLlmQuotaStore(db)
                .replace(
                        team,
                        LlmQuotaStore.Scope.MODEL,
                        model.id(),
                        0,
                        new LlmQuotaStore.Limits(10L, null, null, null));
        var usd = LlmSpendStore.Currency.USD;
        var eur = LlmSpendStore.Currency.EUR;
        var spend = writer.spend();
        var peer = reader.spend();
        var price = new LlmSpendStore.Price(
                usd, new BigDecimal("100000"), new BigDecimal("50000"), new BigDecimal("200000"), BigDecimal.ONE);
        assertThat(spend.replacePricing(providerId, model.providerModel(), 0, price)
                        .version())
                .isOne();
        assertThat(peer.pricing(providerId, "wire/model").price()).isNull();
        spend.replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.ONE));
        var one = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var two = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var simultaneous = new CountDownLatch(1);
        var first = threads.submit(() -> {
            simultaneous.await();
            return allowed(writer, one, model);
        });
        var second = threads.submit(() -> {
            simultaneous.await();
            return allowed(reader, two, model);
        });
        simultaneous.countDown();
        boolean firstAdmitted = first.get();
        assertThat(second.get()).isNotEqualTo(firstAdmitted);
        var admitted = firstAdmitted ? one : two;
        assertThat(peer.budget(team).totals().held()).isEqualByComparingTo(BigDecimal.ONE);
        try (var c = db.getConnection();
                var query = c.prepareStatement(
                        "SELECT requests_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
            query.setString(1, team);
            query.setString(2, model.id());
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isOne();
            }
        }
        spend.replacePricing(
                providerId,
                model.providerModel(),
                1,
                new LlmSpendStore.Price(eur, BigDecimal.TEN, null, BigDecimal.TEN, BigDecimal.ONE));
        assertThat(reader.finish(admitted, SUCCESS, counts, 55, null)).isTrue();
        assertThat(writer.finish(admitted, SUCCESS, counts, 56, null)).isFalse();
        var state = peer.budget(team);
        assertThat(state.totals().estimated()).isEqualByComparingTo("1.3");
        assertThat(state.totals().held()).isEqualByComparingTo("0");
        assertThat(reader.aggregate(team, null, model.id()).attempts()).isOne();
        assertThatThrownBy(() -> peer.replaceBudget(team, new LlmSpendStore.Budget(1, eur, BigDecimal.TEN)))
                .isInstanceOf(LlmRegistry.Conflict.class);
        assertThatThrownBy(() -> writer.begin(
                        new LlmUsageStore.Key(UUID.randomUUID().toString(), 1), "caller-a", model, false, 0))
                .isInstanceOf(LlmSpendStore.PriceRequired.class);

        // Move a recorded charge into the preceding UTC day without waiting for midnight.
        try (var c = db.getConnection();
                var update = c.prepareStatement("UPDATE clever_llm_spend SET admitted_ms=? WHERE request_id=?")) {
            update.setLong(1, state.startsAtMs() - 1);
            update.setString(2, admitted.requestId());
            assertThat(update.executeUpdate()).isOne();
        }
        assertThat(peer.budget(team).totals().charged()).isEqualByComparingTo("0");
        peer.replaceBudget(team, new LlmSpendStore.Budget(1, eur, BigDecimal.ONE));
        var abandoned = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(writer.begin(abandoned, "caller-a", model, false, 0, 1)).isTrue();
        Thread.sleep(20);
        assertThat(peer.budget(team).totals().uncertain()).isEqualByComparingTo("1");
        assertThat(reader.finish(abandoned, UPSTREAM_ERROR, null, 75, null, true))
                .isTrue();
        assertThat(peer.budget(team).totals().charged()).isEqualByComparingTo("0");
        assertThat(peer.totals(team, null, model.id(), providerId)).anySatisfy(row -> {
            assertThat(row.currency()).isEqualTo(usd);
            assertThat(row.estimated()).isEqualByComparingTo("1.3");
        });
        var observed = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(writer.begin(observed, "caller-a", model, false, 0)).isTrue();
        assertThat(reader.finish(observed, SUCCESS, new LlmUsageStore.Counts(5, 4, null, 9, null, true), 80, 1L))
                .isTrue();
        var unresolved = peer.budget(team).totals();
        assertThat(unresolved.estimated()).isEqualByComparingTo("0");
        assertThat(unresolved.uncertain()).isEqualByComparingTo("1");
    }

    private static void exerciseRoutingSignals(
            HikariDataSource db,
            HikariDataSource replica,
            LlmUsageStore writer,
            LlmUsageStore reader,
            LlmUsageStore.Counts counts)
            throws Exception {
        var identities = new JdbcIdentityStore(db);
        String team = identities
                .createTeam("routing-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String foreign = identities
                .createTeam("routing-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String modelId = UUID.randomUUID().toString();
        String provider = UUID.randomUUID().toString();
        var cipher = SecretCipher.fromBase64(Optional.empty());
        var registry = new JdbcLlmRegistry(db, cipher);
        var peer = new JdbcLlmRegistry(replica, cipher);
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "priced-route", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var local = new LlmRegistry.Model(modelId, team, "alias", provider, "wire/Model", true, 0);
        var external = new LlmRegistry.Model(modelId, foreign, "alias", provider, "wire/Model", true, 0);
        var chat = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 7, 60_000, null);
        var messages = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.MESSAGES, 7, 60_000, null);
        var busy = List.of(routingRoute(local, LlmRegistry.RoutingStrategy.LEAST_BUSY));
        var latency = List.of(routingRoute(local, LlmRegistry.RoutingStrategy.LEAST_LATENCY));
        var cost = List.of(routingRoute(local, LlmRegistry.RoutingStrategy.LEAST_COST));
        var pending = admitRoute(writer, local, chat, true);
        var foreignPending = admitRoute(reader, external, chat, true);
        assertThat(peer.routingSignals(busy, LlmRoutingSignal.Kind.CHAT, false)
                        .get(provider)
                        .inFlight())
                .isOne();
        assertThat(reader.finish(pending, SUCCESS, counts, 500, 35L)).isTrue();
        assertThat(writer.finish(foreignPending, SUCCESS, counts, 20, 1L)).isTrue();
        assertThat(peer.routingSignals(busy, LlmRoutingSignal.Kind.CHAT, false)
                        .get(provider)
                        .inFlight())
                .isZero();
        assertThat(peer.routingSignals(latency, LlmRoutingSignal.Kind.CHAT, true)
                        .get(provider)
                        .latencyNanos())
                .isEqualTo(35.0);

        var sample = admitRoute(reader, local, chat, false);
        var quicker = admitRoute(writer, local, messages, false);
        var previous = admitRoute(
                writer, local, new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 6, 60_000, null), false);
        assertThat(writer.finish(sample, SUCCESS, counts, 80, null)).isTrue();
        assertThat(writer.finish(quicker, SUCCESS, counts, 1, null)).isTrue();
        assertThat(writer.finish(previous, SUCCESS, counts, 1, null)).isTrue();
        assertThat(peer.routingSignals(latency, LlmRoutingSignal.Kind.CHAT, false)
                        .get(provider)
                        .latencyNanos())
                .isEqualTo(80.0);
        var expired = admitRoute(writer, local, chat, false);
        try (var c = db.getConnection();
                var update = c.prepareStatement(
                        "UPDATE clever_llm_usage SET route_started_ms=0,route_expires_at_ms=0 WHERE team_id=?")) {
            update.setString(1, team);
            update.executeUpdate();
        }
        assertThat(expired).isNotNull();
        assertThat(peer.routingSignals(latency, LlmRoutingSignal.Kind.CHAT, false)
                        .get(provider)
                        .latencyNanos())
                .isNull();
        assertThat(peer.routingSignals(busy, LlmRoutingSignal.Kind.CHAT, false)
                        .get(provider)
                        .inFlight())
                .isZero();

        var price = new LlmSpendStore.Price(
                LlmSpendStore.Currency.USD, BigDecimal.TEN, null, BigDecimal.TEN, BigDecimal.ONE);
        writer.spend().replacePricing(provider, local.providerModel(), 0, price);
        var quote = peer.routingSignals(cost, LlmRoutingSignal.Kind.CHAT, false)
                .get(provider)
                .price();
        assertThat(quote.version()).isOne();
        writer.spend().replacePricing(provider, local.providerModel(), quote.version(), null);
        long attempts = reader.aggregate(team, null, modelId).attempts();
        assertThatThrownBy(() -> admitRoute(
                        reader,
                        local,
                        new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 7, 60_000, quote.version()),
                        false))
                .isInstanceOf(LlmSpendStore.PriceChanged.class);
        assertThat(writer.aggregate(team, null, modelId).attempts()).isEqualTo(attempts);
    }

    private static LlmUsageStore.Key admitRoute(
            LlmUsageStore store, LlmRegistry.Model model, LlmRoutingSignal.Attempt route, boolean streaming)
            throws Exception {
        var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(store.beginRouted(key, "caller", model, streaming, 0, 61_000, false, route))
                .isTrue();
        return key;
    }

    private static LlmRegistry.Route routingRoute(LlmRegistry.Model model, LlmRegistry.RoutingStrategy strategy) {
        return new LlmRegistry.Route(
                model.teamId(),
                model.name(),
                model.id(),
                model.version(),
                model.providerId(),
                7,
                "https://example.invalid/v1",
                0,
                "openai",
                strategy,
                1,
                LlmRetryPolicy.DEFAULT,
                null,
                model.providerModel());
    }

    private static boolean allowed(LlmUsageStore store, LlmUsageStore.Key key, LlmRegistry.Model model)
            throws Exception {
        try {
            return store.begin(key, "caller-a", model, false, 0);
        } catch (LlmSpendStore.Exceeded exhausted) {
            return false;
        }
    }

    @Test
    void requestAndAttemptMetricsHaveFixedDimensions() {
        var metrics = new PlatformRuntimeMetrics();
        var before = metrics.prometheus()
                .lines()
                .filter(s -> s.startsWith("clever_llm_"))
                .map(s -> s.split(" ")[0])
                .toList();
        for (int i = 0; i < 40; i++) {
            metrics.llmAttemptStarted(1);
            metrics.llmAttemptStarted(2);
            metrics.llmAttemptFinished(TIMEOUT, 110L, null);
            metrics.llmAttemptFinished(SUCCESS, 300L, 50L);
            metrics.llmKnownTokens(8, 3, 2L, 11);
        }
        String after = metrics.prometheus();
        assertThat(after.lines()
                        .filter(s -> s.startsWith("clever_llm_"))
                        .map(s -> s.split(" ")[0])
                        .toList())
                .isEqualTo(before);
        assertThat(after)
                .contains(
                        "clever_llm_requests_total 40\n",
                        "clever_llm_attempts_total 80\n",
                        "clever_llm_input_tokens_total 320\n",
                        "clever_llm_cached_tokens_total 80\n",
                        "clever_llm_total_tokens_total 440\n",
                        "clever_llm_first_content_seconds_count 40\n",
                        "clever_llm_attempt_duration_seconds_count 80\n");
    }
}
