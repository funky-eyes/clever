package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.JdbcStoreContext;
import icu.funkye.clever.persistence.LlmJdbcModule;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LlmFileStoreContractTest {
    @Test
    void h2() throws Exception {
        exercise(StandardDatabaseDialect.H2, "jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
    }

    @Test
    void postgres() throws Exception {
        external(StandardDatabaseDialect.POSTGRESQL, "POSTGRES");
    }

    @Test
    void mysql() throws Exception {
        external(StandardDatabaseDialect.MYSQL, "MYSQL");
    }

    private static void external(StandardDatabaseDialect dialect, String name) throws Exception {
        String prefix = "CLEVER_TEST_" + name + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank(), name + " test database not configured");
        exercise(dialect, url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"));
    }

    private static void exercise(StandardDatabaseDialect dialect, String url, String user, String password)
            throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(2);
        try (var db = new HikariDataSource(config);
                var second = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, dialect).migrate();
            var writer = stores(db, dialect);
            var files = writer.require(LlmFileStore.class);
            var replica = stores(second, dialect).require(LlmFileStore.class);
            var registry = writer.require(LlmRegistry.class);
            var callers = writer.require(LlmCallerStore.class);
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser(id(), null, null, "hash", false, List.of());
            var team = identities.createTeam(id(), "", owner.id(), List.of()).id();
            var other = identities.createTeam(id(), "", owner.id(), List.of()).id();
            var provider = new LlmRegistry.Provider(
                    id(), LlmRegistry.PLATFORM, id(), "https://example.test/v1", "openai", true, true, 0);
            registry.createProvider(provider, "test-only");
            var catalog = new LlmRegistry.Model(
                    id(),
                    LlmRegistry.PLATFORM,
                    "files-" + id(),
                    provider.id(),
                    "files",
                    true,
                    0,
                    LlmRegistry.Capability.fromWireName("files"));
            registry.createModel(catalog);
            registry.grantModel(catalog.id(), team);
            registry.grantModel(catalog.id(), other);
            var model = registry.models(team, "", 10).getFirst();
            var otherModel = registry.models(other, "", 10).getFirst();
            long now = Instant.now().getEpochSecond();
            var caller = token(owner.id(), team, now);
            callers.issue(caller, Set.of(model.id()));
            var noGrant = token(owner.id(), team, now);
            callers.issue(noGrant, Set.of());

            String prefix = "file-" + id();
            var a = file(model, prefix + "a", "remote-A", "batch", now, null);
            var b = file(model, prefix + "b", "remote-a", "batch", now, now + 3600);
            var c = file(model, prefix + "c", "remote-c", "fine-tune", now + 1, null);
            var expired = file(model, prefix + "d", "remote-d", "batch", now - 1, now);
            var foreign = file(otherModel, prefix + "e", "remote-e", "batch", now, null);
            for (var item : List.of(c, expired, foreign, b, a)) files.insert(item);
            assertThatThrownBy(() -> files.insert(file(otherModel, prefix + "f", "remote-A", "batch", now, null)))
                    .isInstanceOf(SQLException.class);
            assertThat(replica.find(team, a.id())).contains(a);
            assertThat(replica.find(other, a.id())).isEmpty();
            assertThat(replica.findVisible(team, caller.jti(), a.id())).contains(a);
            assertThat(replica.findVisible(team, noGrant.jti(), a.id())).isEmpty();
            assertThat(replica.findVisible(team, caller.jti(), expired.id())).isEmpty();
            assertThat(replica.findVisible(other, caller.jti(), a.id())).isEmpty();
            assertThat(replica.remove(other, a.id())).isFalse();

            assertThat(replica.list(team, caller.jti(), null, null, true, 2))
                    .isEqualTo(new LlmFileStore.Page(List.of(a, b), true));
            assertThat(replica.list(team, caller.jti(), null, b.id(), true, 2))
                    .isEqualTo(new LlmFileStore.Page(List.of(c), false));
            assertThat(replica.list(team, caller.jti(), "batch", null, false, 1))
                    .isEqualTo(new LlmFileStore.Page(List.of(b), true));
            assertThat(replica.list(team, caller.jti(), "batch", b.id(), false, 1))
                    .isEqualTo(new LlmFileStore.Page(List.of(a), false));
            assertThat(replica.list(team, noGrant.jti(), null, null, false, 10).data())
                    .isEmpty();
            for (var hidden : List.of(foreign, expired, c)) {
                assertThatThrownBy(() -> replica.list(team, caller.jti(), "batch", hidden.id(), false, 10))
                        .isInstanceOf(NoSuchElementException.class);
            }
            assertThatThrownBy(() -> replica.list(team, noGrant.jti(), null, a.id(), false, 1))
                    .isInstanceOf(NoSuchElementException.class);

            callers.update(caller, 0, Set.of(), null);
            assertThat(replica.findVisible(team, caller.jti(), a.id())).isEmpty();
            assertThat(replica.list(team, caller.jti(), null, null, false, 10).data())
                    .isEmpty();
            callers.update(caller, 1, Set.of(model.id()), null);
            assertThat(replica.remove(team, c.id())).isTrue();
            assertThat(files.find(team, c.id())).isEmpty();
            assertThat(files.list(team, caller.jti(), null, null, true, 10).data())
                    .containsExactly(a, b);
            // Even a legacy writer changing only the case of the alias invalidates the original binding.
            try (var connection = db.getConnection();
                    var rename = connection.prepareStatement("UPDATE clever_llm_model SET name=? WHERE id=?")) {
                rename.setString(1, model.name().toUpperCase(java.util.Locale.ROOT));
                rename.setString(2, model.id());
                assertThat(rename.executeUpdate()).isOne();
                assertThat(replica.findVisible(team, caller.jti(), a.id())).isEmpty();
                assertThat(replica.list(team, caller.jti(), null, null, true, 10)
                                .data())
                        .isEmpty();
                assertThatThrownBy(() -> replica.list(team, caller.jti(), null, a.id(), true, 10))
                        .isInstanceOf(NoSuchElementException.class);
                rename.setString(1, model.name());
                assertThat(rename.executeUpdate()).isOne();
            }
            registry.updateProvider(provider, true, "rotated-test-only");
            assertThat(replica.findVisible(team, caller.jti(), a.id())).isEmpty();
            assertThat(replica.list(team, caller.jti(), null, null, false, 10).data())
                    .isEmpty();
            assertThatThrownBy(() -> replica.list(team, caller.jti(), null, a.id(), false, 10))
                    .isInstanceOf(NoSuchElementException.class);
            registry.revokeModel(catalog.id(), team);
            assertThat(replica.find(team, a.id())).isEmpty();
        }
    }

    private static StoreRegistry stores(HikariDataSource db, StandardDatabaseDialect dialect) {
        var builder = StoreRegistry.builder();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        new LlmJdbcModule().register(builder, new JdbcStoreContext(db, dialect, cipher));
        return builder.build();
    }

    private static LlmFileStore.Entry file(
            LlmRegistry.Model model, String id, String upstream, String purpose, long createdAt, Long expiresAt) {
        return new LlmFileStore.Entry(
                id,
                model.teamId(),
                model.name(),
                model.id(),
                model.providerId(),
                0,
                upstream,
                "input.jsonl",
                purpose,
                128,
                createdAt,
                "processed",
                expiresAt);
    }

    private static ApiTokenRecord token(String subject, String team, long now) {
        String id = id();
        return new ApiTokenRecord(id, subject, id, Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
