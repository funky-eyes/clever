package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.configuration.ImportStatusRecord;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerRecord;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Opt-in round trips on the disposable PostgreSQL/MySQL Storage Matrix databases. */
class JdbcJsonScopeCrossDatabaseTest {
    @Test
    void postgres() throws Exception {
        exercise("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysql() throws Exception {
        exercise("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void exercise(String engine, StandardDatabaseDialect dialect) throws Exception {
        String prefix = "CLEVER_TEST_" + engine + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank(), "disposable " + engine + " database is not configured");
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv(prefix + "USER"));
        config.setPassword(System.getenv(prefix + "PASSWORD"));
        config.setMaximumPoolSize(2);
        try (var ds = new HikariDataSource(config)) {
            // Discover the same complete migration set as the deployed server on shared test databases.
            new JdbcSchemaMigrator(ds, dialect).migrate();
            String id = UUID.randomUUID().toString().replace("-", "");
            var token = new ApiTokenRecord(
                    "t-" + id,
                    "subject",
                    "token-" + id,
                    Set.of("tools.read", "工具.read"),
                    Set.of("team-a", "团队"),
                    false,
                    1,
                    100,
                    null);
            var tokens = new JdbcApiTokenStore(ds);
            tokens.create(token);
            assertThat(tokens.find(token.jti())).contains(token);

            var workload = new WorkloadRecord(
                    "w-" + id,
                    WorkloadKind.AGENT,
                    "agent-" + id,
                    Set.of("tools.read", "工具.read"),
                    Set.of("team-a", "团队"),
                    Set.of(),
                    true,
                    "owner",
                    1,
                    1,
                    1);
            var workloads = new JdbcWorkloadStore(ds);
            workloads.create(workload);
            assertThat(workloads.get(workload.id())).contains(workload);

            var tags = List.of("tag", "标签", "quoted \"tag\"");
            var server = new ServerRecord(
                    "s-" + id,
                    "server-" + id,
                    null,
                    null,
                    tags,
                    true,
                    Visibility.PRIVATE,
                    null,
                    "owner",
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    1,
                    1,
                    0);
            var servers = new JdbcServerStore(ds);
            servers.create(server);
            assertThat(servers.get(server.id()).orElseThrow().tags()).isEqualTo(tags);

            var status = new ImportStatusRecord(
                    "i-" + id,
                    "subject",
                    "finished",
                    false,
                    "update",
                    1,
                    1,
                    0,
                    0,
                    0,
                    1,
                    List.of("错误"),
                    List.of("warning"),
                    1,
                    2,
                    2L);
            var statuses = new JdbcImportStatusStore(ds);
            statuses.upsert(status);
            assertThat(statuses.get(status.importId())).contains(status);
        }
    }
}
