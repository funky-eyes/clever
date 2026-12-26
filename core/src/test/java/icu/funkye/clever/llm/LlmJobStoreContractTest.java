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
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LlmJobStoreContractTest {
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
            var jobs = writer.require(LlmJobStore.class);
            var reader = stores(second, dialect);
            var replica = reader.require(LlmJobStore.class);
            var summaries = new ConcurrentLinkedQueue<LlmUsageObjectEvents.Event>();
            var producer = ((JdbcLlmUsageStore) writer.require(LlmUsageStore.class)).objectEvents();
            var subscriber = ((JdbcLlmUsageStore) reader.require(LlmUsageStore.class)).objectEvents();
            var detachWriter = producer.subscribeJobs(summaries::add);
            var detachReader = subscriber.subscribeJobs(summaries::add);
            var files = writer.require(LlmFileStore.class);
            var registry = writer.require(LlmRegistry.class);
            var callers = writer.require(LlmCallerStore.class);
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser(id(), null, null, "hash", false, List.of());
            String team = identities.createTeam(id(), "", owner.id(), List.of()).id();
            String other =
                    identities.createTeam(id(), "", owner.id(), List.of()).id();
            var provider = new LlmRegistry.Provider(
                    id(), LlmRegistry.PLATFORM, id(), "https://example.test/v1", "openai", true, true, 0);
            registry.createProvider(provider, "test-only");
            var batch = model(registry, provider.id(), "batch", team, other);
            var tune = model(registry, provider.id(), "fine_tuning", team);
            var file = model(registry, provider.id(), "files", team, other);
            var validation = model(registry, provider.id(), "files", team);
            var all = Set.of(batch.id(), tune.id(), file.id(), validation.id());
            var caller = token(owner.id(), team);
            var peer = token(owner.id(), team);
            callers.issue(caller, all);
            callers.issue(peer, all);
            long now = Instant.now().getEpochSecond();
            var input = new LlmJobStore.Input("file-" + id(), "wire-input", file.name(), file.id());
            var inputs = Map.of("input_file_id", input);
            var a = job(batch, caller, "native-A", inputs, now);
            var b = job(batch, caller, "native-a", inputs, now + 1);
            var training = job(
                    tune,
                    caller,
                    "native-A",
                    Map.of(
                            "training_file",
                            input,
                            "validation_file",
                            new LlmJobStore.Input("file-" + id(), "wire-eval", validation.name(), validation.id())),
                    now);
            jobs.insert(a);
            jobs.insert(b);
            var trainingOutput = output(file, "wire-results-" + id(), now);
            jobs.insert(training, List.of(trainingOutput));
            assertThat(files.originVisible(team, caller.jti(), trainingOutput.id()))
                    .isTrue();
            assertThat(files.originVisible(other, caller.jti(), trainingOutput.id()))
                    .isFalse();
            assertThat(files.list(team, caller.jti(), null, null, false, 1).data())
                    .containsExactly(trainingOutput);
            var events = Map.of("evt-a", "native-Case", "evt-b", "native-case");
            var gate = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(2)) {
                var first = executor.submit(() -> {
                    gate.await();
                    jobs.rememberEvents(team, training.id(), events);
                    return null;
                });
                var secondPoll = executor.submit(() -> {
                    gate.await();
                    replica.rememberEvents(team, training.id(), events);
                    return null;
                });
                gate.countDown();
                first.get(10, TimeUnit.SECONDS);
                secondPoll.get(10, TimeUnit.SECONDS);
            }
            assertThat(replica.eventCursor(team, training.id(), "evt-a")).contains("native-Case");
            assertThat(replica.eventCursor(team, training.id(), "evt-b")).contains("native-case");
            assertThat(replica.eventCursor(team, training.id(), "EVT-A")).isEmpty();
            assertThat(replica.eventCursor(other, training.id(), "evt-a")).isEmpty();
            assertThat(replica.eventCursor(team, b.id(), "evt-a")).isEmpty();
            assertThatThrownBy(
                            () -> jobs.rememberEvents(team, training.id(), Map.of("evt-a", "changed", "evt-c", "new")))
                    .isInstanceOf(SQLException.class);
            assertThat(replica.eventCursor(team, training.id(), "evt-c")).isEmpty();
            assertThatThrownBy(() -> jobs.insert(job(batch, caller, "native-A", inputs, now)))
                    .isInstanceOf(SQLException.class);
            assertThat(replica.find(team, peer.jti(), "batch", a.id())).contains(a);
            assertThat(replica.find(team, caller.jti(), "fine_tuning", a.id())).isEmpty();
            assertThat(replica.findBound(other, "batch", a.id())).isEmpty();
            assertThat(replica.find(other, caller.jti(), "batch", a.id())).isEmpty();
            assertThat(replica.list(team, peer.jti(), "batch", null, 1))
                    .isEqualTo(new LlmJobStore.Page(List.of(b), true));
            assertThat(replica.list(team, peer.jti(), "batch", b.id(), 1))
                    .isEqualTo(new LlmJobStore.Page(List.of(a), false));
            assertThatThrownBy(
                            () -> replica.list(team, peer.jti(), "batch", b.id().toUpperCase(java.util.Locale.ROOT), 1))
                    .isInstanceOf(NoSuchElementException.class);
            assertThat(replica.find(team, peer.jti(), "fine_tuning", training.id()))
                    .contains(training);
            callers.update(peer, 0, Set.of(batch.id(), tune.id(), file.id()), null);
            assertThat(files.originVisible(team, peer.jti(), trainingOutput.id()))
                    .isFalse();
            assertThat(files.list(team, peer.jti(), null, null, false, 1).data())
                    .isEmpty();
            assertThatThrownBy(() -> files.list(team, peer.jti(), null, trainingOutput.id(), false, 1))
                    .isInstanceOf(NoSuchElementException.class);
            assertThat(replica.list(team, peer.jti(), "fine_tuning", null, 1).data())
                    .isEmpty();
            assertThatThrownBy(() -> replica.list(team, peer.jti(), "fine_tuning", training.id(), 1))
                    .isInstanceOf(NoSuchElementException.class);
            assertThat(replica.find(team, peer.jti(), "batch", a.id())).contains(a);
            callers.update(peer, 1, Set.of(batch.id()), null);
            assertThat(replica.find(team, peer.jti(), "batch", a.id())).isEmpty();
            assertThat(replica.findBound(team, "batch", a.id())).contains(a);

            // Preserve the stable alias and provider-native model case on all database collations.
            try (var c = db.getConnection();
                    var rename = c.prepareStatement("UPDATE clever_llm_model SET provider_model=? WHERE id=?")) {
                var source = registry.model(LlmRegistry.PLATFORM, batch.catalogModelId())
                        .orElseThrow();
                rename.setString(1, source.providerModel().toUpperCase(java.util.Locale.ROOT));
                rename.setString(2, source.id());
                assertThat(rename.executeUpdate()).isOne();
                assertThat(replica.list(team, caller.jti(), "batch", null, 1).data())
                        .isEmpty();
                rename.setString(1, source.providerModel());
                assertThat(rename.executeUpdate()).isOne();
            }

            var output = output(file, "wire-output-" + id(), now);
            var collision = output(file, "wire-collision-" + id(), now);
            files.insert(collision);
            assertThatThrownBy(() -> jobs.update(a, running(), List.of(output, collision)))
                    .isInstanceOf(SQLException.class);
            assertThat(replica.findBound(team, "batch", a.id())).contains(a);
            assertThat(files.find(team, output.id())).isEmpty();
            var newer = replica.update(a, running(), List.of(output));
            assertThat(newer.revision()).isOne();
            assertThat(files.find(team, output.id())).contains(output);
            callers.update(peer, 2, Set.of(file.id()), null);
            assertThat(files.originVisible(team, peer.jti(), output.id())).isFalse();
            assertThat(files.originVisible(team, peer.jti(), collision.id())).isTrue();
            assertThat(files.list(team, peer.jti(), null, null, false, 1).data())
                    .containsExactly(collision);
            assertThat(files.originVisible(team, caller.jti(), output.id())).isTrue();
            assertThat(jobs.update(a, a.snapshot())).isEqualTo(newer);
            assertThatThrownBy(() -> jobs.insert(job(batch, caller, "wire-rolled-back", inputs, now), List.of(output)))
                    .isInstanceOf(SQLException.class);
            assertThat(replica.list(team, caller.jti(), "batch", null, 100).data())
                    .hasSize(2);
            assertThat(files.remove(team, output.id())).isTrue();
            assertThat(files.remove(team, output.id())).isFalse();
            assertThat(replica.knowsOutput(team, a.id(), output.id(), output.upstreamId()))
                    .isTrue();
            assertThat(replica.knowsOutput(other, a.id(), output.id(), output.upstreamId()))
                    .isFalse();
            assertThat(replica.knowsOutput(team, b.id(), output.id(), output.upstreamId()))
                    .isFalse();
            assertThat(replica.knowsOutput(team, a.id(), collision.id(), output.upstreamId()))
                    .isFalse();
            assertThat(replica.knowsOutput(
                            team, a.id(), output.id(), output.upstreamId().toUpperCase(java.util.Locale.ROOT)))
                    .isFalse();
            var completed =
                    new LlmJobStore.Snapshot("{\"status\":\"completed\"}", "completed", true, 120L, 67L, null, null);
            // A failed output binding rolls back the terminal transition. No notification may escape.
            assertThatThrownBy(() -> jobs.update(a, completed, List.of(collision)))
                    .isInstanceOf(SQLException.class);
            assertThat(replica.findBound(team, a.kind(), a.id())).contains(newer);
            assertThat(summaries).isEmpty();
            var winner = jobs.update(a, completed, List.of(output));
            assertThat(winner.revision()).isEqualTo(2);
            assertThat(files.find(team, output.id())).isEmpty();
            assertThat(files.list(team, caller.jti(), null, null, false, 10).data())
                    .doesNotContain(output);
            var ignored = output(file, "wire-stale-" + id(), now);
            assertThat(replica.update(newer, running(), List.of(ignored))).isEqualTo(winner);
            assertThat(files.find(team, ignored.id())).isEmpty();

            assertThat(replica.update(a, completed, List.of())).isEqualTo(winner);
            assertThat(summaries).hasSize(1);
            var batchSummary = (LlmUsageObjectEvents.JobTerminal) summaries.remove();
            assertThat(batchSummary.kind()).isEqualTo("batch");
            assertThat(batchSummary.status()).isEqualTo("completed");
            assertThat(batchSummary.input()).isEqualTo(120L);
            assertThat(batchSummary.output()).isEqualTo(67L);
            assertThat(batchSummary.trained()).isNull();

            var success = new LlmJobStore.Snapshot(
                    "{\"status\":\"succeeded\"}", "succeeded", true, null, null, 961L, "ft:private");
            var failed = new LlmJobStore.Snapshot("{\"status\":\"failed\"}", "failed", true, null, null, null, null);
            var ready = new CountDownLatch(2);
            var go = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(2)) {
                var left = executor.submit(finish(jobs, training, success, ready, go));
                var right = executor.submit(finish(replica, training, failed, ready, go));
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                var result = left.get(10, TimeUnit.SECONDS);
                assertThat(right.get(10, TimeUnit.SECONDS)).isEqualTo(result);
                assertThat(result.revision()).isOne();
                assertThat(result.snapshot()).isIn(success, failed);
                assertThat(summaries).hasSize(1);
                var terminal = (LlmUsageObjectEvents.JobTerminal) summaries.remove();
                assertThat(terminal.kind()).isEqualTo("fine_tuning");
                assertThat(terminal.status()).isEqualTo(result.snapshot().status());
                assertThat(terminal.trained()).isEqualTo(result.snapshot().trainedTokens());
                assertThat(terminal.toString()).doesNotContain("ft:private", training.upstreamId(), team);
                assertThat(replica.findBound(team, "fine_tuning", training.id()))
                        .contains(result);
            }
            var immediate = job(batch, caller, "native-immediate", inputs, now + 2, completed);
            assertThatThrownBy(() -> jobs.insert(immediate, List.of(collision))).isInstanceOf(SQLException.class);
            assertThat(summaries).isEmpty();
            jobs.insert(immediate);
            assertThatThrownBy(() -> replica.insert(immediate)).isInstanceOf(SQLException.class);
            assertThat(jobs.update(immediate, failed)).isEqualTo(immediate);
            assertThat(summaries).hasSize(1);
            assertThat(((LlmUsageObjectEvents.JobTerminal) summaries.remove()).status())
                    .isEqualTo("completed");
            detachReader.run();
            detachWriter.run();
            registry.updateProvider(provider, true, "rotated-test-only");
            assertThat(replica.find(team, caller.jti(), "batch", a.id())).isEmpty();
            assertThat(replica.list(team, caller.jti(), "fine_tuning", null, 1).data())
                    .isEmpty();
            assertThat(replica.findBound(team, "batch", a.id())).contains(winner);
        }
    }

    private static Callable<LlmJobStore.Entry> finish(
            LlmJobStore store,
            LlmJobStore.Entry job,
            LlmJobStore.Snapshot snapshot,
            CountDownLatch ready,
            CountDownLatch go) {
        return () -> {
            ready.countDown();
            assertThat(go.await(5, TimeUnit.SECONDS)).isTrue();
            return store.update(job, snapshot);
        };
    }

    private static LlmRegistry.Model model(LlmRegistry registry, String provider, String capability, String... teams)
            throws SQLException {
        var catalog = new LlmRegistry.Model(
                id(),
                LlmRegistry.PLATFORM,
                capability + "-" + id(),
                provider,
                "wire-" + capability,
                true,
                0,
                LlmRegistry.Capability.fromWireName(capability));
        registry.createModel(catalog);
        for (var team : teams) registry.grantModel(catalog.id(), team);
        return registry.models(teams[0], "", 100).stream()
                .filter(m -> m.name().equals(catalog.name()))
                .findFirst()
                .orElseThrow();
    }

    private static LlmJobStore.Entry job(
            LlmRegistry.Model model,
            ApiTokenRecord caller,
            String upstream,
            Map<String, LlmJobStore.Input> inputs,
            long now) {
        return job(
                model,
                caller,
                upstream,
                inputs,
                now,
                new LlmJobStore.Snapshot("{\"status\":\"queued\"}", "queued", false, null, null, null, null));
    }

    private static LlmJobStore.Entry job(
            LlmRegistry.Model model,
            ApiTokenRecord caller,
            String upstream,
            Map<String, LlmJobStore.Input> inputs,
            long now,
            LlmJobStore.Snapshot snapshot) {
        return new LlmJobStore.Entry(
                "job-" + id(),
                model.capability().wireName(),
                model.teamId(),
                caller.jti(),
                model.name(),
                model.id(),
                model.providerId(),
                0,
                model.providerModel(),
                upstream,
                inputs,
                now,
                0,
                snapshot);
    }

    private static LlmFileStore.Entry output(LlmRegistry.Model file, String nativeId, long now) {
        return new LlmFileStore.Entry(
                "file-" + id(),
                file.teamId(),
                file.name(),
                file.id(),
                file.providerId(),
                0,
                nativeId,
                "out.jsonl",
                "batch_output",
                42,
                now,
                "processed",
                null);
    }

    private static LlmJobStore.Snapshot running() {
        return new LlmJobStore.Snapshot("{\"status\":\"in_progress\"}", "in_progress", false, null, null, null, null);
    }

    private static StoreRegistry stores(HikariDataSource db, StandardDatabaseDialect dialect) {
        var builder = StoreRegistry.builder();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        new LlmJdbcModule().register(builder, new JdbcStoreContext(db, dialect, cipher));
        return builder.build();
    }

    private static ApiTokenRecord token(String subject, String team) {
        String id = id();
        long now = Instant.now().getEpochSecond();
        return new ApiTokenRecord(id, subject, id, Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
