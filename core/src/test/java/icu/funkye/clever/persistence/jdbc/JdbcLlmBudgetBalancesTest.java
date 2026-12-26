package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static icu.funkye.clever.llm.LlmSpendStore.Currency.EUR;
import static icu.funkye.clever.llm.LlmSpendStore.Currency.USD;
import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.statement;
import static java.math.BigDecimal.ONE;
import static java.math.BigDecimal.TEN;
import static java.math.BigDecimal.ZERO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcLlmBudgetBalancesTest {
    private static final LlmSpendStore.Window FIRST = new LlmSpendStore.Window(10, 20);
    private static final LlmSpendStore.Window SECOND = new LlmSpendStore.Window(20, 30);
    private static final String CALLER = "CALLER";
    private static final String SUBJECT = "caller";
    private static final JdbcLlmBudgetBalances.Ledger NO_READ = () -> {
        throw new AssertionError("Unexpected ledger read");
    };
    private static final LlmUsageStore.Key KEY = new LlmUsageStore.Key("request", 1);
    private HikariDataSource db;
    private String team;
    private Connection c;
    private JdbcLlmBudgetBalances balances;

    @BeforeEach
    void setup() throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        db = new HikariDataSource(cfg);
        new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
        team = new JdbcIdentityStore(db).createTeam("team", "", null, List.of()).id();
        c = db.getConnection();
        JdbcLlmQuotaStore.transaction(c);
        JdbcLlmSpendStore.lockTeam(c, team);
        balances = new JdbcLlmBudgetBalances(c, team);
    }

    @AfterEach
    void close() throws Exception {
        try (var pool = db;
                var connection = c) {
            connection.rollback();
        }
    }

    @Test
    void zeroPriceAtTheLimitIsAllowedOnlyForTheUtcDayTeamPolicy() throws Exception {
        var full = new LlmSpendStore.Totals(USD, TEN, ZERO, ZERO);
        assertThat(balances.reserve(CALLER, SUBJECT, 1, USD, FIRST, TEN, ZERO, () -> full))
                .isFalse();
        assertThat(balances.reserve(
                        CALLER,
                        SUBJECT,
                        1,
                        USD,
                        FIRST,
                        TEN,
                        ONE,
                        () -> new LlmSpendStore.Totals(USD, BigDecimal.valueOf(9), ZERO, ZERO)))
                .isTrue();
        assertThat(balances.reserve(CALLER, SUBJECT, 1, USD, FIRST, TEN, ZERO, NO_READ))
                .isFalse();
        assertThat(balances.reserve("TEAM", team, 1, USD, FIRST, TEN, ZERO, () -> full, true))
                .isTrue();
        assertThat(balances.reserve("TEAM", team, 1, USD, FIRST, TEN, ZERO, NO_READ, true))
                .isTrue();
        assertThat(balances.reserve("TEAM", team, 1, USD, FIRST, TEN, ONE, NO_READ, true))
                .isFalse();
    }

    @Test
    void aLateSettlementCannotConsumeANewWindowsHoldAndACurrencyChangeIsCold() throws Exception {
        assertThat(balances.reserve(
                        CALLER, SUBJECT, 1, USD, FIRST, TEN, ONE, () -> new LlmSpendStore.Totals(USD, ONE, ONE, ONE)))
                .isTrue();
        check(1, "USD", 10, "2", "2");
        var later = new LlmSpendStore.Totals(USD, ZERO, ZERO, ZERO);
        assertThat(balances.reserve(CALLER, SUBJECT, 1, USD, SECOND, TEN, ONE, () -> later))
                .isTrue();
        balances.settle(KEY, SUBJECT, "provider", null, 19, USD, ONE, TEN, false);
        assertThat(balances.reserve(
                        CALLER,
                        SUBJECT,
                        1,
                        USD,
                        SECOND,
                        TEN,
                        ONE,
                        () -> new LlmSpendStore.Totals(USD, ZERO, ONE, ZERO)))
                .isTrue();
        check(1, "USD", 20, "0", "2");
        assertThat(balances.reserve(
                        CALLER,
                        SUBJECT,
                        1,
                        EUR,
                        SECOND,
                        TEN,
                        ONE,
                        () -> new LlmSpendStore.Totals(EUR, ONE, ZERO, ZERO)))
                .isTrue();
        balances.settle(KEY, SUBJECT, "provider", null, 20, USD, ONE, TEN, false);
        check(1, "EUR", 20, "1", "1");
        balances.settle(KEY, SUBJECT, "provider", null, 20, EUR, ONE, TEN, false);
        check(1, "EUR", 20, "11", "0");
        assertThat(balances.reserve(CALLER, SUBJECT, 1, EUR, SECOND, TEN, ZERO, NO_READ))
                .isFalse();
    }

    @Test
    void interruptedRebuildAndReservationUnderflowDoNotCommitPartialChanges() throws Exception {
        assertThat(balances.reserve(
                        CALLER, SUBJECT, 1, USD, FIRST, TEN, ONE, () -> new LlmSpendStore.Totals(USD, ONE, ZERO, ONE)))
                .isTrue();
        var save = c.setSavepoint();
        JdbcLlmBudgetBalances.discard(c, team, CALLER, SUBJECT);
        assertThatThrownBy(() -> balances.reserve(CALLER, SUBJECT, 2, USD, FIRST, TEN, ONE, () -> {
                    throw new SQLException("interrupted");
                }))
                .isInstanceOf(SQLException.class)
                .hasMessage("interrupted");
        c.rollback(save);
        check(1, "USD", 10, "2", "1");
        assertThatThrownBy(() -> balances.settle(KEY, SUBJECT, "provider", null, 10, USD, TEN, ZERO, false))
                .isInstanceOf(SQLException.class);
        check(1, "USD", 10, "2", "1");
        balances.settle(KEY, SUBJECT, "provider", null, 10, USD, ONE, ZERO, false);
        check(1, "USD", 10, "2", "0");
    }

    @Test
    void changingFromDayToMonthRebuildsOverlappingHoldsAcrossDst() throws Exception {
        long at = java.time.Instant.parse("2026-03-08T07:30:00Z").toEpochMilli();
        var day = LlmSpendStore.Period.DAY.window(at, "America/New_York");
        var month = LlmSpendStore.Period.MONTH.window(at, "America/New_York");
        assertThat(day.resetsAtMs() - day.startsAtMs()).isEqualTo(23 * 3_600_000L);
        assertThat(balances.reserve(
                        CALLER, SUBJECT, 1, USD, day, TEN, ONE, () -> new LlmSpendStore.Totals(USD, ZERO, ZERO, ZERO)))
                .isTrue();
        assertThat(balances.reserve(
                        CALLER,
                        SUBJECT,
                        2,
                        USD,
                        month,
                        TEN,
                        ONE,
                        () -> new LlmSpendStore.Totals(USD, BigDecimal.valueOf(6), ONE, ONE)))
                .isTrue();
        check(2, "USD", month.startsAtMs(), "7", "2");
        balances.settle(KEY, SUBJECT, "provider", null, at, USD, ONE, new BigDecimal("0.25"), false);
        check(2, "USD", month.startsAtMs(), "7.25", "1");
        var april = LlmSpendStore.Period.MONTH.window(month.resetsAtMs(), "America/New_York");
        assertThat(balances.reserve(
                        CALLER,
                        SUBJECT,
                        2,
                        USD,
                        april,
                        TEN,
                        ONE,
                        () -> new LlmSpendStore.Totals(USD, ZERO, ZERO, ZERO)))
                .isTrue();
        check(2, "USD", april.startsAtMs(), "0", "1");
    }

    @Test
    void platformTrafficHasNoTeamOrBudgetProjection() throws Exception {
        JdbcLlmBudgetBalances.invalidate(c, LlmRegistry.PLATFORM);
        new JdbcLlmBudgetBalances(c, LlmRegistry.PLATFORM)
                .settle(KEY, SUBJECT, "provider", null, 10, USD, ONE, ONE, true);
        try (var s = c.createStatement();
                var row = s.executeQuery("SELECT COUNT(*) FROM clever_llm_budget_balance")) {
            assertThat(row.next()).isTrue();
            assertThat(row.getInt(1)).isZero();
        }
    }

    private void check(long version, String currency, long start, String posted, String pending) throws SQLException {
        try (var s = statement(
                        c,
                        "SELECT policy_version,currency,starts_at_ms,settled_amount,pending_amount FROM clever_llm_budget_balance WHERE team_id=?",
                        team);
                var row = s.executeQuery()) {
            assertThat(row.next()).isTrue();
            assertThat(row.getLong(1)).isEqualTo(version);
            assertThat(row.getString(2)).isEqualTo(currency);
            assertThat(row.getLong(3)).isEqualTo(start);
            assertThat(row.getBigDecimal(4)).isEqualByComparingTo(posted);
            assertThat(row.getBigDecimal(5)).isEqualByComparingTo(pending);
            assertThat(row.next()).isFalse();
        }
    }
}
