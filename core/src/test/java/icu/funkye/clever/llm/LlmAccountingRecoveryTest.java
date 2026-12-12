package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmAccountingRecoveryTest {
    @ParameterizedTest
    @CsvSource({"local,database", "database,local"})
    void onlyOriginalModeCanReplayUnconfirmedUsage(String original, String other, @TempDir Path temp) throws Exception {
        var directory = temp.toRealPath().resolve("journal");
        var settings = new HashMap<String, String>();
        settings.put("CLEVER_LLM_ACCOUNTING_MODE", original);
        settings.put("CLEVER_LLM_USAGE_JOURNAL_DIR", directory.toString());
        settings.put("CLEVER_LLM_USAGE_JOURNAL_KEY", Base64.getEncoder().encodeToString(new byte[32]));
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var metrics = PlatformRuntimeMetrics.disabled();
        try (var peer = new HikariDataSource(config);
                var interrupted = new HikariDataSource(config);
                var queue = new LlmUsageWriteQueue(metrics)) {
            new JdbcSchemaMigrator(peer, StandardDatabaseDialect.H2).migrate();
            var team = new JdbcIdentityStore(peer)
                    .createTeam("recovery", "", null, List.of())
                    .id();
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "wire", true, 1);
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            var writer = new JdbcLlmUsageStore(interrupted);
            var recovered = new JdbcLlmUsageStore(peer);
            try (var prices = new LlmPriceSnapshot(writer);
                    var node = LlmAsyncUsageStore.configured(writer, queue, prices, settings, "db", metrics)) {
                assertThat(node.begin(key, "caller", model, false, System.currentTimeMillis()))
                        .isTrue();
                interrupted.close();
                assertThat(node.finish(key, SUCCESS, new LlmUsageStore.Counts(3, 2, null, 5), 10, null))
                        .isEqualTo(original.equals("local"));
            }
            Path pending;
            try (var entries = Files.list(directory)) {
                pending = entries.filter(file -> file.toString().endsWith(".usage"))
                        .findFirst()
                        .orElseThrow();
            }
            try (var prices = new LlmPriceSnapshot(recovered)) {
                // Only the mode changes. A failed open must leave both the file and the database untouched.
                settings.put("CLEVER_LLM_ACCOUNTING_MODE", other);
                assertThatThrownBy(
                                () -> LlmAsyncUsageStore.configured(recovered, queue, prices, settings, "db", metrics)
                                        .close())
                        .isInstanceOf(IOException.class)
                        .hasMessage("Usage journal authentication failed");
                assertThat(pending).exists();
                assertThat(recovered.aggregate(team, null, null).pending())
                        .isEqualTo(original.equals("database") ? 1 : 0);
                assertThat(recovered.isSettled(key)).isFalse();

                settings.put("CLEVER_LLM_ACCOUNTING_MODE", original);
                try (var node = LlmAsyncUsageStore.configured(recovered, queue, prices, settings, "db", metrics)) {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (Files.exists(pending) && System.nanoTime() < deadline) Thread.sleep(10);
                    assertThat(pending).doesNotExist();
                    assertThat(recovered.isSettled(key)).isTrue();
                    var usage = recovered.aggregate(team, null, null);
                    assertThat(usage.attempts()).isOne();
                    assertThat(usage.total()).isEqualByComparingTo("5");
                }
            }
        }
    }
}
