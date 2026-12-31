package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.LocalJwtService.TokenClaims;
import icu.funkye.clever.auth.RoleCatalog;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.persistence.DatabaseDialect;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Uses dedicated disposable databases: composite snapshots scan the entire catalog and identity tables. */
class JdbcCompositeSnapshotCrossDatabaseTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void h2() throws Exception {
        exerciseUrl(
                "jdbc:h2:mem:composite-cross-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
                "sa",
                null,
                StandardDatabaseDialect.H2);
    }

    @Test
    void cleanupOnFailureRestoresRuntimeAndPreservesOtherCatalogRows() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:composite-cleanup-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (var source = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(source, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.empty());
            var runtime = new JdbcPluginRuntimeStore(source);
            runtime.setGloballyEnabled(false, "existing-owner");
            var before = runtime.snapshot();
            var local = new JdbcLocalCatalogStore(source, cipher);
            long now = System.currentTimeMillis();
            String ownResource = UUID.randomUUID().toString();
            String ownPrompt = UUID.randomUUID().toString();
            String otherResource = UUID.randomUUID().toString();
            String gatewayId = UUID.randomUUID().toString();
            local.createResource(new LocalResourceRecord(
                    otherResource,
                    "test://other/" + otherResource,
                    "other",
                    null,
                    "text/plain",
                    "other",
                    JSON.createArrayNode(),
                    JSON.createArrayNode(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    now,
                    now,
                    1));
            var registry = new JdbcRegistryStore(source, cipher);
            assertThatThrownBy(() -> {
                        try (var cleanup = new OwnedCatalogCleanup(source, gatewayId, ownResource, ownPrompt)) {
                            cleanup.captureRuntime();
                            runtime.setGloballyEnabled(true, "fixture");
                            registry.createGateway(new GatewayRecord(
                                    gatewayId,
                                    "owned",
                                    "https://example.invalid",
                                    "streamable_http",
                                    "open",
                                    null,
                                    true,
                                    Visibility.PRIVATE,
                                    null,
                                    "fixture",
                                    Map.of(),
                                    List.of(),
                                    now,
                                    now,
                                    1,
                                    0,
                                    0,
                                    0));
                            local.createResource(new LocalResourceRecord(
                                    ownResource,
                                    "test://own/" + ownResource,
                                    "own",
                                    null,
                                    "text/plain",
                                    "own",
                                    JSON.createArrayNode(),
                                    JSON.createArrayNode(),
                                    true,
                                    Visibility.PUBLIC,
                                    null,
                                    null,
                                    now,
                                    now,
                                    1));
                            local.createPrompt(new LocalPromptRecord(
                                    ownPrompt,
                                    "own-" + ownPrompt,
                                    "own",
                                    null,
                                    "hello",
                                    JSON.createArrayNode(),
                                    JSON.createArrayNode(),
                                    true,
                                    Visibility.PUBLIC,
                                    null,
                                    null,
                                    now,
                                    now,
                                    1));
                            throw new IllegalStateException("fixture failure");
                        }
                    })
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("fixture failure");
            assertThat(registry.getGateway(gatewayId)).isEmpty();
            assertThat(local.getResource(ownResource)).isEmpty();
            assertThat(local.getPrompt(ownPrompt)).isEmpty();
            assertThat(local.getResource(otherResource)).isPresent();
            assertThat(runtime.snapshot()).isEqualTo(before);
        }
    }

    @Test
    void postgres() throws Exception {
        exercise("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysql() throws Exception {
        exercise("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void exercise(String engine, DatabaseDialect dialect) throws Exception {
        assumeTrue(
                "true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")), "dedicated disposable database required");
        String url = System.getenv("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null && !url.isBlank(), "dedicated database is not configured");
        exerciseUrl(
                url,
                System.getenv("CLEVER_TEST_" + engine + "_USER"),
                System.getenv("CLEVER_TEST_" + engine + "_PASSWORD"),
                dialect);
    }

    private static void exerciseUrl(String url, String user, String password, DatabaseDialect dialect)
            throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(4);
        config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        HikariConfig secondConfig = new HikariConfig();
        secondConfig.setJdbcUrl(url);
        secondConfig.setUsername(user);
        secondConfig.setPassword(password);
        secondConfig.setMaximumPoolSize(4);
        secondConfig.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        String gatewayId = UUID.randomUUID().toString();
        String localResourceId = UUID.randomUUID().toString();
        String localPromptId = UUID.randomUUID().toString();
        try (var first = new HikariDataSource(config);
                var ownedCleanup = new OwnedCatalogCleanup(first, gatewayId, localResourceId, localPromptId);
                var second = new HikariDataSource(secondConfig)) {
            new JdbcSchemaMigrator(first, dialect).migrate();
            var identities = new JdbcIdentityStore(first);
            identities.ensureBuiltInRoles();
            String suffix = UUID.randomUUID().toString();
            var sessionUser = identities.createUser("session-" + suffix, null, null, "hash", false, List.of());
            var roleUser = identities.createUser("role-" + suffix, null, null, "hash", false, List.of());
            identities.assignRole(roleUser.id(), "platform_viewer", RoleCatalog.Scope.GLOBAL, null);
            long now = Instant.now().getEpochSecond();
            String sessionId = "session-" + suffix;
            String roleSessionId = "role-session-" + suffix;
            var sessions = new JdbcSessionTokenStore(first);
            assertThat(sessions.createForUserVersion(
                            new SessionTokenRecord(sessionId, sessionUser.id(), now, now + 600, 0),
                            sessionUser.version()))
                    .isTrue();
            assertThat(sessions.createForUserVersion(
                            new SessionTokenRecord(roleSessionId, roleUser.id(), now, now + 600, 0),
                            roleUser.version()))
                    .isTrue();
            var sessionClaims = new TokenClaims(
                    sessionUser.id(), sessionId, "session", Set.of(), null, false, false, now, now + 600);
            var roleClaims = new TokenClaims(
                    roleUser.id(), roleSessionId, "session", Set.of(), null, false, false, now, now + 600);
            long millis = System.currentTimeMillis();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcRegistryStore(first, cipher);
            registry.createGateway(new GatewayRecord(
                    gatewayId,
                    "gateway-" + suffix,
                    "https://example.invalid/old",
                    "streamable_http",
                    "open",
                    null,
                    true,
                    Visibility.PRIVATE,
                    null,
                    "snapshot-test",
                    Map.of(),
                    List.of(),
                    millis,
                    millis,
                    1,
                    0,
                    0,
                    0));
            String resourceId = UUID.randomUUID().toString(),
                    promptId = UUID.randomUUID().toString();
            String uri = "test://" + suffix, promptName = "prompt-" + suffix;
            registry.replaceSnapshot(
                    gatewayId,
                    List.of(),
                    List.of(new ResourceRecord(
                            resourceId,
                            gatewayId,
                            uri,
                            "resource",
                            "before",
                            "text/plain",
                            JSON.createObjectNode().put("k", "before"),
                            true,
                            Visibility.PRIVATE,
                            null,
                            "snapshot-test",
                            millis,
                            millis,
                            1)),
                    List.of(new PromptRecord(
                            promptId,
                            gatewayId,
                            promptName,
                            "before",
                            JSON.createArrayNode(),
                            JSON.createObjectNode().put("k", "before"),
                            true,
                            Visibility.PRIVATE,
                            null,
                            "snapshot-test",
                            millis,
                            millis,
                            1)));
            var localCatalog = new JdbcLocalCatalogStore(first, cipher);
            localCatalog.createResource(new LocalResourceRecord(
                    localResourceId,
                    uri + "/local",
                    "resource",
                    "before",
                    "text/plain",
                    "body",
                    JSON.createArrayNode().add("before"),
                    true,
                    Visibility.PRIVATE,
                    null,
                    "snapshot-test",
                    millis,
                    millis,
                    1));
            localCatalog.createPrompt(new LocalPromptRecord(
                    localPromptId,
                    promptName + "-local",
                    "local",
                    "before",
                    "template",
                    JSON.createArrayNode(),
                    JSON.createArrayNode().add("before"),
                    true,
                    Visibility.PRIVATE,
                    null,
                    "snapshot-test",
                    millis,
                    millis,
                    1));
            String agentId = UUID.randomUUID().toString();
            new JdbcA2AAgentStore(first, cipher)
                    .create(new A2AAgentRecord(
                            agentId,
                            "agent-" + suffix,
                            "https://example.invalid/a2a",
                            "jsonrpc",
                            "1.0",
                            null,
                            List.of(),
                            "bearer",
                            JSON.createObjectNode().put("token", "old"),
                            List.of(),
                            2000L,
                            true,
                            Visibility.PUBLIC,
                            null,
                            null,
                            millis,
                            millis,
                            1));
            var caps = new JdbcToolDiscoverySnapshotData.Capabilities(true, true, false);
            var pluginCaps = new JdbcPluginPolicySnapshotLoader.Capabilities(true, false, false);
            var governanceCaps = new JdbcGovernanceSnapshotLoader.Capabilities(true);
            ownedCleanup.captureRuntime();
            new JdbcPluginRuntimeStore(first).setGloballyEnabled(true, "snapshot-test");
            CountDownLatch readStarted = new CountDownLatch(1);
            CountDownLatch writeFinished = new CountDownLatch(1);
            try (var executor = Executors.newSingleThreadExecutor()) {
                var firstLoader = new JdbcCompositeSnapshotLoader(
                        pauseAfterCatalogRead(first, readStarted, writeFinished),
                        cipher,
                        caps,
                        false,
                        pluginCaps,
                        governanceCaps,
                        true);
                var secondLoader =
                        new JdbcCompositeSnapshotLoader(second, cipher, caps, false, pluginCaps, governanceCaps, true);
                // Independent pools model two gateway snapshot readers. A legacy writer that
                // changes credentials without incrementing the version must still be detected.
                var independentLoader =
                        new JdbcCompositeSnapshotLoader(first, cipher, caps, false, pluginCaps, governanceCaps, true);
                var beforeGatewayCredential = independentLoader.load();
                String encryptedHeader = cipher.encrypt("{\"Authorization\":\"Bearer rotated-secret\"}");
                assertThat(encryptedHeader).doesNotContain("rotated-secret");
                try (var c = first.getConnection();
                        var ps = c.prepareStatement("UPDATE clever_gateway SET add_headers_enc=? WHERE id=?")) {
                    ps.setString(1, encryptedHeader);
                    ps.setString(2, gatewayId);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
                var rotatedGatewayCredential = secondLoader.load();
                assertThat(beforeGatewayCredential.sameData(rotatedGatewayCredential))
                        .isFalse();
                assertThat(rotatedGatewayCredential
                                .catalog()
                                .getGateway(gatewayId)
                                .orElseThrow()
                                .addHeaders())
                        .containsEntry("Authorization", "Bearer rotated-secret");
                try (var c = first.getConnection();
                        var ps = c.prepareStatement("UPDATE clever_gateway SET add_headers_enc=NULL WHERE id=?")) {
                    ps.setString(1, gatewayId);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
                assertThat(beforeGatewayCredential.sameData(independentLoader.load()))
                        .isTrue();
                var beforeRotation = independentLoader.load();
                try (var c = first.getConnection();
                        var ps = c.prepareStatement("UPDATE clever_a2a_agent SET auth_config_enc=? WHERE id=?")) {
                    ps.setString(1, cipher.encrypt("{\"token\":\"new\"}"));
                    ps.setString(2, agentId);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
                var refreshed = secondLoader.load();
                assertThat(beforeRotation.sameData(refreshed)).isFalse();
                assertThat(refreshed
                                .catalog()
                                .discovery()
                                .agentById(agentId)
                                .orElseThrow()
                                .authConfig()
                                .path("token")
                                .asText())
                        .isEqualTo("new");
                assertThat(refreshed.sameData(independentLoader.load())).isTrue();
                try (var c = first.getConnection();
                        var ps = c.prepareStatement("UPDATE clever_a2a_agent SET enabled=? WHERE id=?")) {
                    ps.setBoolean(1, false);
                    ps.setString(2, agentId);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
                var disabled = independentLoader.load();
                assertThat(refreshed.sameData(disabled)).isFalse();
                assertThat(disabled.catalog().discovery().agentById(agentId)).isEmpty();
                assertThat(disabled.sameData(secondLoader.load())).isTrue();
                var initial = secondLoader.load();
                assertThat(initial.sameData(secondLoader.load())).isTrue();
                ((tools.jackson.databind.node.ObjectNode) initial.resourcesAndPrompts()
                                .getResource(resourceId)
                                .orElseThrow()
                                .meta())
                        .put("k", "tampered");
                assertThat(initial.resourcesAndPrompts()
                                .getResource(resourceId)
                                .orElseThrow()
                                .meta()
                                .path("k")
                                .asText())
                        .isEqualTo("before");
                assertThat(initial.sameData(secondLoader.load())).isTrue();
                try (Connection c = first.getConnection();
                        PreparedStatement ps =
                                c.prepareStatement("UPDATE clever_resource SET description=? WHERE id=?")) {
                    ps.setString(1, "only-resource-changed");
                    ps.setString(2, resourceId);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
                assertThat(initial.sameData(secondLoader.load())).isFalse();
                try (Connection c = first.getConnection();
                        PreparedStatement ps =
                                c.prepareStatement("UPDATE clever_resource SET description=? WHERE id=?")) {
                    ps.setString(1, "before");
                    ps.setString(2, resourceId);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
                assertThat(initial.pluginPolicy().runtimeSnapshot().globallyEnabled())
                        .isTrue();
                assertThat(initial.governancePolicy().globallyEmpty())
                        .as("the disposable database must have no pre-existing gateway governance policies")
                        .isTrue();
                var future = executor.submit(
                        (java.util.concurrent.Callable<JdbcCompositeSnapshotLoader.Snapshot>) firstLoader::load);
                assertThat(readStarted.await(20, TimeUnit.SECONDS))
                        .as("catalog snapshot first read")
                        .isTrue();
                try (Connection writer = first.getConnection()) {
                    writer.setAutoCommit(false);
                    try (PreparedStatement g = writer.prepareStatement("UPDATE clever_gateway SET url=? WHERE id=?");
                            PreparedStatement s = writer.prepareStatement(
                                    "UPDATE clever_session_token SET revoked_at=? WHERE jti=?");
                            PreparedStatement r = writer.prepareStatement(
                                    "DELETE FROM clever_user_role WHERE user_id=? AND role_name=?");
                            PreparedStatement p = writer.prepareStatement(
                                    "UPDATE clever_plugin_runtime_global SET globally_enabled=? WHERE runtime_key=?");
                            PreparedStatement h = writer.prepareStatement(
                                    "INSERT INTO clever_gateway_header_policy (gateway_id,passthrough_headers,remove_headers,version,updated_at) VALUES (?,?,?,?,?)");
                            PreparedStatement fr =
                                    writer.prepareStatement("UPDATE clever_resource SET description=? WHERE id=?");
                            PreparedStatement fp =
                                    writer.prepareStatement("UPDATE clever_prompt SET description=? WHERE id=?");
                            PreparedStatement lr = writer.prepareStatement(
                                    "UPDATE clever_local_resource SET description=? WHERE id=?");
                            PreparedStatement lp = writer.prepareStatement(
                                    "UPDATE clever_local_prompt SET description=? WHERE id=?")) {
                        g.setString(1, "https://example.invalid/new");
                        g.setString(2, gatewayId);
                        s.setLong(1, now);
                        s.setString(2, sessionId);
                        r.setString(1, roleUser.id());
                        r.setString(2, "platform_viewer");
                        p.setBoolean(1, false);
                        p.setString(2, "global");
                        h.setString(1, gatewayId);
                        // GatewayGovernanceStore encodes empty header sets as empty strings.
                        h.setString(2, "");
                        h.setString(3, "");
                        h.setLong(4, 1);
                        h.setLong(5, millis);
                        for (var entry : List.of(
                                Map.entry(fr, resourceId),
                                Map.entry(fp, promptId),
                                Map.entry(lr, localResourceId),
                                Map.entry(lp, localPromptId))) {
                            entry.getKey().setString(1, "after");
                            entry.getKey().setString(2, entry.getValue());
                            assertThat(entry.getKey().executeUpdate()).isEqualTo(1);
                        }
                        assertThat(g.executeUpdate()).isEqualTo(1);
                        assertThat(s.executeUpdate()).isEqualTo(1);
                        assertThat(r.executeUpdate()).isEqualTo(1);
                        assertThat(p.executeUpdate()).isEqualTo(1);
                        assertThat(h.executeUpdate()).isEqualTo(1);
                        writer.commit();
                    }
                } finally {
                    writeFinished.countDown();
                }
                // The saved snapshot stays immutable. The overlapping read must discard the
                // pre-commit gateway and publish the entire committed change, including revocation.
                assertThat(initial.catalog().getGateway(gatewayId).orElseThrow().url())
                        .isEqualTo("https://example.invalid/old");
                assertThat(initial.authentication()
                                .authenticate(sessionClaims, now, false)
                                .authenticated())
                        .isTrue();
                assertThat(initial.authentication()
                                .authenticate(roleClaims, now, false)
                                .permissions())
                        .contains("tools.read");
                assertThat(initial.pluginPolicy().runtimeSnapshot().globallyEnabled())
                        .isTrue();
                assertThat(initial.governancePolicy().globallyEmpty()).isTrue();
                assertThat(initial.resourcesAndPrompts()
                                .getResource(resourceId)
                                .orElseThrow()
                                .description())
                        .isEqualTo("before");
                assertThat(initial.resourcesAndPrompts()
                                .getPrompt(promptId)
                                .orElseThrow()
                                .description())
                        .isEqualTo("before");
                assertThat(initial.resourcesAndPrompts()
                                .getLocalResource(localResourceId)
                                .orElseThrow()
                                .description())
                        .isEqualTo("before");
                assertThat(initial.resourcesAndPrompts()
                                .getLocalPrompt(localPromptId)
                                .orElseThrow()
                                .description())
                        .isEqualTo("before");

                var overlapping = future.get(30, TimeUnit.SECONDS);
                assertThat(overlapping.sameData(initial)).isFalse();

                for (var fresh : List.of(
                        overlapping,
                        secondLoader.load(),
                        new JdbcCompositeSnapshotLoader(first, cipher, caps, false, pluginCaps, governanceCaps, true)
                                .load())) {
                    assertThat(fresh.catalog()
                                    .getGateway(gatewayId)
                                    .orElseThrow()
                                    .url())
                            .isEqualTo("https://example.invalid/new");
                    assertThatThrownBy(() -> fresh.authentication().authenticate(sessionClaims, now, false))
                            .isInstanceOf(AuthenticationException.class);
                    assertThat(fresh.authentication()
                                    .authenticate(roleClaims, now, false)
                                    .permissions())
                            .doesNotContain("tools.read");
                    assertThat(fresh.pluginPolicy().runtimeSnapshot().globallyEnabled())
                            .isFalse();
                    assertThat(fresh.governancePolicy().available()).isTrue();
                    assertThat(fresh.governancePolicy().headerPoliciesPresent()).isTrue();
                    assertThat(fresh.governancePolicy().circuitPoliciesPresent())
                            .isFalse();
                    assertThat(fresh.resourcesAndPrompts()
                                    .getResource(resourceId)
                                    .orElseThrow()
                                    .description())
                            .isEqualTo("after");
                    assertThat(fresh.resourcesAndPrompts()
                                    .getPrompt(promptId)
                                    .orElseThrow()
                                    .description())
                            .isEqualTo("after");
                    assertThat(fresh.resourcesAndPrompts()
                                    .getLocalResource(localResourceId)
                                    .orElseThrow()
                                    .description())
                            .isEqualTo("after");
                    assertThat(fresh.resourcesAndPrompts()
                                    .getLocalPrompt(localPromptId)
                                    .orElseThrow()
                                    .description())
                            .isEqualTo("after");
                }
            } finally {
                writeFinished.countDown();
                // This fixture uses the shared disposable matrix database. Do not leave a policy behind
                // that changes the global-emptiness precondition of later tests.
                try (Connection cleanup = first.getConnection();
                        PreparedStatement delete = cleanup.prepareStatement(
                                "DELETE FROM clever_gateway_header_policy WHERE gateway_id=?")) {
                    delete.setString(1, gatewayId);
                    delete.executeUpdate();
                }
            }
        }
    }

    /** Restore shared global state and delete only this fixture's catalog rows, even on failure. */
    private static final class OwnedCatalogCleanup implements AutoCloseable {
        private final DataSource source;
        private final String gatewayId;
        private final String resourceId;
        private final String promptId;
        private boolean captured;
        private Boolean enabled;
        private long updatedAt;
        private String updatedBy;

        private OwnedCatalogCleanup(DataSource source, String gatewayId, String resourceId, String promptId) {
            this.source = source;
            this.gatewayId = gatewayId;
            this.resourceId = resourceId;
            this.promptId = promptId;
        }

        void captureRuntime() throws Exception {
            try (var connection = source.getConnection();
                    var query = connection.prepareStatement(
                            "SELECT globally_enabled,updated_at,updated_by FROM clever_plugin_runtime_global WHERE runtime_key='global'");
                    var rows = query.executeQuery()) {
                if (rows.next()) {
                    enabled = rows.getBoolean(1);
                    updatedAt = rows.getLong(2);
                    updatedBy = rows.getString(3);
                }
                captured = true;
            }
        }

        @Override
        public void close() throws Exception {
            try (var connection = source.getConnection()) {
                connection.setAutoCommit(false);
                for (var entry : List.of(
                        Map.entry("clever_local_resource", resourceId),
                        Map.entry("clever_local_prompt", promptId),
                        Map.entry("clever_gateway", gatewayId))) {
                    try (var delete = connection.prepareStatement("DELETE FROM " + entry.getKey() + " WHERE id=?")) {
                        delete.setString(1, entry.getValue());
                        delete.executeUpdate();
                    }
                }
                if (captured) {
                    try (var delete = connection.prepareStatement(
                            "DELETE FROM clever_plugin_runtime_global WHERE runtime_key='global'")) {
                        delete.executeUpdate();
                    }
                    if (enabled != null) {
                        try (var insert = connection.prepareStatement(
                                "INSERT INTO clever_plugin_runtime_global(runtime_key,globally_enabled,updated_at,updated_by) VALUES('global',?,?,?)")) {
                            insert.setBoolean(1, enabled);
                            insert.setLong(2, updatedAt);
                            insert.setString(3, updatedBy);
                            insert.executeUpdate();
                        }
                    }
                }
                connection.commit();
            }
        }
    }

    private static DataSource pauseAfterCatalogRead(DataSource source, CountDownLatch read, CountDownLatch written) {
        AtomicBoolean paused = new AtomicBoolean();
        return (DataSource) Proxy.newProxyInstance(
                JdbcCompositeSnapshotCrossDatabaseTest.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    Object result = invoke(source, method, args);
                    if (!method.getName().equals("getConnection")) return result;
                    return Proxy.newProxyInstance(
                            JdbcCompositeSnapshotCrossDatabaseTest.class.getClassLoader(),
                            new Class<?>[] {Connection.class},
                            (p, m, a) -> {
                                if (m.getName().equals("setTransactionIsolation"))
                                    throw new AssertionError("A snapshot must inherit the pool isolation");
                                Object value = invoke(result, m, a);
                                if (!m.getName().equals("prepareStatement")
                                        || a == null
                                        || a.length == 0
                                        || !(a[0] instanceof String sql)
                                        || !sql.contains("SELECT g.*")) return value;
                                return Proxy.newProxyInstance(
                                        JdbcCompositeSnapshotCrossDatabaseTest.class.getClassLoader(),
                                        new Class<?>[] {PreparedStatement.class},
                                        (sp, sm, sa) -> {
                                            Object output = invoke(value, sm, sa);
                                            if (sm.getName().equals("executeQuery")
                                                    && paused.compareAndSet(false, true)) {
                                                read.countDown();
                                                if (!written.await(20, TimeUnit.SECONDS))
                                                    throw new IllegalStateException("writer timed out");
                                            }
                                            return output;
                                        });
                            });
                });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
