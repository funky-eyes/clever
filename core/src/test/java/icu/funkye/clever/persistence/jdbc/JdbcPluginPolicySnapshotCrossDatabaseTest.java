package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.DatabaseDialect;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPluginBindingStore;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Uses a disposable database: the snapshot loads the entire plugin policy catalog. */
class JdbcPluginPolicySnapshotCrossDatabaseTest {
    @Test
    void postgresCollationAndProductionFence() throws Exception {
        exercise("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysqlCollationAndProductionFence() throws Exception {
        exercise("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void exercise(String database, DatabaseDialect dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")), "disposable database required");
        String url = System.getenv("CLEVER_TEST_" + database + "_URL");
        assumeTrue(url != null && !url.isBlank(), "database not configured");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv("CLEVER_TEST_" + database + "_USER"));
        config.setPassword(System.getenv("CLEVER_TEST_" + database + "_PASSWORD"));
        try (HikariDataSource ds = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(ds, dialect).migrate();
            String suffix = UUID.randomUUID().toString();
            String team = "Team-" + suffix;
            String tool = "Tool-" + suffix;
            String agent = "Agent-" + suffix;
            var tools = new JdbcToolPluginBindingStore(ds);
            var agents = new JdbcA2AAgentPluginBindingStore(ds);
            tools.upsert(
                    List.of(
                            new ToolPluginBindingStore.Seed(team, "*", "wild", PluginMode.ENFORCE, 20, "{}", null),
                            new ToolPluginBindingStore.Seed(team, tool, "guard", PluginMode.ENFORCE, 10, "{}", null)),
                    List.of(),
                    "test");
            agents.upsert(
                    new A2AAgentPluginBindingStore.Seed(
                            team, agent, "guard", PluginMode.ENFORCE, 10, "{}", "fail", null),
                    "test");
            JdbcPluginPolicySnapshotLoader.Snapshot snapshot;
            try (Connection c = ds.getConnection()) {
                c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                c.setAutoCommit(false);
                snapshot = JdbcPluginPolicySnapshotLoader.load(
                        c, new JdbcPluginPolicySnapshotLoader.Capabilities(false, true, true));
                c.commit();
            }
            assertThat(snapshot.resolveTools(Set.of(team), tool)).isEqualTo(tools.resolve(Set.of(team), tool));
            assertThat(snapshot.resolveAgents(team, agent)).isEqualTo(agents.resolve(team, agent));
            String caseTeam = team.toUpperCase(Locale.ROOT);
            String caseTool = tool.toUpperCase(Locale.ROOT);
            String caseAgent = agent.toUpperCase(Locale.ROOT);
            var jdbcTools = tools.resolve(Set.of(caseTeam), caseTool);
            var jdbcAgents = agents.resolve(caseTeam, caseAgent);
            // MySQL's default collation commonly matches these aliases; PostgreSQL normally does not.
            // Determine this from the actual database rather than assuming a server-wide collation.
            if (!jdbcTools.isEmpty()) {
                assertThat(snapshot.resolveTools(Set.of(caseTeam), caseTool)).isEmpty();
            }
            if (!jdbcAgents.isEmpty()) {
                assertThat(snapshot.resolveAgents(caseTeam, caseAgent)).isEmpty();
            }
            assertThatThrownBy(() -> snapshot.requireProductionSafeResolution(true, false))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> snapshot.requireProductionSafeResolution(false, true))
                    .isInstanceOf(IllegalStateException.class);
        }
    }
}
