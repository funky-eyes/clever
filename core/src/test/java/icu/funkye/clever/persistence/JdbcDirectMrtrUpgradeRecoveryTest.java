package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.DirectProxyMrtrBinding;
import icu.funkye.clever.persistence.jdbc.JdbcDirectProxyMrtrStore;
import icu.funkye.clever.security.SecretCipher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Simulates a pre-v23 schema with durable Gateway records, then recovers by
 * applying the actual v23 migration and opening two independent JDBC Stores.
 *
 * <p>This is a synthetic H2 v22-shaped fixture, NOT an actual older Clever
 * executable or a substitute for PostgreSQL/MySQL release upgrade smoke.</p>
 */
class JdbcDirectMrtrUpgradeRecoveryTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String ARG_FINGERPRINT = "A:" + "a".repeat(64);

    @Test
    void migration23PreservesExistingGatewayAndEnablesDurableOneUseStateAcrossDialects() throws Exception {
        for (StandardDatabaseDialect dialect : StandardDatabaseDialect.values()) {
            String dbMode =
                    switch (dialect) {
                        case POSTGRESQL -> ";MODE=PostgreSQL";
                        case MYSQL -> ";MODE=MySQL";
                        case H2 -> "";
                    };
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:mrtr_v23_upgrade_"
                    + UUID.randomUUID().toString().replace("-", "") + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
                    + dbMode);
            JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(ds, dialect);
            migrator.migrate();

            String gatewayId = UUID.randomUUID().toString();
            try (Connection c = ds.getConnection();
                    PreparedStatement gateway = c.prepareStatement(
                            """
                         INSERT INTO clever_gateway
                         (id,name,url,transport,auth_type,enabled,visibility,remove_headers_json,
                          created_at,updated_at,version,gateway_mode)
                         VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                         """)) {
                gateway.setString(1, gatewayId);
                gateway.setString(2, "existing-registered-direct-proxy");
                gateway.setString(3, "https://upstream.example/mcp");
                gateway.setString(4, "streamable_http");
                gateway.setString(5, "open");
                gateway.setBoolean(6, true);
                gateway.setString(7, "private");
                gateway.setString(8, "[]");
                gateway.setLong(9, 1);
                gateway.setLong(10, 1);
                gateway.setLong(11, 17);
                gateway.setString(12, "direct_proxy");
                assertThat(gateway.executeUpdate()).isEqualTo(1);
            }

            // Mimic the absence of v23 on a stopped v22 installation. This
            // starts from the current migrated schema then undoes only the
            // additive v23 table and its two matching core history entries.
            // It intentionally does NOT claim a previous-binary upgrade run.
            try (Connection c = ds.getConnection();
                    Statement ddl = c.createStatement()) {
                ddl.executeUpdate("DROP TABLE clever_direct_mrtr_binding");
                assertThat(ddl.executeUpdate(
                                "DELETE FROM clever_schema_migration WHERE module_id='core' AND version=23"))
                        .isEqualTo(1);
                assertThat(ddl.executeUpdate("DELETE FROM clever_schema_version WHERE version=23"))
                        .isEqualTo(1);
            }
            migrator.migrate();
            // A restarted second node must see the same version and not run DDL twice.
            new JdbcSchemaMigrator(ds, dialect).migrate();

            try (Connection c = ds.getConnection();
                    PreparedStatement gateway = c.prepareStatement(
                            """
                         SELECT gateway_mode,version FROM clever_gateway WHERE id=?
                         """);
                    Statement history = c.createStatement()) {
                gateway.setString(1, gatewayId);
                try (ResultSet rs = gateway.executeQuery()) {
                    assertThat(rs.next())
                            .as("preserve Gateway after v23 on %s", dialect)
                            .isTrue();
                    assertThat(rs.getString(1)).isEqualTo("direct_proxy");
                    assertThat(rs.getLong(2)).isEqualTo(17);
                    assertThat(rs.next()).isFalse();
                }
                try (ResultSet rs = history.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration " + "WHERE module_id='core' AND version=23")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).isEqualTo(1);
                }
                try (ResultSet rs =
                        history.executeQuery("SELECT COUNT(*) FROM clever_schema_version WHERE version=23")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).isEqualTo(1);
                }
            }

            String localId = UUID.randomUUID().toString();
            String subject = "owner-" + UUID.randomUUID();
            long now = System.currentTimeMillis();
            String upstreamState = "private-upstream-resume-" + UUID.randomUUID();
            String key = Base64.getEncoder()
                    .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
            JdbcDirectProxyMrtrStore beforeRestart =
                    new JdbcDirectProxyMrtrStore(ds, SecretCipher.fromBase64(Optional.of(key)));
            ObjectNode pending = JSON.createObjectNode();
            pending.putObject("roots-1").put("method", "roots/list");
            beforeRestart.create(new DirectProxyMrtrBinding(
                    localId,
                    gatewayId,
                    17L,
                    "tool-alpha",
                    ARG_FINGERPRINT,
                    subject,
                    CredentialType.SESSION,
                    null,
                    upstreamState,
                    pending,
                    now,
                    now + 60_000L));

            // A different store/cipher reconstructs the encrypted state after
            // the schema upgrade and initial node restart; no in-memory cache.
            JdbcDirectProxyMrtrStore afterRestart =
                    new JdbcDirectProxyMrtrStore(ds, SecretCipher.fromBase64(Optional.of(key)));
            Principal owner = new Principal(subject, CredentialType.SESSION, Set.of("tools.execute"), Set.of(), false);
            DirectProxyMrtrBinding restored = afterRestart
                    .consumeOnce(localId, owner, gatewayId, 17L, "tool-alpha", ARG_FINGERPRINT, now + 1)
                    .orElseThrow();
            assertThat(restored.upstreamRequestState()).isEqualTo(upstreamState);
            assertThat(restored.inputRequests()).isEqualTo(pending);
            assertThat(restored.gatewayVersion()).isEqualTo(17L);
            assertThat(beforeRestart.consumeOnce(
                            localId, owner, gatewayId, 17L, "tool-alpha", ARG_FINGERPRINT, now + 2))
                    .isEmpty();

            try (Connection c = ds.getConnection();
                    PreparedStatement check = c.prepareStatement(
                            """
                         SELECT upstream_state_enc,consumed_at
                         FROM clever_direct_mrtr_binding WHERE id=?
                         """)) {
                check.setString(1, localId);
                try (ResultSet rs = check.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).doesNotContain(upstreamState).startsWith("v2:");
                    assertThat(rs.getLong(2)).isEqualTo(now + 1);
                    assertThat(rs.next()).isFalse();
                }
            }
        }
    }
}
