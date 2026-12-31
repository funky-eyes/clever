package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.persistence.DatabaseDialect;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Documents existing JDBC read behavior before introducing in-memory catalog indexes. */
class JdbcResourcePromptContractTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void h2Contract() throws Exception {
        exercise(
                "jdbc:h2:mem:resource-contract-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                "sa",
                null,
                StandardDatabaseDialect.H2);
    }

    @Test
    void postgresContract() throws Exception {
        isolated("CLEVER_TEST_POSTGRES_URL");
        exercise(
                System.getenv("CLEVER_TEST_POSTGRES_URL"),
                System.getenv("CLEVER_TEST_POSTGRES_USER"),
                System.getenv("CLEVER_TEST_POSTGRES_PASSWORD"),
                StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysqlContract() throws Exception {
        isolated("CLEVER_TEST_MYSQL_URL");
        exercise(
                System.getenv("CLEVER_TEST_MYSQL_URL"),
                System.getenv("CLEVER_TEST_MYSQL_USER"),
                System.getenv("CLEVER_TEST_MYSQL_PASSWORD"),
                StandardDatabaseDialect.MYSQL);
    }

    @Test
    void recordComponentInventoryForcesComparatorReview() {
        inventory(
                ResourceRecord.class,
                "id:String",
                "gatewayId:String",
                "uri:String",
                "name:String",
                "description:String",
                "mimeType:String",
                "meta:JsonNode",
                "descriptor:JsonNode",
                "enabled:boolean",
                "visibility:Visibility",
                "teamId:String",
                "ownerId:String",
                "createdAt:long",
                "updatedAt:long",
                "version:long");
        inventory(
                PromptRecord.class,
                "id:String",
                "gatewayId:String",
                "name:String",
                "description:String",
                "arguments:JsonNode",
                "meta:JsonNode",
                "descriptor:JsonNode",
                "enabled:boolean",
                "visibility:Visibility",
                "teamId:String",
                "ownerId:String",
                "createdAt:long",
                "updatedAt:long",
                "version:long");
        inventory(
                LocalResourceRecord.class,
                "id:String",
                "uri:String",
                "name:String",
                "description:String",
                "mimeType:String",
                "content:String",
                "extensionMetadata:JsonNode",
                "tags:JsonNode",
                "enabled:boolean",
                "visibility:Visibility",
                "teamId:String",
                "ownerId:String",
                "createdAt:long",
                "updatedAt:long",
                "version:long");
        inventory(
                LocalPromptRecord.class,
                "id:String",
                "name:String",
                "displayName:String",
                "description:String",
                "template:String",
                "arguments:JsonNode",
                "tags:JsonNode",
                "enabled:boolean",
                "visibility:Visibility",
                "teamId:String",
                "ownerId:String",
                "createdAt:long",
                "updatedAt:long",
                "version:long");
    }

    private static void inventory(Class<?> type, String... expected) {
        assertThat(java.util.Arrays.stream(type.getRecordComponents())
                        .map(c -> c.getName() + ":" + c.getType().getSimpleName())
                        .toList())
                .containsExactly(expected);
    }

    private static void isolated(String urlKey) {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")), "disposable database opt-in required");
        String url = System.getenv(urlKey);
        assumeTrue(url != null && !url.isBlank(), "database URL not configured");
    }

    private static void exercise(String url, String user, String password, DatabaseDialect dialect) throws Exception {
        HikariConfig config = new HikariConfig();
        config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        config.setJdbcUrl(url);
        if (user != null) config.setUsername(user);
        if (password != null) config.setPassword(password);
        try (HikariDataSource ds = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(ds, dialect).migrate();
            var cipher = SecretCipher.fromBase64(Optional.empty());
            var registry = new JdbcRegistryStore(ds, cipher);
            var local = new JdbcLocalCatalogStore(ds, cipher);
            String prefix = UUID.randomUUID().toString().substring(0, 8);
            String gateway = prefix + "-g", r1 = prefix + "-r1", r2 = prefix + "-r2";
            String p1 = prefix + "-p1", p2 = prefix + "-p2";
            String lr1 = prefix + "-lr1", lr2 = prefix + "-lr2", lp1 = prefix + "-lp1", lp2 = prefix + "-lp2";
            String base = "test://" + prefix + "/", prompt = prefix + "-prompt-";
            long now = System.currentTimeMillis();
            registry.createGateway(new GatewayRecord(
                    gateway,
                    prefix,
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
                        List.of(),
                        List.of(
                                resource(r2, gateway, base + "b", false, now),
                                resource(r1, gateway, base + "a", true, now)),
                        List.of(
                                prompt(p2, gateway, prompt + "b", false, now),
                                prompt(p1, gateway, prompt + "a", true, now)));
                local.createResource(localResource(lr1, base + "local-a", true, now));
                local.createResource(localResource(lr2, base + "local-b", false, now));
                local.createPrompt(localPrompt(lp1, prompt + "local-a", true, now));
                local.createPrompt(localPrompt(lp2, prompt + "local-b", false, now));

                assertThat(registry.listResources(true).stream()
                                .filter(v -> gateway.equals(v.gatewayId()))
                                .map(ResourceRecord::id))
                        .containsExactly(r1, r2);
                assertThat(registry.listResources(false).stream()
                                .filter(v -> gateway.equals(v.gatewayId()))
                                .map(ResourceRecord::id))
                        .containsExactly(r1);
                assertThat(registry.listPrompts(true).stream()
                                .filter(v -> gateway.equals(v.gatewayId()))
                                .map(PromptRecord::id))
                        .containsExactly(p1, p2);
                assertThat(registry.listPrompts(false).stream()
                                .filter(v -> gateway.equals(v.gatewayId()))
                                .map(PromptRecord::id))
                        .containsExactly(p1);
                assertThat(registry.findResourcesByUri(base + "b", true))
                        .extracting(ResourceRecord::id)
                        .containsExactly(r2);
                assertThat(registry.findResourcesByUri(base + "b", false)).isEmpty();
                assertThat(registry.findPromptsByName(prompt + "b")).isEmpty();
                assertThat(local.findResourceByUri(base + "local-b"))
                        .get()
                        .extracting(LocalResourceRecord::id)
                        .isEqualTo(lr2);
                assertThat(local.findPromptByName(prompt + "local-b"))
                        .get()
                        .extracting(LocalPromptRecord::id)
                        .isEqualTo(lp2);
                assertThat(local.listResources(false).stream().map(LocalResourceRecord::id))
                        .contains(lr1)
                        .doesNotContain(lr2);
                List<String> localResourceOrder =
                        StableKeyHash.sha256(base + "local-a").compareTo(StableKeyHash.sha256(base + "local-b")) < 0
                                ? List.of(lr1, lr2)
                                : List.of(lr2, lr1);
                assertThat(local.listResources(true).stream()
                                .filter(v -> v.id().startsWith(prefix))
                                .map(LocalResourceRecord::id))
                        .containsExactlyElementsOf(localResourceOrder);
                assertThat(local.listPrompts(false).stream().map(LocalPromptRecord::id))
                        .contains(lp1)
                        .doesNotContain(lp2);
                assertThat(local.listPrompts(true).stream()
                                .filter(v -> v.id().startsWith(prefix))
                                .map(LocalPromptRecord::id))
                        .containsExactly(lp1, lp2);

                var firstSnapshot = snapshot(ds);
                assertViewMatches(firstSnapshot, registry, local, prefix, gateway, base, prompt, r1, p1);
                var mixed = listSnapshot(ds);
                assertThat(mixed.supportsLocalOnlyResourceRead(base + "local-a"))
                        .isTrue();
                assertThat(mixed.findLocalOnlyResourceByUri(base + "local-a"))
                        .get()
                        .extracting(LocalResourceRecord::id)
                        .isEqualTo(lr1);
                assertThat(mixed.supportsLocalOnlyPromptGet(prompt + "local-a")).isTrue();
                assertThat(mixed.findLocalOnlyPromptByName(prompt + "local-a"))
                        .get()
                        .extracting(LocalPromptRecord::id)
                        .isEqualTo(lp1);
                // Even an inactive or mismatched federated record sharing the stored hash
                // forces the durable lookup, regardless of visibility or display value.
                updateText(ds, "clever_resource", "uri_hash", StableKeyHash.sha256(base + "local-a"), r2);
                updateText(ds, "clever_prompt", "name_hash", StableKeyHash.sha256(prompt + "local-a"), p2);
                var ambiguous = listSnapshot(ds);
                assertThat(ambiguous.supportsLocalOnlyResourceRead(base + "local-a"))
                        .isFalse();
                assertThat(ambiguous.supportsLocalOnlyPromptGet(prompt + "local-a"))
                        .isFalse();
                updateText(ds, "clever_resource", "uri_hash", StableKeyHash.sha256(base + "b"), r2);
                updateText(ds, "clever_prompt", "name_hash", StableKeyHash.sha256(prompt + "b"), p2);
                assertThat(firstSnapshot.sameData(snapshot(ds))).isTrue();
                String secondGateway = prefix + "-g2",
                        duplicateResource = prefix + "-r0",
                        duplicatePrompt = prefix + "-p0";
                registry.createGateway(new GatewayRecord(
                        secondGateway,
                        prefix + "-second",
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
                            secondGateway,
                            List.of(),
                            List.of(resource(duplicateResource, secondGateway, base + "a", true, now)),
                            List.of(prompt(duplicatePrompt, secondGateway, prompt + "a", true, now)));
                    var duplicated = snapshot(ds);
                    assertThat(registry.findResourcesByUri(base + "a", false))
                            .extracting(ResourceRecord::id)
                            .containsExactly(duplicateResource, r1);
                    assertThat(duplicated.findResourcesByUri(base + "a", false))
                            .isEqualTo(registry.findResourcesByUri(base + "a", false));
                    assertThat(registry.findPromptsByName(prompt + "a"))
                            .extracting(PromptRecord::id)
                            .containsExactly(duplicatePrompt, p1);
                    assertThat(duplicated.findPromptsByName(prompt + "a"))
                            .isEqualTo(registry.findPromptsByName(prompt + "a"));
                    // Same stored hash but a different actual URI/name: only the Java-exact entry survives.
                    updateText(ds, "clever_resource", "uri", base + "collision", duplicateResource);
                    updateText(ds, "clever_prompt", "name", prompt + "collision", duplicatePrompt);
                    var collided = snapshot(ds);
                    assertThat(collided.findResourcesByUri(base + "a", false))
                            .isEqualTo(registry.findResourcesByUri(base + "a", false));
                    assertThat(collided.findResourcesByUri(base + "a", false))
                            .extracting(ResourceRecord::id)
                            .containsExactly(r1);
                    assertThat(collided.findPromptsByName(prompt + "a"))
                            .isEqualTo(registry.findPromptsByName(prompt + "a"));
                    assertThat(collided.findPromptsByName(prompt + "a"))
                            .extracting(PromptRecord::id)
                            .containsExactly(p1);
                    assertThat(duplicated.sameData(collided)).isFalse();
                } finally {
                    try (Connection c = ds.getConnection();
                            var ps = c.prepareStatement("DELETE FROM clever_gateway WHERE id=?")) {
                        ps.setString(1, secondGateway);
                        ps.executeUpdate();
                    }
                }
                var exposedTags = firstSnapshot
                        .findLocalResourceByUri(base + "local-a")
                        .orElseThrow()
                        .tags();
                ((tools.jackson.databind.node.ArrayNode) exposedTags).add("mutated by caller");
                assertThat(firstSnapshot
                                .findLocalResourceByUri(base + "local-a")
                                .orElseThrow()
                                .tags()
                                .size())
                        .isZero();
                assertThatThrownBy(() -> firstSnapshot.listResources(true).clear())
                        .isInstanceOf(UnsupportedOperationException.class);
                var exposedArguments = firstSnapshot.getPrompt(p1).orElseThrow().arguments();
                ((tools.jackson.databind.node.ArrayNode) exposedArguments).add("changed");
                assertThat(firstSnapshot.getPrompt(p1).orElseThrow().arguments().size())
                        .isZero();
                var exposedPromptTags =
                        firstSnapshot.getLocalPrompt(lp1).orElseThrow().tags();
                ((tools.jackson.databind.node.ArrayNode) exposedPromptTags).add("changed");
                assertThat(firstSnapshot
                                .getLocalPrompt(lp1)
                                .orElseThrow()
                                .tags()
                                .size())
                        .isZero();
                assertThat(firstSnapshot.sameData(snapshot(ds))).isTrue();
                String deep = "{\"x\":".repeat(100) + "0" + "}".repeat(100);
                updateText(ds, "clever_resource", "meta", deep, r1);
                var deepSnapshot = snapshot(ds);
                assertThat(deepSnapshot.sameData(deepSnapshot)).isFalse();
                // A large descriptor prevents cache reuse, but stable storage must still refresh.
                var large = new JdbcCompositeSnapshotLoader(
                        ds,
                        cipher,
                        new JdbcToolDiscoverySnapshotData.Capabilities(true, false, false),
                        false,
                        null,
                        null,
                        true);
                var published = large.load().resourcesAndPrompts();
                assertThat(published.getResource(r1).orElseThrow().meta().toString())
                        .isEqualTo(deep);
                assertThat(published.sameData(published)).isFalse();
                String wide = "[" + "0,".repeat(20_000) + "1]";
                updateText(ds, "clever_resource", "meta", wide, r1);
                assertThat(large.load()
                                .resourcesAndPrompts()
                                .getResource(r1)
                                .orElseThrow()
                                .meta()
                                .size())
                        .isEqualTo(20_001);
                updateText(ds, "clever_resource", "meta", null, r1);
                try (Connection c = ds.getConnection()) {
                    assertThatThrownBy(() -> JdbcResourcePromptSnapshot.load(c, false))
                            .isInstanceOf(IllegalArgumentException.class);
                    c.setAutoCommit(false);
                    var withoutLocal = JdbcResourcePromptSnapshot.load(c, false);
                    assertThatThrownBy(() -> withoutLocal.listLocalResources(true))
                            .isInstanceOf(IllegalStateException.class);
                    assertThat(withoutLocal.sameData(firstSnapshot)).isFalse();
                    c.rollback();
                }
                if (dialect == StandardDatabaseDialect.H2) {
                    try (Connection c = ds.getConnection()) {
                        c.setTransactionIsolation(Connection.TRANSACTION_READ_UNCOMMITTED);
                        c.setAutoCommit(false);
                        assertThatThrownBy(() -> JdbcResourcePromptSnapshot.load(c, true))
                                .isInstanceOf(IllegalArgumentException.class);
                        c.rollback();
                    }
                }

                setGatewayEnabled(ds, gateway, false);
                assertThat(registry.listResources(true).stream().map(ResourceRecord::id))
                        .contains(r1, r2);
                assertThat(registry.listResources(false).stream().map(ResourceRecord::id))
                        .doesNotContain(r1, r2);
                assertThat(registry.findResourcesByUri(base + "a", false)).isEmpty();
                assertThat(registry.findResourcesByUri(base + "a", true))
                        .extracting(ResourceRecord::id)
                        .containsExactly(r1);
                assertThat(registry.findPromptsByName(prompt + "a")).isEmpty();
                var disabledSnapshot = snapshot(ds);
                assertViewMatches(disabledSnapshot, registry, local, prefix, gateway, base, prompt, r1, p1);
                assertThat(firstSnapshot.sameData(disabledSnapshot)).isFalse();
                setGatewayEnabled(ds, gateway, true);

                // Corrupt the displayed keys without changing the hash to simulate a collision or legacy writer.
                updateText(ds, "clever_resource", "uri", base + "different", r1);
                updateText(ds, "clever_prompt", "name", prompt + "different", p1);
                updateText(ds, "clever_local_resource", "uri", base + "local-different", lr1);
                updateText(ds, "clever_local_prompt", "name", prompt + "local-different", lp1);
                assertThat(registry.findResourcesByUri(base + "a", true)).isEmpty();
                assertThat(registry.findResourcesByUri(base + "different", true))
                        .isEmpty();
                assertThat(registry.findPromptsByName(prompt + "a")).isEmpty();
                assertThat(registry.findPromptsByName(prompt + "different")).isEmpty();
                assertThat(local.findResourceByUri(base + "local-a")).isEmpty();
                assertThat(local.findResourceByUri(base + "local-different")).isEmpty();
                assertThat(local.findPromptByName(prompt + "local-a")).isEmpty();
                assertThat(local.findPromptByName(prompt + "local-different")).isEmpty();
                assertThat(registry.getResource(r1)).isPresent();
                assertThat(registry.getPrompt(p1)).isPresent();
                var corruptSnapshot = snapshot(ds);
                assertViewMatches(corruptSnapshot, registry, local, prefix, gateway, base, prompt, r1, p1);
                assertThat(firstSnapshot.sameData(corruptSnapshot)).isFalse();
                String originalHash = StableKeyHash.sha256(base + "b");
                updateText(ds, "clever_resource", "uri_hash", originalHash.toUpperCase(java.util.Locale.ROOT), r2);
                assertThatThrownBy(() -> snapshot(ds))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Noncanonical catalog hash");
                var lists = listSnapshot(ds);
                assertThat(lists.supportsLocalOnlyResourceRead(base + "local-a"))
                        .isFalse();
                assertThat(lists.listResources(true).stream()
                                .filter(v -> gateway.equals(v.gatewayId()))
                                .toList())
                        .isEqualTo(registry.listResources(true).stream()
                                .filter(v -> gateway.equals(v.gatewayId()))
                                .toList());
                assertThat(lists.listPrompts(true).stream()
                                .filter(v -> gateway.equals(v.gatewayId()))
                                .toList())
                        .isEqualTo(registry.listPrompts(true).stream()
                                .filter(v -> gateway.equals(v.gatewayId()))
                                .toList());
                assertThat(lists.listLocalResources(true).stream()
                                .filter(v -> v.id().startsWith(prefix))
                                .toList())
                        .isEqualTo(local.listResources(true).stream()
                                .filter(v -> v.id().startsWith(prefix))
                                .toList());
                assertThat(lists.listLocalPrompts(true).stream()
                                .filter(v -> v.id().startsWith(prefix))
                                .toList())
                        .isEqualTo(local.listPrompts(true).stream()
                                .filter(v -> v.id().startsWith(prefix))
                                .toList());
                assertThat(lists.sameData(listSnapshot(ds))).isTrue();
                assertThat(lists.sameData(corruptSnapshot)).isFalse();
                for (var lookup : List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                        () -> lists.getResource(r1),
                        () -> lists.getPrompt(p1),
                        () -> lists.findResourcesByUri(base + "a", true),
                        () -> lists.findPromptsByName(prompt + "a"),
                        () -> lists.getLocalResource(lr1),
                        () -> lists.getLocalPrompt(lp1),
                        () -> lists.findLocalResourceByUri(base + "local-a"),
                        () -> lists.findLocalPromptByName(prompt + "local-a"))) {
                    assertThatThrownBy(lookup)
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage("Resource/Prompt snapshot lookup unavailable");
                }
                updateText(ds, "clever_resource", "uri_hash", originalHash, r2);
                assertThat(lists.sameData(listSnapshot(ds))).isFalse();
                if (dialect == StandardDatabaseDialect.H2) {
                    // Simulate a legacy/externally corrupted database. Production schema has an FK;
                    // this fixture intentionally disables it to exercise existing read semantics.
                    try (Connection c = ds.getConnection();
                            var st = c.createStatement()) {
                        st.execute("SET REFERENTIAL_INTEGRITY FALSE");
                        try {
                            try (var ps = c.prepareStatement("UPDATE clever_resource SET gateway_id=? WHERE id=?")) {
                                ps.setString(1, prefix + "-missing");
                                ps.setString(2, r2);
                                assertThat(ps.executeUpdate()).isEqualTo(1);
                            }
                        } finally {
                            st.execute("SET REFERENTIAL_INTEGRITY TRUE");
                        }
                    }
                    assertThat(registry.listResources(true).stream().map(ResourceRecord::id))
                            .doesNotContain(r2);
                    assertThat(registry.findResourcesByUri(base + "b", true))
                            .extracting(ResourceRecord::id)
                            .containsExactly(r2);
                    assertThat(registry.findResourcesByUri(base + "b", false)).isEmpty();
                    assertThat(registry.getResource(r2)).isPresent();
                    var orphanSnapshot = snapshot(ds);
                    assertViewMatches(orphanSnapshot, registry, local, prefix, gateway, base, prompt, r1, p1);
                    assertThat(orphanSnapshot.findResourcesByUri(base + "b", true))
                            .extracting(ResourceRecord::id)
                            .containsExactly(r2);
                    assertThat(orphanSnapshot.findResourcesByUri(base + "b", false))
                            .isEmpty();
                }
            } finally {
                try (Connection c = ds.getConnection()) {
                    for (String[] entry : List.of(
                            new String[] {"clever_local_resource", lr1},
                            new String[] {"clever_local_resource", lr2},
                            new String[] {"clever_local_prompt", lp1},
                            new String[] {"clever_local_prompt", lp2},
                            new String[] {"clever_resource", r2},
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

    private static JdbcResourcePromptSnapshot snapshot(HikariDataSource ds) throws Exception {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                var value = JdbcResourcePromptSnapshot.load(c, true);
                c.commit();
                return value;
            } catch (Exception e) {
                c.rollback();
                throw e;
            }
        }
    }

    private static JdbcResourcePromptSnapshot listSnapshot(HikariDataSource ds) throws Exception {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                var result = JdbcResourcePromptSnapshot.loadLists(c, true);
                c.commit();
                return result;
            } catch (Exception e) {
                c.rollback();
                throw e;
            }
        }
    }

    private static void assertViewMatches(
            JdbcResourcePromptSnapshot view,
            JdbcRegistryStore registry,
            JdbcLocalCatalogStore local,
            String prefix,
            String gateway,
            String base,
            String prompt,
            String r1,
            String p1)
            throws Exception {
        for (boolean all : List.of(false, true)) {
            assertThat(view.listResources(all).stream()
                            .filter(v -> gateway.equals(v.gatewayId()))
                            .toList())
                    .isEqualTo(registry.listResources(all).stream()
                            .filter(v -> gateway.equals(v.gatewayId()))
                            .toList());
            assertThat(view.listPrompts(all).stream()
                            .filter(v -> gateway.equals(v.gatewayId()))
                            .toList())
                    .isEqualTo(registry.listPrompts(all).stream()
                            .filter(v -> gateway.equals(v.gatewayId()))
                            .toList());
            assertThat(view.listLocalResources(all).stream()
                            .filter(v -> v.id().startsWith(prefix))
                            .toList())
                    .isEqualTo(local.listResources(all).stream()
                            .filter(v -> v.id().startsWith(prefix))
                            .toList());
            assertThat(view.listLocalPrompts(all).stream()
                            .filter(v -> v.id().startsWith(prefix))
                            .toList())
                    .isEqualTo(local.listPrompts(all).stream()
                            .filter(v -> v.id().startsWith(prefix))
                            .toList());
            for (String suffix : List.of("a", "b", "different"))
                assertThat(view.findResourcesByUri(base + suffix, all))
                        .isEqualTo(registry.findResourcesByUri(base + suffix, all));
        }
        assertThat(view.getResource(r1)).isEqualTo(registry.getResource(r1));
        assertThat(view.getPrompt(p1)).isEqualTo(registry.getPrompt(p1));
        assertThat(view.getLocalResource(prefix + "-lr1")).isEqualTo(local.getResource(prefix + "-lr1"));
        assertThat(view.getLocalPrompt(prefix + "-lp1")).isEqualTo(local.getPrompt(prefix + "-lp1"));
        for (String suffix : List.of("a", "b", "different")) {
            assertThat(view.findPromptsByName(prompt + suffix)).isEqualTo(registry.findPromptsByName(prompt + suffix));
            assertThat(view.findLocalResourceByUri(base + "local-" + suffix))
                    .isEqualTo(local.findResourceByUri(base + "local-" + suffix));
            assertThat(view.findLocalPromptByName(prompt + "local-" + suffix))
                    .isEqualTo(local.findPromptByName(prompt + "local-" + suffix));
        }
    }

    private static void setGatewayEnabled(HikariDataSource ds, String id, boolean enabled) throws Exception {
        try (Connection c = ds.getConnection();
                var ps = c.prepareStatement("UPDATE clever_gateway SET enabled=? WHERE id=?")) {
            ps.setBoolean(1, enabled);
            ps.setString(2, id);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private static void updateText(HikariDataSource ds, String table, String column, String value, String id)
            throws Exception {
        try (Connection c = ds.getConnection();
                var ps = c.prepareStatement("UPDATE " + table + " SET " + column + "=? WHERE id=?")) {
            ps.setString(1, value);
            ps.setString(2, id);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private static ResourceRecord resource(String id, String gateway, String uri, boolean enabled, long now) {
        return new ResourceRecord(
                id,
                gateway,
                uri,
                id,
                null,
                "text/plain",
                null,
                enabled,
                Visibility.PRIVATE,
                null,
                "owner",
                now,
                now,
                1);
    }

    private static PromptRecord prompt(String id, String gateway, String name, boolean enabled, long now) {
        return new PromptRecord(
                id,
                gateway,
                name,
                null,
                JSON.createArrayNode(),
                null,
                enabled,
                Visibility.PRIVATE,
                null,
                "owner",
                now,
                now,
                1);
    }

    private static LocalResourceRecord localResource(String id, String uri, boolean enabled, long now) {
        return new LocalResourceRecord(
                id,
                uri,
                id,
                null,
                "text/plain",
                "content",
                JSON.createArrayNode(),
                enabled,
                Visibility.PRIVATE,
                null,
                "owner",
                now,
                now,
                1);
    }

    private static LocalPromptRecord localPrompt(String id, String name, boolean enabled, long now) {
        return new LocalPromptRecord(
                id,
                name,
                name,
                null,
                "template",
                JSON.createArrayNode(),
                JSON.createArrayNode(),
                enabled,
                Visibility.PRIVATE,
                null,
                "owner",
                now,
                now,
                1);
    }
}
