package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.ServiceLoader;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcSchemaMigratorTest {
    @Test
    void existingLlmAliasDefaultsToChatWhenCapabilityIsAdded() throws Exception {
        DataSource ds =
                dataSource("jdbc:h2:mem:llm-capability-upgrade;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        var dialect = StandardDatabaseDialect.H2;
        var llm = new LlmJdbcModule();
        var previous = new JdbcMigrationModule() {
            @Override
            public String id() {
                return llm.id();
            }

            @Override
            public List<JdbcMigration> migrations(DatabaseDialect requestedDialect) {
                return llm.migrations(requestedDialect).stream()
                        .filter(m -> m.version() <= 5)
                        .toList();
            }
        };
        var modules = ServiceLoader.load(JdbcMigrationModule.class).stream()
                .map(ServiceLoader.Provider::get)
                .map(module -> module.id().equals(previous.id()) ? previous : module)
                .toList();
        new JdbcSchemaMigrator(ds, dialect, modules).migrate();
        var team = new JdbcIdentityStore(ds).createTeam("legacy-llm", "", null, List.of());
        try (var c = ds.getConnection();
                var provider = c.prepareStatement(
                        """
                        INSERT INTO clever_llm_provider(id,team_id,name,base_url,adapter,enabled,version)
                        VALUES('legacy-provider',?,'hosted','https://api.example/v1','openai',TRUE,2)
                        """);
                var model = c.prepareStatement(
                        """
                        INSERT INTO clever_llm_model(id,team_id,name,provider_id,provider_model,enabled,version)
                        VALUES('legacy-model',?,'public-chat','legacy-provider','wire-model',TRUE,7)
                        """)) {
            provider.setString(1, team.id());
            provider.executeUpdate();
            model.setString(1, team.id());
            model.executeUpdate();
        }
        new JdbcSchemaMigrator(ds, dialect).migrate();
        try (var c = ds.getConnection();
                var query = c.prepareStatement(
                        """
                        SELECT name,provider_model,version,capability FROM clever_llm_model WHERE id='legacy-model'
                        """);
                var row = query.executeQuery()) {
            assertThat(row.next()).isTrue();
            assertThat(row.getString(1)).isEqualTo("public-chat");
            assertThat(row.getString(2)).isEqualTo("wire-model");
            assertThat(row.getInt(3)).isEqualTo(7);
            assertThat(row.getString(4)).isEqualTo("chat");
            assertThat(row.next()).isFalse();
        }
    }

    @Test
    void concurrentH2CompatibilityModeMigrationsAreSerialized() throws Exception {
        for (StandardDatabaseDialect dialect : StandardDatabaseDialect.values()) {
            String mode = dialect == StandardDatabaseDialect.POSTGRESQL
                    ? ";MODE=PostgreSQL"
                    : dialect == StandardDatabaseDialect.MYSQL ? ";MODE=MySQL" : "";
            DataSource ds = dataSource(
                    "jdbc:h2:mem:concurrent-" + dialect.name() + mode + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
            var executor = java.util.concurrent.Executors.newFixedThreadPool(3);
            var ready = new java.util.concurrent.CountDownLatch(3);
            var start = new java.util.concurrent.CountDownLatch(1);
            try {
                var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                for (int i = 0; i < 3; i++) {
                    futures.add(executor.submit(() -> {
                        ready.countDown();
                        if (!start.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IllegalStateException("migration start barrier timed out");
                        }
                        new JdbcSchemaMigrator(ds, dialect).migrate();
                        return null;
                    }));
                }
                assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                start.countDown();
                for (var future : futures) future.get(60, java.util.concurrent.TimeUnit.SECONDS);
                assertMigrationHistory(ds);
            } finally {
                start.countDown();
                executor.shutdownNow();
                assertThat(executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
            }
        }
    }

    @Test
    void schemaIsIdempotentInPostgresCompatibilityMode() throws Exception {
        DataSource ds = dataSource("jdbc:h2:mem:schema-pg;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(ds, StandardDatabaseDialect.POSTGRESQL);
        migrator.migrate();
        migrator.migrate();
        assertPortableHashColumns(ds);
        assertCatalogDescriptorColumns(ds);
        assertProviderNeutralServerAssociation(ds);
        assertAuditArchiveReceiptSchema(ds);
        assertProviderAwareTaskBinding(ds);
        assertProviderNeutralTaskBinding(ds);
        assertTaskRuntimeVersionColumns(ds);
        assertTaskExpiryIndexes(ds);
        assertDirectMrtrStateSchema(ds);
        assertPasswordResetSchema(ds);
        assertNotificationPublishFence(ds);
        assertNotificationOutbox(ds);
        assertNotificationJournalRetentionClock(ds);
        assertMigrationHistory(ds);
    }

    @Test
    void schemaIsIdempotentInMysqlCompatibilityMode() throws Exception {
        DataSource ds = dataSource("jdbc:h2:mem:schema-mysql;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL);
        migrator.migrate();
        migrator.migrate();
        assertPortableHashColumns(ds);
        assertCatalogDescriptorColumns(ds);
        assertFederatedCatalogJsonColumnsExceedMysqlTextLimit(ds);
        assertProviderNeutralServerAssociation(ds);
        assertAuditArchiveReceiptSchema(ds);
        assertProviderAwareTaskBinding(ds);
        assertProviderNeutralTaskBinding(ds);
        assertTaskRuntimeVersionColumns(ds);
        assertTaskExpiryIndexes(ds);
        assertDirectMrtrStateSchema(ds);
        assertPasswordResetSchema(ds);
        assertNotificationPublishFence(ds);
        assertNotificationOutbox(ds);
        assertNotificationJournalRetentionClock(ds);
        assertMigrationHistory(ds);
    }

    @Test
    void serverIncarnationMigrationBackfillsExistingRowsAndIsIdempotent() throws Exception {
        for (StandardDatabaseDialect dialect : StandardDatabaseDialect.values()) {
            String mode = dialect == StandardDatabaseDialect.POSTGRESQL
                    ? ";MODE=PostgreSQL"
                    : dialect == StandardDatabaseDialect.MYSQL ? ";MODE=MySQL" : "";
            DataSource ds = dataSource("jdbc:h2:mem:server-incarnation-" + dialect.name() + mode
                    + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
            JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(ds, dialect);
            migrator.migrate();
            try (Connection c = ds.getConnection();
                    Statement s = c.createStatement()) {
                s.execute("DROP TABLE clever_server_incarnation");
                s.executeUpdate("DELETE FROM clever_schema_migration WHERE module_id='core' AND version=24");
                s.executeUpdate("DELETE FROM clever_schema_version WHERE version=24");
                s.executeUpdate(
                        "INSERT INTO clever_server (id,name,tags_json,enabled,visibility,created_at,updated_at,version) "
                                + "VALUES ('existing','existing','[]',TRUE,'public',1,1,0)");
            }
            migrator.migrate();
            String incarnation;
            try (Connection c = ds.getConnection();
                    Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery(
                            "SELECT incarnation FROM clever_server_incarnation WHERE server_id='existing'")) {
                assertThat(rs.next()).isTrue();
                incarnation = rs.getString(1);
                assertThat(java.util.UUID.fromString(incarnation).toString()).isEqualTo(incarnation);
                assertThat(rs.next()).isFalse();
            }
            migrator.migrate();
            try (Connection c = ds.getConnection();
                    Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery(
                            "SELECT incarnation FROM clever_server_incarnation WHERE server_id='existing'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo(incarnation);
            }
        }
    }

    @Test
    void callerLifecycleMigrationKeepsExistingTokensActive() throws Exception {
        DataSource ds = dataSource("jdbc:h2:mem:caller-lifecycle-v25;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2);
        migrator.migrate();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM clever_schema_migration WHERE module_id='core' AND version=25");
            s.executeUpdate("DELETE FROM clever_schema_version WHERE version=25");
            s.execute("ALTER TABLE clever_api_token DROP COLUMN suspended");
            s.execute("ALTER TABLE clever_api_token DROP COLUMN llm_version");
            s.executeUpdate(
                    """
                    INSERT INTO clever_api_token
                    (jti,subject,name,subject_name_hash,permissions_json,teams_json,is_admin,issued_at,expires_at)
                    VALUES ('pre-v25','owner','caller','legacy-token-hash','["llm.invoke"]','[]',FALSE,1,4102444800)
                    """);
        }
        migrator.migrate();
        migrator.migrate();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT suspended,llm_version,revoked_at,expires_at FROM clever_api_token WHERE jti='pre-v25'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean(1)).isFalse();
            assertThat(rs.getLong(2)).isZero();
            assertThat(rs.getObject(3)).isNull();
            assertThat(rs.getLong(4)).isEqualTo(4_102_444_800L);
        }
    }

    @Test
    void migration22UpgradesCatalogDefaultsIdempotentlyAcrossDialects() throws Exception {
        for (StandardDatabaseDialect dialect : List.of(
                StandardDatabaseDialect.POSTGRESQL, StandardDatabaseDialect.MYSQL, StandardDatabaseDialect.H2)) {
            String compat = dialect == StandardDatabaseDialect.POSTGRESQL
                    ? ";MODE=PostgreSQL"
                    : dialect == StandardDatabaseDialect.MYSQL ? ";MODE=MySQL" : "";
            DataSource ds = dataSource("jdbc:h2:mem:gateway-mode-v22-" + dialect.name() + compat
                    + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
            JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(ds, dialect);
            migrator.migrate();
            try (Connection c = ds.getConnection();
                    Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM clever_schema_migration WHERE module_id='core' AND version=22");
                s.executeUpdate("DELETE FROM clever_schema_version WHERE version=22");
                s.execute("ALTER TABLE clever_gateway DROP COLUMN gateway_mode");
            }
            migrator.migrate();
            migrator.migrate();
            try (Connection c = ds.getConnection();
                    Statement s = c.createStatement()) {
                s.executeUpdate(
                        """
                        INSERT INTO clever_gateway
                        (id,name,url,transport,auth_type,enabled,visibility,remove_headers_json,
                         created_at,updated_at,version)
                        VALUES ('mode-default','mode-default','https://example.test','streamable-http',
                                'open',TRUE,'public','[]',1,1,0)
                        """);
                try (ResultSet rs = s.executeQuery("SELECT gateway_mode FROM clever_gateway WHERE id='mode-default'")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).isEqualTo("catalog");
                }
            }
        }
    }

    @Test
    void oauthStateBindingMigrationFailsClosedAndEnforcesNotNullAcrossSupportedDialects() throws Exception {
        for (StandardDatabaseDialect dialect : StandardDatabaseDialect.values()) {
            String url =
                    switch (dialect) {
                        case POSTGRESQL ->
                            "jdbc:h2:mem:oauth-issuer-pg;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE";
                        case MYSQL ->
                            "jdbc:h2:mem:oauth-issuer-mysql;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE";
                        case H2 -> "jdbc:h2:mem:oauth-issuer-h2;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE";
                    };
            DataSource ds = dataSource(url);
            try (Connection c1 = ds.getConnection();
                    Statement s = c1.createStatement()) {
                s.execute(
                        """
                        CREATE TABLE clever_oauth_state (
                          id INTEGER PRIMARY KEY,
                          client_id VARCHAR(4096),
                          authorization_response_iss_required BOOLEAN
                        )
                        """);
                s.executeUpdate(
                        """
                        INSERT INTO clever_oauth_state
                        (id,client_id,authorization_response_iss_required)
                        VALUES (1,NULL,NULL)
                        """);
                s.executeUpdate(
                        """
                        INSERT INTO clever_oauth_state
                        (id,client_id,authorization_response_iss_required)
                        VALUES (2,'client-2',FALSE)
                        """);
            }

            JdbcMigration migration = new OAuthJdbcModule()
                    .migrations(dialect).stream()
                            .filter(candidate -> candidate.version() == 6)
                            .findFirst()
                            .orElseThrow();
            try (Connection c1 = ds.getConnection()) {
                migration.step().apply(c1);
            }

            try (Connection c1 = ds.getConnection();
                    Statement s = c1.createStatement();
                    ResultSet rs = s.executeQuery("SELECT id,client_id,authorization_response_iss_required "
                            + "FROM clever_oauth_state ORDER BY id")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("id")).isEqualTo(2);
                assertThat(rs.getString("client_id")).isEqualTo("client-2");
                assertThat(rs.getBoolean("authorization_response_iss_required")).isFalse();
                assertThat(rs.wasNull()).isFalse();
                assertThat(rs.next()).isFalse();
            }
            try (Connection c1 = ds.getConnection();
                    Statement s = c1.createStatement()) {
                assertThatThrownBy(
                                () -> s.executeUpdate(
                                        """
                        INSERT INTO clever_oauth_state
                        (id,client_id,authorization_response_iss_required)
                        VALUES (3,NULL,FALSE)
                        """))
                        .isInstanceOf(SQLException.class);
                assertThatThrownBy(
                                () -> s.executeUpdate(
                                        """
                        INSERT INTO clever_oauth_state
                        (id,client_id,authorization_response_iss_required)
                        VALUES (4,'client-4',NULL)
                        """))
                        .isInstanceOf(SQLException.class);
            }
        }
    }

    @Test
    void migration19RedactsPreviouslyPersistedNotificationFailureMessages() throws Exception {
        DataSource ds = dataSource(
                "jdbc:h2:mem:schema-notification-redaction;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(ds, StandardDatabaseDialect.POSTGRESQL);
        migrator.migrate();

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    """
                    INSERT INTO clever_notification_outbox
                    (event_type,required_permission,visibility,server_ids_json,created_at,next_attempt_at,last_error)
                    VALUES ('TOOLS_LIST_CHANGED','tools.read','public','[]',1,1,
                            'JsonParseException: super-secret-payload')
                    """);
            assertThat(s.executeUpdate("DELETE FROM clever_schema_migration WHERE module_id='core' AND version=19"))
                    .isEqualTo(1);
            assertThat(s.executeUpdate("DELETE FROM clever_schema_version WHERE version=19"))
                    .isEqualTo(1);
        }

        migrator.migrate();

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT last_error FROM clever_notification_outbox")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("redacted");
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void migration21BackfillsTaskRuntimeVersionWithFloorSemantics() throws Exception {
        DataSource ds = dataSource(
                "jdbc:h2:mem:schema-task-runtime-precision;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(ds, StandardDatabaseDialect.POSTGRESQL);
        migrator.migrate();

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    """
                    INSERT INTO clever_provider_task_binding
                    (id,provider_type,provider_id,provider_task_id_enc,source_method,required_permission,visibility,
                     created_at,updated_at,upstream_updated_at)
                    VALUES ('task-positive','mcp_gateway','g1','opaque','tools/call','tools.execute','public',
                            1,1,1001)
                    """);
            s.executeUpdate(
                    """
                    INSERT INTO clever_provider_task_binding
                    (id,provider_type,provider_id,provider_task_id_enc,source_method,required_permission,visibility,
                     created_at,updated_at,upstream_updated_at)
                    VALUES ('task-negative','mcp_gateway','g1','opaque','tools/call','tools.execute','public',
                            1,1,-1)
                    """);
            s.executeUpdate(
                    """
                    INSERT INTO clever_provider_task_binding
                    (id,provider_type,provider_id,provider_task_id_enc,source_method,required_permission,visibility,
                     created_at,updated_at,upstream_updated_at,upstream_updated_at_seconds,upstream_updated_at_nanos)
                    VALUES ('task-partial','mcp_gateway','g1','opaque','tools/call','tools.execute','public',
                            1,1,2501,2,NULL)
                    """);
            assertThat(s.executeUpdate("DELETE FROM clever_schema_migration WHERE module_id='core' AND version=21"))
                    .isEqualTo(1);
            assertThat(s.executeUpdate("DELETE FROM clever_schema_version WHERE version=21"))
                    .isEqualTo(1);
        }

        migrator.migrate();

        try (Connection c = ds.getConnection();
                var ps = c.prepareStatement("SELECT upstream_updated_at_seconds,upstream_updated_at_nanos"
                        + " FROM clever_provider_task_binding WHERE id=?")) {
            ps.setString(1, "task-positive");
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1)).isEqualTo(1L);
                assertThat(rs.getInt(2)).isEqualTo(1_000_000);
            }
            ps.setString(1, "task-negative");
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1)).isEqualTo(-1L);
                assertThat(rs.getInt(2)).isEqualTo(999_000_000);
            }
            ps.setString(1, "task-partial");
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1)).isEqualTo(2L);
                assertThat(rs.getInt(2)).isEqualTo(501_000_000);
            }
        }
    }

    @Test
    void longResourceUriUniquenessUsesFixedWidthHash() throws Exception {
        DataSource ds = dataSource("jdbc:h2:mem:schema-long-uri;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL).migrate();
        String uri = "https://example.test/" + "x".repeat(6000);
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_gateway(id,name,url,transport,auth_type,enabled,visibility,remove_headers_json,created_at,updated_at,version) "
                            + "VALUES('g1','g1','https://upstream','streamable_http','open',TRUE,'private','[]',1,1,0)");
            String hash = StableKeyHash.sha256(uri);
            s.executeUpdate(
                    "INSERT INTO clever_resource(id,gateway_id,uri,uri_hash,enabled,visibility,created_at,updated_at,version) VALUES "
                            + "('r1','g1','" + uri + "','" + hash + "',TRUE,'private',1,1,0)");
            assertThatThrownBy(() -> s.executeUpdate(
                            "INSERT INTO clever_resource(id,gateway_id,uri,uri_hash,enabled,visibility,created_at,updated_at,version) VALUES "
                                    + "('r2','g1','" + uri + "','" + hash + "',TRUE,'private',1,1,0)"))
                    .isInstanceOf(SQLException.class);
        }
    }

    @Test
    void protocolNamesUseCaseStableHashesInsteadOfDatabaseCollation() throws Exception {
        DataSource ds =
                dataSource("jdbc:h2:mem:schema-protocol-names;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL).migrate();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_gateway(id,name,url,transport,auth_type,enabled,visibility,remove_headers_json,created_at,updated_at,version) "
                            + "VALUES('g1','g1','https://upstream','streamable_http','open',TRUE,'private','[]',1,1,0)");
            insertTool(c, "t1", "CaseTool");
            insertTool(c, "t2", "casetool");
            assertThatThrownBy(() -> insertTool(c, "t3", "CaseTool")).isInstanceOf(SQLException.class);
        }
    }

    private static void assertPasswordResetSchema(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery(
                    "SELECT token_hash,user_id,user_version,expires_at,consumed_at,created_at FROM clever_password_reset_token WHERE 1=0")) {
                assertThat(rs.getMetaData().getColumnCount()).isEqualTo(6);
            }
            try (ResultSet rs = s.executeQuery(
                    "SELECT identifier_hash,window_started_at,request_count,updated_at FROM clever_password_reset_rate WHERE 1=0")) {
                assertThat(rs.getMetaData().getColumnCount()).isEqualTo(4);
            }
        }
    }

    private static void assertCatalogDescriptorColumns(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            for (String table : java.util.List.of("clever_tool", "clever_resource", "clever_prompt")) {
                try (ResultSet rs = s.executeQuery("SELECT descriptor_json FROM " + table + " WHERE 1=0")) {
                    assertThat(rs.getMetaData().getColumnCount()).isEqualTo(1);
                }
            }
        }
    }

    private static void assertFederatedCatalogJsonColumnsExceedMysqlTextLimit(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            for (String[] target : java.util.List.of(
                    new String[] {"clever_tool", "input_schema"},
                    new String[] {"clever_tool", "descriptor_json"},
                    new String[] {"clever_resource", "descriptor_json"},
                    new String[] {"clever_prompt", "arguments_json"},
                    new String[] {"clever_prompt", "descriptor_json"})) {
                try (ResultSet rs = s.executeQuery("SELECT " + target[1] + " FROM " + target[0] + " WHERE 1=0")) {
                    assertThat(rs.getMetaData().getColumnDisplaySize(1))
                            .as(target[0] + "." + target[1] + " capacity")
                            .isGreaterThan(65_535);
                }
            }
        }
    }

    private static void assertPortableHashColumns(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT uri_hash FROM clever_resource WHERE 1=0")) {
                assertThat(rs.getMetaData().getColumnCount()).isEqualTo(1);
            }
            try (ResultSet rs = s.executeQuery("SELECT identity_hash FROM clever_external_identity WHERE 1=0")) {
                assertThat(rs.getMetaData().getColumnCount()).isEqualTo(1);
            }
            try (ResultSet rs = s.executeQuery("SELECT subject_name_hash FROM clever_api_token WHERE 1=0")) {
                assertThat(rs.getMetaData().getColumnCount()).isEqualTo(1);
            }
            try (ResultSet rs = s.executeQuery("SELECT name_hash FROM clever_tool WHERE 1=0")) {
                assertThat(rs.getMetaData().getColumnCount()).isEqualTo(1);
            }
            try (ResultSet rs = s.executeQuery("SELECT name_hash FROM clever_prompt WHERE 1=0")) {
                assertThat(rs.getMetaData().getColumnCount()).isEqualTo(1);
            }
        }
    }

    private static void insertTool(Connection c, String id, String name) throws SQLException {
        try (var ps = c.prepareStatement(
                """
                INSERT INTO clever_tool
                (id,gateway_id,name,name_hash,input_schema,enabled,visibility,created_at,updated_at,version)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """)) {
            ps.setString(1, id);
            ps.setString(2, "g1");
            ps.setString(3, name);
            ps.setString(4, StableKeyHash.sha256(name));
            ps.setString(5, "{}");
            ps.setBoolean(6, true);
            ps.setString(7, "private");
            ps.setLong(8, 1L);
            ps.setLong(9, 1L);
            ps.setLong(10, 0L);
            ps.executeUpdate();
        }
    }

    private static void assertMigrationHistory(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT version FROM clever_schema_version ORDER BY version")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(2);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(3);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(4);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(5);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(6);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(7);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(8);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(9);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(10);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(11);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(12);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(13);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(14);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(15);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(16);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(17);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(18);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(19);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(20);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(21);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(22);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(23);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(24);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(25);
            assertThat(rs.next()).isFalse();
        }
    }

    private static void assertNotificationOutbox(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT * FROM clever_notification_outbox WHERE 1=0")) {
            java.util.ArrayList<String> columns = new java.util.ArrayList<>();
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                columns.add(rs.getMetaData().getColumnLabel(i).toLowerCase(java.util.Locale.ROOT));
            }
            assertThat(columns)
                    .contains("id", "event_type", "required_permission", "visibility", "server_ids_json", "created_at");
            assertThat(columns).doesNotContain("published_at");
            assertThat(columns).contains("dispatch_attempts", "next_attempt_at", "last_error");
        }
        assertIndex(ds, "clever_notification_outbox", "idx_clever_notification_outbox_due");
    }

    private static void assertNotificationJournalRetentionClock(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs =
                        s.executeQuery("SELECT created_at,published_at FROM clever_notification_event WHERE 1=0")) {
            assertThat(rs.getMetaData().getColumnCount()).isEqualTo(2);
        }
        assertIndex(ds, "clever_notification_event", "idx_clever_notification_published");
        assertIndex(ds, "clever_notification_event", "idx_clever_notification_retention_due");
    }

    private static void assertNotificationPublishFence(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM clever_notification_publish_fence WHERE id=1")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
    }

    private static void assertTaskRuntimeVersionColumns(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet provider = s.executeQuery(
                        "SELECT upstream_updated_at,upstream_updated_at_seconds,upstream_updated_at_nanos"
                                + " FROM clever_provider_task_binding WHERE 1=0")) {
            assertThat(provider.getMetaData().getColumnCount()).isEqualTo(3);
        }
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet legacy = s.executeQuery(
                        "SELECT upstream_updated_at,upstream_updated_at_seconds,upstream_updated_at_nanos"
                                + " FROM clever_task_binding WHERE 1=0")) {
            assertThat(legacy.getMetaData().getColumnCount()).isEqualTo(3);
        }
    }

    private static void assertDirectMrtrStateSchema(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT id,gateway_id,gateway_version,tool_name,arguments_fingerprint,"
                        + "creator_subject,credential_type,creator_workload_id,upstream_state_enc,"
                        + "input_requests_enc,created_at,expires_at,consumed_at "
                        + "FROM clever_direct_mrtr_binding WHERE 1=0")) {
            assertThat(rs.getMetaData().getColumnCount()).isEqualTo(13);
        }
        assertIndex(ds, "clever_direct_mrtr_binding", "idx_clever_direct_mrtr_expiry");
    }

    private static void assertTaskExpiryIndexes(DataSource ds) throws Exception {
        assertIndex(ds, "clever_provider_task_binding", "idx_clever_provider_task_expiry");
        assertIndex(ds, "clever_task_binding", "idx_clever_task_expiry");
    }

    private static void assertIndex(DataSource ds, String table, String expectedIndex) throws Exception {
        boolean found = false;
        try (Connection c = ds.getConnection();
                ResultSet rs = c.getMetaData().getIndexInfo(null, null, table, false, false)) {
            while (rs.next()) {
                String name = rs.getString("INDEX_NAME");
                if (name != null && expectedIndex.equalsIgnoreCase(name)) {
                    found = true;
                    break;
                }
            }
        }
        assertThat(found).as("index %s on %s", expectedIndex, table).isTrue();
    }

    private static void assertProviderNeutralTaskBinding(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT provider_type,provider_id,provider_task_id_enc FROM clever_provider_task_binding WHERE 1=0")) {
            assertThat(rs.getMetaData().getColumnCount()).isEqualTo(3);
        }
    }

    private static void assertProviderAwareTaskBinding(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT provider_type,source_entity_version FROM clever_task_binding WHERE 1=0")) {
            assertThat(rs.getMetaData().getColumnCount()).isEqualTo(2);
        }
    }

    private static void assertAuditArchiveReceiptSchema(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT destination,audit_id,content_sha256,archive_ref,archived_at,acknowledged_by FROM clever_audit_archive_receipt WHERE 1=0")) {
            assertThat(rs.getMetaData().getColumnCount()).isEqualTo(6);
        }
        // The sidecar must not depend on source-row lifetime; API validation, not an FK, controls writes.
        try (Connection c = ds.getConnection();
                var insert = c.prepareStatement(
                        "INSERT INTO clever_audit_archive_receipt(destination,audit_id,content_sha256,archive_ref,archived_at,acknowledged_by) "
                                + "VALUES (?,?,?,?,?,?)")) {
            insert.setString(1, "schema-probe");
            insert.setString(2, "missing-source-row");
            insert.setString(3, "0".repeat(64));
            insert.setString(4, "probe/object");
            insert.setLong(5, 1L);
            insert.setString(6, "schema-probe-archiver");
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            assertThat(
                            s.executeUpdate(
                                    "DELETE FROM clever_audit_archive_receipt WHERE destination='schema-probe' AND audit_id='missing-source-row'"))
                    .isEqualTo(1);
        }
    }

    private static void assertProviderNeutralServerAssociation(DataSource ds) throws Exception {
        String entityId = "provider-" + "x".repeat(120);
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM clever_server_entity WHERE server_id='server-provider-test'");
            s.executeUpdate("DELETE FROM clever_server WHERE id='server-provider-test'");
            s.executeUpdate(
                    "INSERT INTO clever_server(id,name,tags_json,enabled,visibility,owner_id,created_at,updated_at,version) "
                            + "VALUES('server-provider-test','provider-test','[]',TRUE,'private','u1',1,1,0)");
            s.executeUpdate("INSERT INTO clever_server_entity(server_id,entity_type,entity_id) VALUES "
                    + "('server-provider-test','tool','" + entityId + "')");
            try (ResultSet rs = s.executeQuery(
                    "SELECT entity_id FROM clever_server_entity WHERE server_id='server-provider-test' AND entity_type='tool'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo(entityId);
            }
            s.executeUpdate("DELETE FROM clever_server WHERE id='server-provider-test'");
            try (ResultSet rs = s.executeQuery(
                    "SELECT COUNT(*) FROM clever_server_entity WHERE server_id='server-provider-test'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    private static DataSource dataSource(String url) {
        return new DriverManagerDataSource(url);
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return DriverManager.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            DriverManager.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) {
            DriverManager.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }

    @Test
    void builtInDialectsExposePortableLargeTextForBoundedExtensionPayloads() {
        assertThat(StandardDatabaseDialect.MYSQL.largeTextType()).isEqualTo("LONGTEXT");
        assertThat(StandardDatabaseDialect.POSTGRESQL.largeTextType()).isEqualTo("TEXT");
        assertThat(StandardDatabaseDialect.H2.largeTextType()).isEqualTo("CLOB");
    }

    @Test
    void federatedCatalogJsonPayloadColumnsUseDialectLargeTextType() {
        for (StandardDatabaseDialect dialect : StandardDatabaseDialect.values()) {
            String large = dialect.largeTextType();
            String catalogDdl = String.join("\n", new JdbcSchemaMigrator(null, dialect).tableDdls());
            for (String column : java.util.List.of(
                    "input_schema", "output_schema", "annotations", "meta", "descriptor_json", "arguments_json")) {
                assertThat(catalogDdl).contains(column + " " + large);
            }
        }
    }

    @Test
    void federatedDescriptorColumnsUseDialectLargeTextType() {
        for (StandardDatabaseDialect dialect : StandardDatabaseDialect.values()) {
            JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(null, dialect);
            long descriptorTables = migrator.tableDdls().stream()
                    .filter(ddl -> ddl.contains("descriptor_json"))
                    .peek(ddl -> assertThat(ddl).contains("descriptor_json " + dialect.largeTextType()))
                    .count();
            assertThat(descriptorTables).isEqualTo(3);
        }
    }

    @Test
    void baseTableDdlsDoNotDeclareDuplicateColumns() {
        for (StandardDatabaseDialect dialect : StandardDatabaseDialect.values()) {
            JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(null, dialect);
            for (String ddl : migrator.tableDdls()) {
                assertNoDuplicateColumns(ddl);
            }
        }
    }

    private static void assertNoDuplicateColumns(String ddl) {
        int open = ddl.indexOf('(');
        int close = ddl.lastIndexOf(')');
        if (open < 0 || close <= open) return;
        java.util.HashSet<String> columns = new java.util.HashSet<>();
        for (String raw : ddl.substring(open + 1, close).split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            String upper = line.toUpperCase(java.util.Locale.ROOT);
            if (upper.startsWith("PRIMARY KEY")
                    || upper.startsWith("FOREIGN KEY")
                    || upper.startsWith("UNIQUE")
                    || upper.startsWith("CONSTRAINT")) continue;
            String name = line.split("\\s+", 2)[0].replace(",", "").toLowerCase(java.util.Locale.ROOT);
            assertThat(columns.add(name))
                    .as("duplicate column %s in DDL:%n%s", name, ddl)
                    .isTrue();
        }
    }

    @Test
    void legacyCoreHistoryBridgesWithoutLosingGatewayAndResourceData() throws Exception {
        // This exercises the old unscoped core-history to module-history
        // transition. It does NOT emulate an older executable or its schema.
        for (StandardDatabaseDialect dialect : StandardDatabaseDialect.values()) {
            String mode =
                    switch (dialect) {
                        case POSTGRESQL -> ";MODE=PostgreSQL";
                        case MYSQL -> ";MODE=MySQL";
                        case H2 -> "";
                    };
            DataSource ds = dataSource("jdbc:h2:mem:legacy-core-bridge-" + dialect.name()
                    + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE" + mode);
            JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(ds, dialect);
            migrator.migrate();
            String uri = "https://legacy.example/resource/" + dialect.name();
            try (Connection connection = ds.getConnection();
                    var gateway = connection.prepareStatement(
                            """
                         INSERT INTO clever_gateway
                         (id,name,url,transport,auth_type,enabled,visibility,remove_headers_json,
                          created_at,updated_at,version)
                         VALUES (?,?,?,?,?,?,?,?,?,?,?)
                         """);
                    var resource = connection.prepareStatement(
                            """
                         INSERT INTO clever_resource
                         (id,gateway_id,uri,uri_hash,enabled,visibility,created_at,updated_at,version)
                         VALUES (?,?,?,?,?,?,?,?,?)
                         """)) {
                gateway.setString(1, "legacy-gateway");
                gateway.setString(2, "legacy-gateway-name");
                gateway.setString(3, "https://upstream.example/mcp");
                gateway.setString(4, "streamable_http");
                gateway.setString(5, "open");
                gateway.setBoolean(6, true);
                gateway.setString(7, "private");
                gateway.setString(8, "[]");
                gateway.setLong(9, 1);
                gateway.setLong(10, 1);
                gateway.setLong(11, 0);
                assertThat(gateway.executeUpdate()).isEqualTo(1);

                resource.setString(1, "legacy-resource");
                resource.setString(2, "legacy-gateway");
                resource.setString(3, uri);
                resource.setString(4, StableKeyHash.sha256(uri));
                resource.setBoolean(5, true);
                resource.setString(6, "private");
                resource.setLong(7, 1);
                resource.setLong(8, 1);
                resource.setLong(9, 0);
                assertThat(resource.executeUpdate()).isEqualTo(1);
            }

            try (Connection connection = ds.getConnection();
                    Statement statement = connection.createStatement()) {
                assertThat(statement.executeUpdate("DELETE FROM clever_schema_migration"
                                + " WHERE module_id='core' AND version BETWEEN 1 AND 8"))
                        .isEqualTo(8);
                try (ResultSet legacy = statement.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_version" + " WHERE version BETWEEN 1 AND 8")) {
                    assertThat(legacy.next()).isTrue();
                    assertThat(legacy.getInt(1)).isEqualTo(8);
                }
            }

            migrator.migrate();
            migrator.migrate();
            try (Connection connection = ds.getConnection();
                    Statement statement = connection.createStatement();
                    ResultSet bridge = statement.executeQuery("SELECT version,description"
                            + " FROM clever_schema_migration WHERE module_id='core'"
                            + " AND version BETWEEN 1 AND 8 ORDER BY version")) {
                for (int version = 1; version <= 8; version++) {
                    assertThat(bridge.next())
                            .as("legacy bridge %s for %s", version, dialect)
                            .isTrue();
                    assertThat(bridge.getInt(1)).isEqualTo(version);
                    assertThat(bridge.getString(2)).isEqualTo("bridged legacy core migration");
                }
                assertThat(bridge.next()).isFalse();
            }
            try (Connection connection = ds.getConnection();
                    Statement statement = connection.createStatement();
                    ResultSet row = statement.executeQuery("SELECT g.name,r.uri FROM clever_gateway g"
                            + " JOIN clever_resource r ON r.gateway_id=g.id"
                            + " WHERE g.id='legacy-gateway' AND r.id='legacy-resource'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("legacy-gateway-name");
                assertThat(row.getString(2)).isEqualTo(uri);
                assertThat(row.next()).isFalse();
            }
        }
    }

    @Test
    void futureCoreHistoryRejectsOlderBinariesAcrossSupportedSqlDialects() throws Exception {
        for (StandardDatabaseDialect dialect : StandardDatabaseDialect.values()) {
            String mode =
                    switch (dialect) {
                        case POSTGRESQL -> ";MODE=PostgreSQL";
                        case MYSQL -> ";MODE=MySQL";
                        case H2 -> "";
                    };
            DataSource ds = dataSource(
                    "jdbc:h2:mem:future-core-" + dialect.name() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE" + mode);
            JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(ds, dialect);
            migrator.migrate();
            try (Connection connection = ds.getConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO clever_schema_migration"
                        + "(module_id,version,description,applied_at)"
                        + " VALUES('core',2000000000,'future binary migration',1)");
            }
            assertThatThrownBy(migrator::migrate)
                    .as("Older binary must reject a newer " + dialect + " schema")
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("module 'core'")
                    .hasMessageContaining("unsupported migration version 2000000000");
        }
    }

    @Test
    void legacyCoreHistoryCannotBypassTheDowngradeSafetyFence() throws Exception {
        DataSource ds =
                dataSource("jdbc:h2:mem:future-legacy-core;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(ds, StandardDatabaseDialect.POSTGRESQL);
        migrator.migrate();
        try (Connection connection = ds.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO clever_schema_version"
                    + "(version,description,applied_at) VALUES(2000000000,'future legacy migration',1)");
        }
        assertThatThrownBy(migrator::migrate)
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("module 'core'")
                .hasMessageContaining("unsupported migration version 2000000000");
    }

    @Test
    void futureExtensionHistoryFailsBeforeAnyNewExtensionDdlIsApplied() throws Exception {
        DataSource ds =
                dataSource("jdbc:h2:mem:future-extension;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.POSTGRESQL, java.util.List.of()).migrate();
        try (Connection connection = ds.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO clever_schema_migration"
                    + "(module_id,version,description,applied_at)"
                    + " VALUES('extension.future',2,'newer release',1)");
        }
        java.util.concurrent.atomic.AtomicBoolean attempted = new java.util.concurrent.atomic.AtomicBoolean();
        JdbcMigrationModule extension = new JdbcMigrationModule() {
            @Override
            public String id() {
                return "extension.future";
            }

            @Override
            public java.util.List<JdbcMigration> migrations(DatabaseDialect ignored) {
                return java.util.List.of(new JdbcMigration(1, "old extension step", connection -> {
                    attempted.set(true);
                    try (Statement statement = connection.createStatement()) {
                        statement.execute("CREATE TABLE unsafe_downgrade_side_effect (id INTEGER PRIMARY KEY)");
                    }
                }));
            }
        };
        JdbcSchemaMigrator older =
                new JdbcSchemaMigrator(ds, StandardDatabaseDialect.POSTGRESQL, java.util.List.of(extension));
        assertThatThrownBy(older::migrate)
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("module 'extension.future'")
                .hasMessageContaining("unsupported migration version 2");
        assertThat(attempted.get()).isFalse();
        try (Connection connection = ds.getConnection();
                Statement statement = connection.createStatement();
                ResultSet history = statement.executeQuery("SELECT COUNT(*) FROM clever_schema_migration"
                        + " WHERE module_id='extension.future' AND version=1")) {
            assertThat(history.next()).isTrue();
            assertThat(history.getInt(1)).isZero();
        }
    }

    @Test
    void previouslyMigratedExtensionCannotBeSilentlyUnloadedAtStartup() throws Exception {
        DataSource ds = dataSource(
                "jdbc:h2:mem:missing-migration-module;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        JdbcMigrationModule extension = new JdbcMigrationModule() {
            @Override
            public String id() {
                return "removed.extension";
            }

            @Override
            public java.util.List<JdbcMigration> migrations(DatabaseDialect ignored) {
                return java.util.List.of(new JdbcMigration(1, "installed extension", connection -> {
                    try (Statement statement = connection.createStatement()) {
                        statement.execute("CREATE TABLE IF NOT EXISTS clever_removed_extension_probe"
                                + " (id VARCHAR(36) PRIMARY KEY)");
                    }
                }));
            }
        };
        JdbcSchemaMigrator installed =
                new JdbcSchemaMigrator(ds, StandardDatabaseDialect.POSTGRESQL, java.util.List.of(extension));
        installed.migrate();

        JdbcSchemaMigrator withoutExtension =
                new JdbcSchemaMigrator(ds, StandardDatabaseDialect.POSTGRESQL, java.util.List.of());
        assertThatThrownBy(withoutExtension::migrate)
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("unloaded module 'removed.extension'")
                .hasMessageContaining("refusing to start");

        // Reinstalling the module restores startup without rewriting history.
        installed.migrate();
        try (Connection c = ds.getConnection();
                Statement statement = c.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='removed.extension'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
    }

    @Test
    void unknownUnloadedModuleRejectsBeforeUnrelatedExtensionDdl() throws Exception {
        DataSource ds =
                dataSource("jdbc:h2:mem:unknown-unloaded-module;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, java.util.List.of()).migrate();
        try (Connection c = ds.getConnection();
                Statement statement = c.createStatement()) {
            statement.executeUpdate("INSERT INTO clever_schema_migration"
                    + "(module_id,version,description,applied_at) VALUES"
                    + "('not.in.this.distribution',1,'historical module',1)");
        }
        java.util.concurrent.atomic.AtomicBoolean attempted = new java.util.concurrent.atomic.AtomicBoolean();
        JdbcMigrationModule unrelated = new JdbcMigrationModule() {
            @Override
            public String id() {
                return "unrelated.pending";
            }

            @Override
            public java.util.List<JdbcMigration> migrations(DatabaseDialect ignored) {
                return java.util.List.of(new JdbcMigration(1, "must not execute", connection -> {
                    attempted.set(true);
                    try (Statement statement = connection.createStatement()) {
                        statement.execute("CREATE TABLE unexpected_module_ddl (id INTEGER PRIMARY KEY)");
                    }
                }));
            }
        };
        JdbcSchemaMigrator withoutModule =
                new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, java.util.List.of(unrelated));
        assertThatThrownBy(withoutModule::migrate)
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("unloaded module 'not.in.this.distribution'");
        assertThat(attempted.get()).isFalse();
        try (Connection c = ds.getConnection();
                Statement statement = c.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='unrelated.pending'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }
    }

    @Test
    void extensionMigrationModuleOwnsIndependentHistoryWithoutEditingCoreRunner() throws Exception {
        DataSource ds =
                dataSource("jdbc:h2:mem:migration_module;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        JdbcMigrationModule extension = new JdbcMigrationModule() {
            @Override
            public String id() {
                return "test.extension";
            }

            @Override
            public java.util.List<JdbcMigration> migrations(DatabaseDialect dialect) {
                return java.util.List.of(new JdbcMigration(1, "extension probe", connection -> {
                    try (Statement statement = connection.createStatement()) {
                        statement.execute(
                                "CREATE TABLE IF NOT EXISTS clever_extension_probe (id VARCHAR(36) PRIMARY KEY)");
                    }
                }));
            }
        };

        JdbcSchemaMigrator migrator =
                new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, java.util.List.of(extension));
        migrator.migrate();
        migrator.migrate();

        try (Connection c = ds.getConnection();
                Statement statement = c.createStatement()) {
            try (ResultSet rs = statement.executeQuery(
                    "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='test.extension' AND version=1")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
            try (ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM clever_extension_probe")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }
}
