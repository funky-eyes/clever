from pathlib import Path


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text(encoding="utf-8")
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"expected one anchor in {path}, found {count}: {old[:120]!r}")
    p.write_text(text.replace(old, new, 1), encoding="utf-8")


# MySQL implicitly commits DDL. Make auth migration v2 safely replayable if the process dies after
# creating the table or one index but before clever_schema_migration records version 2.
MODULE = "core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java"
replace_once(
    MODULE,
    '''            statement.execute("""
                    CREATE TABLE clever_session_token (
                      jti VARCHAR(64) PRIMARY KEY,
                      user_id VARCHAR(36) NOT NULL,
                      issued_at BIGINT NOT NULL,
                      expires_at BIGINT NOT NULL,
                      revoked_at BIGINT NOT NULL,
                      created_at BIGINT NOT NULL,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
            statement.execute("CREATE INDEX idx_clever_session_token_user ON clever_session_token(user_id)");
            statement.execute("CREATE INDEX idx_clever_session_token_expiry ON clever_session_token(expires_at)");
        }
    }
''',
    '''            statement.execute("""
                    CREATE TABLE IF NOT EXISTS clever_session_token (
                      jti VARCHAR(64) PRIMARY KEY,
                      user_id VARCHAR(36) NOT NULL,
                      issued_at BIGINT NOT NULL,
                      expires_at BIGINT NOT NULL,
                      revoked_at BIGINT NOT NULL,
                      created_at BIGINT NOT NULL,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
        }
        ensureIndex(connection, "idx_clever_session_token_user", "clever_session_token", "user_id");
        ensureIndex(connection, "idx_clever_session_token_expiry", "clever_session_token", "expires_at");
    }

    private static void ensureIndex(Connection connection, String index, String table, String... columns)
            throws java.sql.SQLException {
        if (indexExists(connection, table, index)) return;
        String sql = "CREATE INDEX " + index + " ON " + table + "(" + String.join(",", columns) + ")";
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (java.sql.SQLException e) {
            // Concurrent startup or MySQL crash-replay may observe an index created by an earlier attempt.
            if (!indexExists(connection, table, index)) throw e;
        }
    }

    private static boolean indexExists(Connection connection, String table, String index)
            throws java.sql.SQLException {
        java.sql.DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadata.supportsSchemasInTableDefinitions() ? connection.getSchema() : null;
        if (schema != null && schema.isBlank()) schema = null;
        for (String tableName : List.of(table, table.toUpperCase(java.util.Locale.ROOT),
                table.toLowerCase(java.util.Locale.ROOT))) {
            try (java.sql.ResultSet rs = metadata.getIndexInfo(connection.getCatalog(), schema, tableName, false, false)) {
                while (rs.next()) {
                    String found = rs.getString("INDEX_NAME");
                    if (found != null && index.equalsIgnoreCase(found)) return true;
                }
            }
        }
        return false;
    }
'''
)
replace_once(
    MODULE,
    '/** Independent JDBC module for durable interactive-login brute-force protection. */',
    '/** Independent JDBC module for durable interactive-login protection and authoritative session state. */'
)

# Bind the catalog record to the lookup key as well as subject/timestamps. This is defensive against
# any future buggy/custom store implementation returning a record for the wrong JTI.
SERVICE = "core/src/main/java/icu/funkye/clever/auth/SessionTokenService.java"
replace_once(
    SERVICE,
    '''        if (!record.userId().equals(claims.subject())
                || record.issuedAt() != claims.issuedAt()
                || record.expiresAt() != claims.expiresAt()) {
''',
    '''        if (!record.jti().equals(claims.jti())
                || !record.userId().equals(claims.subject())
                || record.issuedAt() != claims.issuedAt()
                || record.expiresAt() != claims.expiresAt()) {
'''
)

# Exercise two independent service instances sharing one authoritative store: revocation published by
# one replica must immediately fence the token at the other replica.
TEST = "core/src/test/java/icu/funkye/clever/auth/SessionTokenServiceTest.java"
replace_once(
    TEST,
    '''    @Test
    void revokeAllProvidesPasswordResetFoundation() throws Exception {
''',
    '''    @Test
    void revocationPropagatesImmediatelyAcrossReplicasSharingTheCatalog() throws Exception {
        MemoryStore store = new MemoryStore();
        AtomicLong now = new AtomicLong(30_000L);
        SessionTokenService replicaA = new SessionTokenService(store, now::get);
        SessionTokenService replicaB = new SessionTokenService(store, now::get);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));

        SessionTokenService.IssuedSession issued = replicaA.issue(jwt, "user-1", Set.of(), 30_000, 31_000);
        LocalJwtService.TokenClaims claims = jwt.verify(issued.token());
        assertThat(replicaB.requireActive(claims)).isEqualTo(issued.record());
        replicaB.revokeActive(claims);
        assertThatThrownBy(() -> replicaA.requireActive(claims)).isInstanceOf(AuthenticationException.class);
    }

    @Test
    void issuanceFailsClosedWhenAuthoritativeCatalogWriteFails() {
        SessionTokenStore failing = new SessionTokenStore() {
            @Override public void create(SessionTokenRecord record) { throw new IllegalStateException("catalog unavailable"); }
            @Override public Optional<SessionTokenRecord> find(String jti) { return Optional.empty(); }
            @Override public boolean revoke(String jti, String userId, long revokedAt) { return false; }
            @Override public int revokeAllForUser(String userId, long revokedAt) { return 0; }
            @Override public int deleteExpiredBefore(long nowEpochSeconds, int limit) { return 0; }
        };
        SessionTokenService service = new SessionTokenService(failing, () -> 40_000L);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        assertThatThrownBy(() -> service.issue(jwt, "user-1", Set.of(), 40_000, 41_000))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("catalog unavailable");
    }

    @Test
    void revokeAllProvidesPasswordResetFoundation() throws Exception {
'''
)

# At the HTTP boundary, a durable-catalog write failure must produce an error response without exposing
# the signed-but-unpublished bearer token.
LOGOUT = "core/src/test/java/icu/funkye/clever/auth/AuthApiSessionLogoutTest.java"
replace_once(
    LOGOUT,
    '''    @Test
    void logoutRejectsApiTokenAndUnknownSessionWithoutLeakingCatalogState() throws Exception {
''',
    '''    @Test
    void loginDoesNotReturnBearerWhenCatalogPublicationFails() throws Exception {
        long now = Instant.now().getEpochSecond();
        SessionTokenStore failing = new SessionTokenStore() {
            @Override public void create(SessionTokenRecord record) { throw new IllegalStateException("catalog unavailable"); }
            @Override public Optional<SessionTokenRecord> find(String jti) { return Optional.empty(); }
            @Override public boolean revoke(String jti, String userId, long revokedAt) { return false; }
            @Override public int revokeAllForUser(String userId, long revokedAt) { return 0; }
            @Override public int deleteExpiredBefore(long nowEpochSeconds, int limit) { return 0; }
        };
        SessionTokenService sessions = new SessionTokenService(failing, () -> now);
        AuthApi api = new AuthApi(identity(user()), new LocalJwtService(Optional.of(JWT_SECRET)), 3600,
                new AllowLoginStore(), new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO),
                sessions, () -> now * 1000L, System::nanoTime, ignored -> { });

        GatewayResponse response = api.login(jsonRequest("alice", "correct-password-123"));
        assertThat(response.status()).isEqualTo(500);
        assertThat(response.headers()).containsEntry("cache-control", "no-store").containsEntry("pragma", "no-cache");
        String body = new String(response.body(), StandardCharsets.UTF_8);
        assertThat(body).doesNotContain("access_token").doesNotContain("Bearer ");
    }

    @Test
    void logoutRejectsApiTokenAndUnknownSessionWithoutLeakingCatalogState() throws Exception {
'''
)

# Simulate the critical MySQL failure mode: DDL exists but the migration-history row was not durably
# recorded. Re-running migration v2 must be safe on both MySQL and PostgreSQL.
CROSS = "core/src/test/java/icu/funkye/clever/persistence/JdbcSessionTokenCrossDatabaseTest.java"
replace_once(
    CROSS,
    '''        new JdbcSchemaMigrator(ds, dialect, List.of(new AuthJdbcModule())).migrate();
        String userId = UUID.randomUUID().toString();
''',
    '''        new JdbcSchemaMigrator(ds, dialect, List.of(new AuthJdbcModule())).migrate();
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            assertThat(s.executeUpdate("DELETE FROM clever_schema_migration WHERE module_id='auth' AND version=2"))
                    .isEqualTo(1);
        }
        // A MySQL DDL statement can commit even though the surrounding migration transaction later rolls back.
        // With the table/indexes already present and history absent, replay must recreate only the history row.
        new JdbcSchemaMigrator(ds, dialect, List.of(new AuthJdbcModule())).migrate();
        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             var rs = s.executeQuery("SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='auth' AND version=2")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
        String userId = UUID.randomUUID().toString();
'''
)

print("hardened session JTI catalog migration replay and fail-closed revocation semantics")
