package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.persistence.DatabaseDialect;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcToolSnapshotHashContractTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void h2() throws Exception {
        exercise(
                "jdbc:h2:mem:tool-hash-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                "sa",
                null,
                StandardDatabaseDialect.H2);
    }

    @Test
    void postgres() throws Exception {
        runExternal("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysql() throws Exception {
        runExternal("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void runExternal(String kind, DatabaseDialect dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String url = System.getenv("CLEVER_TEST_" + kind + "_URL");
        assumeTrue(url != null && !url.isBlank());
        exercise(
                url,
                System.getenv("CLEVER_TEST_" + kind + "_USER"),
                System.getenv("CLEVER_TEST_" + kind + "_PASSWORD"),
                dialect);
    }

    private static void exercise(String url, String user, String password, DatabaseDialect dialect) throws Exception {
        HikariConfig config = new HikariConfig();
        config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        config.setJdbcUrl(url);
        if (user != null) config.setUsername(user);
        if (password != null) config.setPassword(password);
        try (HikariDataSource db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, dialect).migrate();
            SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
            var registry = new JdbcRegistryStore(db, cipher);
            var local = new JdbcLocalCatalogStore(db, cipher);
            var agents = new JdbcA2AAgentStore(db, cipher);
            String p = UUID.randomUUID().toString().substring(0, 8);
            String gateway = p + "-g", tool = p + "-t", localId = p + "-l", agentId = p + "-a";
            String remoteName = p + "-remote", localName = p + "-local", agentName = p + "-agent";
            long now = System.currentTimeMillis();
            registry.createGateway(new GatewayRecord(
                    gateway,
                    p,
                    "https://example.invalid/mcp",
                    "streamable_http",
                    "open",
                    null,
                    true,
                    Visibility.PRIVATE,
                    null,
                    "owner",
                    Map.of(),
                    List.of(),
                    now,
                    now,
                    1,
                    0,
                    0,
                    0));
            try {
                registry.replaceSnapshot(
                        gateway,
                        List.of(new ToolRecord(
                                tool,
                                gateway,
                                remoteName,
                                null,
                                JSON.createObjectNode(),
                                null,
                                null,
                                null,
                                true,
                                Visibility.PRIVATE,
                                null,
                                "owner",
                                now,
                                now,
                                1)),
                        List.of(),
                        List.of());
                local.createTool(new LocalToolRecord(
                        localId,
                        localName,
                        null,
                        "https://example.invalid/local",
                        "GET",
                        null,
                        null,
                        JSON.createObjectNode(),
                        null,
                        null,
                        null,
                        JSON.createArrayNode(),
                        null,
                        null,
                        null,
                        null,
                        true,
                        Visibility.PRIVATE,
                        null,
                        "owner",
                        now,
                        now,
                        1));
                agents.create(new A2AAgentRecord(
                        agentId,
                        agentName,
                        "https://example.invalid/a2a",
                        "jsonrpc",
                        "1.0",
                        null,
                        List.of(),
                        "none",
                        null,
                        List.of(),
                        null,
                        true,
                        Visibility.PRIVATE,
                        null,
                        "owner",
                        now,
                        now,
                        1));
                var loader = new JdbcGatewayToolSnapshotLoader(db, cipher);
                var initial = loader.load();
                assertThat(initial.findToolsByName(remoteName)).hasSize(1);
                assertThat(initial.discovery().localToolsNamed(localName)).hasSize(1);
                assertThat(initial.discovery().agentsNamed(agentName)).hasSize(1);
                update(db, "clever_tool", tool, StableKeyHash.sha256("wrong-remote"));
                update(db, "clever_local_tool", localId, StableKeyHash.sha256("wrong-local"));
                update(db, "clever_a2a_agent", agentId, StableKeyHash.sha256("wrong-agent"));
                var corrupted = loader.load();
                assertThat(registry.findToolsByName(remoteName)).isEmpty();
                assertThat(local.findToolByName(localName)).isEmpty();
                assertThat(agents.findByName(agentName)).isEmpty();
                assertThat(corrupted.findToolsByName(remoteName)).isEmpty();
                assertThat(corrupted.discovery().localToolsNamed(localName)).isEmpty();
                assertThat(corrupted.discovery().agentsNamed(agentName)).isEmpty();
                assertThat(initial.sameData(corrupted)).isFalse();
                update(db, "clever_tool", tool, StableKeyHash.sha256(remoteName));
                update(db, "clever_local_tool", localId, StableKeyHash.sha256(localName));
                update(db, "clever_a2a_agent", agentId, StableKeyHash.sha256(agentName));
                var restored = loader.load();
                assertThat(corrupted.sameData(restored)).isFalse();
                assertThat(initial.sameData(restored)).isTrue();
                assertThat(restored.findToolsByName(remoteName)).hasSize(1);
                assertThat(restored.discovery().localToolsNamed(localName)).hasSize(1);
                assertThat(restored.discovery().agentsNamed(agentName)).hasSize(1);
                update(db, "clever_tool", tool, StableKeyHash.sha256(remoteName).toUpperCase(java.util.Locale.ROOT));
                assertThatThrownBy(loader::load)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Invalid persisted lookup hash");
            } finally {
                try (var c = db.getConnection()) {
                    for (String[] entry : List.of(
                            new String[] {"clever_local_tool", localId},
                            new String[] {"clever_a2a_agent", agentId},
                            new String[] {"clever_gateway", gateway})) {
                        try (var ps = c.prepareStatement("DELETE FROM " + entry[0] + " WHERE id=?")) {
                            ps.setString(1, entry[1]);
                            ps.executeUpdate();
                        }
                    }
                }
            }
        }
    }

    private static void update(HikariDataSource db, String table, String id, String hash) throws Exception {
        try (var c = db.getConnection();
                var ps = c.prepareStatement("UPDATE " + table + " SET name_hash=? WHERE id=?")) {
            ps.setString(1, hash);
            ps.setString(2, id);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }
}
