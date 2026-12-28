package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.CLIENT_CLOSED;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class LlmEstimatedQuotaTest {
    private static final String EXCLUDE = "CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE";
    private static final String MODE = "CLEVER_LLM_ACCOUNTING_MODE";

    private static HikariDataSource database() {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        return new HikariDataSource(config);
    }

    @Test
    void aMissingReplayPolicyCannotCreateAPendingAttempt() throws Exception {
        try (var db = database()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var team = new JdbcIdentityStore(db)
                    .createTeam("replay", "", null, List.of())
                    .id();
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 1);
            var durable = new JdbcLlmUsageStore(db);
            var attempt = new LlmAccountingAttempt(
                    new LlmUsageStore.Key("missing", 1), "caller", model, false, 0, 1000, false, null, null);
            var event = attempt.event(
                    SUCCESS, new LlmUsageStore.Counts(3, 2, null, 5, null, true), null, 40, null, false, false);
            assertThatThrownBy(() -> durable.recordCompleted(event, null)).isInstanceOf(NullPointerException.class);
            assertThat(durable.aggregate(team, null, null).attempts()).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"database", "memory"})
    void exclusionLeavesUnknownUsageAudioAndProviderCountsAlone(String mode) throws Exception {
        try (var db = database()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            String team = new JdbcIdentityStore(db)
                    .createTeam("controls", "", null, List.of())
                    .id();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "https://example.invalid/v1", "openai", true, false, 0),
                    null);
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "gpt-4o", true, 0);
            registry.createModel(model);
            var limits = new LlmQuotaStore.Limits(8L, 1L, 10L, 10L);
            var target = new JdbcLlmQuotaSnapshot.Key(team, LlmQuotaStore.Scope.TARGET, model.providerId());
            var window = new JdbcLlmQuotaSnapshot.Window(1, limits, 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
            var quotas = new JdbcLlmQuotaSnapshot(Map.of(target, window), Map.of(), Map.of());
            new JdbcLlmQuotaStore(db).replace(team, LlmQuotaStore.Scope.TARGET, model.providerId(), 0, limits);
            var durable = new JdbcLlmUsageStore(db);
            var metrics = PlatformRuntimeMetrics.disabled();
            var countOnly = new LlmUsageStore.Key("count", 1);
            var audio = new LlmUsageStore.Key("audio", 1);
            var unknown = new LlmUsageStore.Key("unknown", 1);
            var zero = new LlmUsageStore.Key("zero", 1);
            var partial = new LlmUsageStore.Key("partial", 1);
            var keys = List.of(countOnly, audio, unknown, zero, partial);
            long start = System.currentTimeMillis();
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var store = LlmAsyncUsageStore.fromSettings(
                            durable,
                            queue,
                            prices,
                            CleverConfig.fromSystem(),
                            metrics,
                            Map.of(MODE, mode, EXCLUDE, "true"))) {
                for (var key : keys) {
                    var kind = key.equals(audio) ? LlmRoutingSignal.Kind.FUN_ASR : LlmRoutingSignal.Kind.CHAT;
                    var route = new LlmRoutingSignal.Attempt(kind, 1, 60_000, null).withQuotas(quotas);
                    assertThat(store.beginRoutedAdmission(
                                            key,
                                            "caller",
                                            model,
                                            key.equals(partial),
                                            start,
                                            60_000,
                                            key.equals(countOnly),
                                            route,
                                            null)
                                    .admitted())
                            .isTrue();
                    if (key.equals(audio))
                        assertThat(store.finishAudio(key, SUCCESS, 250L, 40, null, false))
                                .isTrue();
                    else if (key.equals(zero))
                        assertThat(store.finish(key, SUCCESS, new LlmUsageStore.Counts(0, 0, null, 0), 40, null))
                                .isTrue();
                    else if (key.equals(partial))
                        assertThat(store.finish(key, CLIENT_CLOSED, new LlmUsageStore.Counts(1, 1, null, 2), 40, 20L))
                                .isTrue();
                    else assertThat(store.finish(key, SUCCESS, null, 40, null)).isTrue();
                }
            }
            assertThat(durable.settledUsage(keys))
                    .extracting(
                            JdbcLlmUsageStore.SettledUsage::usageState,
                            JdbcLlmUsageStore.SettledUsage::totalTokens,
                            JdbcLlmUsageStore.SettledUsage::audioDurationMillis)
                    .containsExactlyInAnyOrder(
                            tuple("unavailable", null, null),
                            tuple("unavailable", null, null),
                            tuple("provider_reported", null, 250L),
                            tuple("provider_reported", 0L, null),
                            tuple("incomplete", 2L, null));
            try (var connection = db.getConnection();
                    var query = connection.createStatement();
                    var row = query.executeQuery("SELECT day_used FROM clever_llm_quota")) {
                assertThat(row.next()).isTrue();
                // Unknown token usage keeps one, a reported zero returns its unit and the interrupted call costs two.
                if (start / 86_400_000 == System.currentTimeMillis() / 86_400_000)
                    assertThat(row.getBigDecimal(1)).isEqualByComparingTo("3");
            }
        }
    }

    @Test
    void quotaPolicyKeepsRequestsAndReportedUsageSeparateFromEstimates() throws Exception {
        try (var db = database()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            exercise(db, null);
            for (var mode : List.of("memory", "database")) {
                exercise(db, Map.of(MODE, mode, EXCLUDE, "true"));
                exercise(db, Map.of(MODE, mode, EXCLUDE, "false"));
            }
        }
    }

    @Test
    void deferredInvalidEstimatesCannotEraseReservationsOrRequestCharges() throws Exception {
        try (var db = database()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            replayInvalidTotal(db);
        }
    }

    private static void replayInvalidTotal(HikariDataSource db) throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("bad-total-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        String provider = UUID.randomUUID().toString();
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "provider", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "chat", provider, "gpt-4o", true, 0);
        registry.createModel(model);
        var limits = new LlmQuotaStore.Limits(8L, 1L, 10L, 10L);
        new JdbcLlmQuotaStore(db).replace(team, LlmQuotaStore.Scope.TARGET, provider, 0, limits);
        var durable = new JdbcLlmUsageStore(db);
        String caller = UUID.randomUUID().toString();
        long start = System.currentTimeMillis();
        // An invalid signed total from an internal producer cannot qualify for estimate exclusion.
        for (var receipt : java.util.Arrays.asList(
                new LlmUsageStore.Counts(0, 0, null, -1, null, true), new LlmUsageStore.Counts(0, 0, null, 0), null)) {
            var attempt = new LlmAccountingAttempt(
                    new LlmUsageStore.Key(UUID.randomUUID().toString(), 1),
                    caller,
                    model,
                    false,
                    start,
                    60000,
                    false,
                    null,
                    null);
            attempt.quotaScopes = List.of(LlmQuotaStore.Scope.TARGET);
            var event = attempt.event(SUCCESS, receipt, null, 40, null, false, false);
            durable.recordCompleted(event, LlmEstimatedQuota.EXCLUDE);
            durable.recordCompleted(event, LlmEstimatedQuota.EXCLUDE);
        }
        try (var connection = db.getConnection();
                var query = connection.prepareStatement(
                        "SELECT requests_used,minute_used,day_used FROM clever_llm_quota WHERE team_id=?")) {
            query.setString(1, team);
            try (var rs = query.executeQuery()) {
                assertThat(rs.next()).isTrue();
                long end = System.currentTimeMillis();
                if (start / 86_400_000 == end / 86_400_000)
                    assertThat(rs.getBigDecimal(3)).isEqualByComparingTo("2");
                if (start / 60_000 == end / 60_000) {
                    assertThat(rs.getLong(1)).isEqualTo(3);
                    assertThat(rs.getBigDecimal(2)).isEqualByComparingTo("2");
                }
                assertThat(rs.next()).isFalse();
            }
        }
    }

    static void exercise(HikariDataSource db, Map<String, String> settings) throws Exception {
        boolean system = settings == null;
        if (system) settings = RuntimeSettings.getenv();
        boolean excluded = "true".equals(settings.get(EXCLUDE));
        boolean database = "database".equals(settings.get(MODE));
        if (excluded && !database) replayInvalidTotal(db);
        String team = new JdbcIdentityStore(db)
                .createTeam("estimates-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String caller = UUID.randomUUID().toString();
        long now = Instant.now().getEpochSecond();
        new JdbcApiTokenStore(db)
                .create(new ApiTokenRecord(
                        caller,
                        "principal-" + caller,
                        "estimate",
                        Set.of("llm.invoke"),
                        Set.of(team),
                        false,
                        now,
                        now + 3600,
                        null));
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        String provider = UUID.randomUUID().toString();
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "provider", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "model", provider, "gpt-4o", true, 0);
        registry.createModel(model);

        var limits = new LlmQuotaStore.Limits(8L, 1L, 21L, 21L);
        var window = new JdbcLlmQuotaSnapshot.Window(1, limits, 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var windows = new HashMap<JdbcLlmQuotaSnapshot.Key, JdbcLlmQuotaSnapshot.Window>();
        var quotas = new JdbcLlmQuotaStore(db);
        for (var scope : LlmQuotaStore.Scope.values()) {
            String target =
                    switch (scope) {
                        case CALLER -> caller;
                        case MODEL -> model.id();
                        case TARGET -> provider;
                    };
            quotas.replace(team, scope, target, 0, limits);
            windows.put(new JdbcLlmQuotaSnapshot.Key(team, scope, target), window);
        }
        var durable = new JdbcLlmUsageStore(db);
        var usd = LlmSpendStore.Currency.USD;
        durable.spend()
                .replacePricing(
                        provider,
                        model.providerModel(),
                        0,
                        new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        var budget = durable.spend().replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.valueOf(3)));
        for (String accounting : List.of("admission", "completion")) {
            // With exclusion, only the three-token receipt counts. One more unit must remain when spend denies us.
            long cap = excluded ? 4L : 21L;
            quotas.createPolicy(
                    team,
                    LlmQuotaPolicy.fromJson(
                            """
                    {"name":"%1$s","group_by":"caller",
                     "limits":{"tpm":%2$d,"tpd":%2$d,"token_accounting":"%1$s","window_type":"sliding"}}
                    """
                                    .formatted(accounting, cap)));
        }
        var combined = quotas.policies(team);
        assertThat(combined).hasSize(2);
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, null)
                .withQuotas(new JdbcLlmQuotaSnapshot(windows, Map.of(team, combined), Map.of()))
                .withBudgets(new JdbcLlmBudgetSnapshot(Map.of(team, budget), Map.of(), Map.of()));
        var observed = new ConcurrentLinkedQueue<LlmUsageStore.Key>();
        durable.observeSettledUsage(observed::add);
        var metrics = PlatformRuntimeMetrics.disabled();
        var first = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var cutoff = new LlmUsageStore.Key(first.requestId(), 2);
        var reported = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        long started = System.currentTimeMillis();
        try (var prices = new LlmPriceSnapshot(durable);
                var queue = new LlmUsageWriteQueue(metrics);
                var store = system
                        ? LlmAsyncUsageStore.fromSystem(durable, queue, prices, CleverConfig.fromSystem(), metrics)
                        : LlmAsyncUsageStore.fromSettings(
                                durable, queue, prices, CleverConfig.fromSystem(), metrics, settings)) {
            var admitted = store.beginRoutedAdmission(first, caller, model, false, started, 60000, false, route, null);
            assertThat(admitted.requests().remaining()).isEqualTo(7);
            assertThatThrownBy(() ->
                            store.beginRoutedAdmission(cutoff, caller, model, true, started, 60000, false, route, null))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
            assertThat(store.finish(first, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1, null, true), 41, null))
                    .isTrue();
            var retry = store.beginRoutedAdmission(cutoff, caller, model, true, started, 60000, false, route, null);
            assertThat(retry.admitted()).isTrue();
            if (started / 60_000 == System.currentTimeMillis() / 60_000)
                assertThat(retry.requests().remaining()).isEqualTo(6);
            assertThat(store.finish(
                            cutoff, CLIENT_CLOSED, new LlmUsageStore.Counts(12, 4, null, 16, null, true), 42, 20L))
                    .isTrue();
            assertThat(store.beginRoutedAdmission(reported, caller, model, false, started, 60000, false, route, null)
                            .admitted())
                    .isTrue();
            assertThat(store.finish(reported, SUCCESS, new LlmUsageStore.Counts(2, 1, null, 3), 43, null))
                    .isTrue();
            // A fourth reservation would cost 3.000003. It must fail on spend even with room for more tokens.
            if (System.currentTimeMillis() + 5_000 < budget.resetsAtMs()) {
                var over = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                assertThatThrownBy(() -> store.beginRoutedAdmission(
                                over, caller, model, false, started, 60000, false, route, null))
                        .isInstanceOf(LlmSpendStore.Exceeded.class);
            }
        }
        assertThat(durable.finish(cutoff, SUCCESS, null, 48, null)).isFalse();
        assertThat(observed).containsExactlyInAnyOrder(first, cutoff, reported);
        assertThat(durable.settledUsage(List.of(first, cutoff, reported)))
                .extracting(JdbcLlmUsageStore.SettledUsage::usageState, JdbcLlmUsageStore.SettledUsage::totalTokens)
                .containsExactlyInAnyOrder(
                        tuple("estimated", 1L), tuple("estimated_incomplete", 16L), tuple("provider_reported", 3L));
        var totals = durable.spend().totals(team, caller, model.id(), provider).getFirst();
        assertThat(totals.held()).isZero();
        assertThat(totals.uncertain()).isEqualByComparingTo("2");
        assertThat(totals.estimated()).isEqualByComparingTo("0.000003");
        var usage = durable.aggregate(team, caller, model.id());
        assertThat(usage.requests()).isEqualTo(2);
        assertThat(usage.attempts()).isEqualTo(3);
        assertThat(usage.pending()).isZero();
        assertThat(usage.reported()).isOne();
        assertThat(usage.incomplete()).isOne();
        assertThat(usage.estimates().attempts()).isEqualTo(2);
        assertThat(usage.estimates().successful()).isOne();
        assertThat(usage.estimates().total()).isEqualByComparingTo("17");
        assertThat(usage.total()).isEqualByComparingTo("20");

        long ended = System.currentTimeMillis();
        try (var connection = db.getConnection();
                var query = connection.prepareStatement(
                        "SELECT scope_kind,requests_used,minute_used,day_used FROM clever_llm_quota WHERE team_id=?")) {
            query.setString(1, team);
            try (var rows = query.executeQuery()) {
                int count = 0;
                while (rows.next()) {
                    String scope = rows.getString(1);
                    if (started / 60_000 == ended / 60_000) {
                        // Database admission keeps RPM and concurrency in the serving replica.
                        assertThat(rows.getLong(2)).as(scope).isEqualTo(database ? 0 : 3);
                        assertThat(rows.getBigDecimal(3)).as(scope).isEqualByComparingTo(excluded ? "3" : "20");
                    }
                    if (started / 86_400_000 == ended / 86_400_000)
                        assertThat(rows.getBigDecimal(4)).as(scope).isEqualByComparingTo(excluded ? "3" : "20");
                    count++;
                }
                assertThat(count).isEqualTo(3);
            }
        }
    }
}
