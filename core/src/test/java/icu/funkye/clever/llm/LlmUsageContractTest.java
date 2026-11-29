package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.*;
import static org.assertj.core.api.Assertions.assertThat;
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
            var counts = new LlmUsageStore.Counts(8, 3, 2L, 11);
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
            assertThat(a.total()).isEqualByComparingTo("11");
            assertThat(reader.aggregate(team, "other", null).requests()).isZero();
            assertThat(reader.aggregate(team, null, "other").requests()).isZero();
            assertThat(reader.aggregate("other", "caller-a", "model-a").total()).isNull();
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
