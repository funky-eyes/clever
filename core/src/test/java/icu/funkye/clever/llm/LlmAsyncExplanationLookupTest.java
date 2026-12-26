package icu.funkye.clever.llm;

import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmAsyncExplanationLookupTest {
    @Test
    void explanationRetryCannotAcknowledgeADuplicateAfterRollbackFails() throws Exception {
        String url = "jdbc:h2:mem:explanation-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var identity = stores.require(IdentityStore.class);
            identity.ensureBuiltInRoles();
            var team = identity.createTeam("team", "", null, List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "https://example.test", "openai", true, false, 0),
                    null);
            var writer = stores.require(LlmUsageStore.class);
            var owner = new LlmUsageStore.ExplanationOwner(team, "caller", "1".repeat(64), true);
            var id = UUID.randomUUID().toString();
            var entry =
                    new LlmUsageStore.RouteExplanation("chat", "failover", 200, "stream_opened", List.of(), List.of());
            writer.saveExplanation(id, owner, entry);

            var source = JdbcCompositeSnapshotStoreDomain.verify(stores).primary();
            var rollback = new SQLException("rollback acknowledgement lost", "08006");
            var unavailable = new JdbcLlmUsageStore(failingRollback(source, rollback));
            assertThatThrownBy(() -> unavailable.saveExplanation(id, owner, entry))
                    .isSameAs(rollback);
            assertThat(rollback.getSuppressed())
                    .singleElement()
                    .isInstanceOfSatisfying(SQLException.class, duplicate -> assertThat(duplicate.getSQLState())
                            .isEqualTo("23505"));

            // A fresh connection can acknowledge the identical entry, without altering its ownership.
            writer.saveExplanation(id, owner, entry);
            assertThat(writer.explanation(team, id, owner.identityKey(), null)).isEqualTo(entry);
            assertThat(writer.explanation(team, id, "2".repeat(64), null)).isNull();
        }
    }

    private static DataSource failingRollback(DataSource source, SQLException rollback) {
        var loader = LlmAsyncExplanationLookupTest.class.getClassLoader();
        return (DataSource) Proxy.newProxyInstance(loader, new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
            if (!method.getName().equals("getConnection")) return invoke(source, method, args);
            var connection = source.getConnection();
            return Proxy.newProxyInstance(
                    loader, new Class<?>[] {java.sql.Connection.class}, (wrapper, operation, values) -> {
                        Object result = invoke(connection, operation, values);
                        if (operation.getName().equals("rollback")) throw rollback;
                        return result;
                    });
        });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    @Test
    void servesLocalAndCrossReplicaOwnerWithoutRequestThreadJdbc() throws Exception {
        String url = "jdbc:h2:mem:explanation-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var identity = stores.require(IdentityStore.class);
            identity.ensureBuiltInRoles();
            var owner = identity.createUser("owner", null, null, "hash", false, List.of());
            String team = identity.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "https://example.test", "openai", true, false, 0),
                    null);
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var ownerKey = "1".repeat(64);
            String id = UUID.randomUUID().toString();
            var requestOwner = new LlmUsageStore.ExplanationOwner(team, "caller", ownerKey, true);
            var record = new LlmUsageStore.RouteExplanation(
                    "chat", "failover", 200, LlmUsageStore.GUARDED_STREAM_PENDING, List.of(), List.of());
            var source = JdbcCompositeSnapshotStoreDomain.verify(stores).primary();
            var down = new AtomicBoolean();
            var failedRead = new CountDownLatch(1);
            var beforeRead = new java.util.concurrent.ConcurrentLinkedQueue<Runnable>();
            var guarded = (DataSource) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getConnection")) {
                            String thread = Thread.currentThread().getName();
                            boolean reading = thread.equals("clever-llm-explanation-lookup");
                            if (!reading && !thread.equals("clever-llm-usage-writes"))
                                throw new AssertionError("Request thread used JDBC");
                            var hook = beforeRead.poll();
                            if (hook != null) hook.run();
                            if (down.get()) {
                                if (reading) failedRead.countDown();
                                throw new SQLException("database unavailable", "08006");
                            }
                        }
                        try {
                            return method.invoke(source, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            verifyGuardedStreamRefresh(durable, guarded, beforeRead, requestOwner, record);
            try (var local = new LlmAsyncExplanationLookup(new JdbcLlmUsageStore(guarded));
                    var remote = new LlmAsyncExplanationLookup(new JdbcLlmUsageStore(guarded))) {
                verifyDurableStreamAttempts(registry, durable, remote, requestOwner);
                local.remember(id, requestOwner, record);
                down.set(true);
                assertThat(local.lookup(team, id, ownerKey).explanation()).isEqualTo(record);
                assertThat(local.lookup(team, id, "2".repeat(64))).isNull();
                assertThat(remote.lookup(team, id, ownerKey)).isNull();
                local.finish(requestOwner, id, LlmUsageStore.GuardedStreamOutcome.BLOCKED);
                assertThat(local.lookup(team, id, ownerKey).explanation().reason())
                        .isEqualTo("guardrail_blocked");
                durable.saveExplanation(id, requestOwner, record);
                // A cache miss only schedules the read. Keep the outage active until JDBC observes it.
                assertThat(failedRead.await(5, TimeUnit.SECONDS)).isTrue();
                down.set(false);
                // The write queue has not persisted the local guarded-stream outcome yet.
                assertThat(local.lookup(team, id, ownerKey).explanation().reason())
                        .isEqualTo("guardrail_blocked");
                Thread.sleep(200);
                assertThat(local.lookup(team, id, ownerKey).explanation().reason())
                        .isEqualTo("guardrail_blocked");
                durable.finishGuardedStreamExplanation(team, id, LlmUsageStore.GuardedStreamOutcome.BLOCKED);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                LlmAsyncExplanationLookup.View found;
                do {
                    found = remote.lookup(team, id, ownerKey);
                    if (found != null
                            && "guardrail_blocked".equals(found.explanation().reason())) break;
                    Thread.sleep(25);
                } while (System.nanoTime() < deadline);
                assertThat(found).isNotNull();
                assertThat(found.explanation().reason()).isEqualTo("guardrail_blocked");
                assertThat(remote.lookup("different-team", id, ownerKey)).isNull();
                assertThat(remote.lookup(team, id, "2".repeat(64))).isNull();
                try (var c = source.getConnection();
                        var update = c.prepareStatement(
                                "UPDATE clever_llm_route_explanation SET recorded_ms=0 WHERE request_id=?")) {
                    update.setString(1, id);
                    assertThat(update.executeUpdate()).isOne();
                }
                // An already cached, durably observed record is evicted after database expiry.
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                Thread.sleep(1100);
                while (remote.lookup(team, id, ownerKey) != null && System.nanoTime() < deadline) Thread.sleep(25);
                assertThat(remote.lookup(team, id, ownerKey)).isNull();
                try (var expired = new LlmAsyncExplanationLookup(new JdbcLlmUsageStore(guarded))) {
                    assertThat(expired.lookup(team, id, ownerKey)).isNull();
                    Thread.sleep(200);
                    assertThat(expired.lookup(team, id, ownerKey)).isNull();
                }
                try (var queue = new LlmUsageWriteQueue(
                                icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled());
                        var prices = new LlmPriceSnapshot(durable);
                        var async = new LlmAsyncUsageStore(new JdbcLlmUsageStore(guarded), queue, prices)) {
                    String streamingId = UUID.randomUUID().toString();
                    var streaming = new LlmUsageStore.RouteExplanation(
                            "chat", "failover", 200, "stream_opened", List.of(), List.of());
                    async.saveExplanation(streamingId, requestOwner, streaming);
                    var response = LlmManagementApi.explainCaller(async, team, streamingId, ownerKey);
                    assertThat(new String(response.body(), java.nio.charset.StandardCharsets.UTF_8))
                            .contains("stream_opened");
                    var denied = LlmManagementApi.explainCaller(async, team, streamingId, "2".repeat(64));
                    assertThat(new String(denied.body(), java.nio.charset.StandardCharsets.UTF_8))
                            .contains("\"explanation\":null");
                }
            }
        }
    }

    // A pending read may finish after enforcement. Drain that single JDBC reader via a different
    // key so both the stale publication and the following dirty refresh have actually completed.
    private static void verifyGuardedStreamRefresh(
            JdbcLlmUsageStore writer,
            DataSource guarded,
            java.util.Queue<Runnable> beforeRead,
            LlmUsageStore.ExplanationOwner owner,
            LlmUsageStore.RouteExplanation pending)
            throws Exception {
        for (boolean saved : List.of(false, true)) {
            String id = UUID.randomUUID().toString();
            if (saved) writer.saveExplanation(id, owner, pending);
            try (var reader = new LlmAsyncExplanationLookup(new JdbcLlmUsageStore(guarded))) {
                reader.remember(id, owner, pending);
                beforeRead.add(() -> reader.finish(owner, id, LlmUsageStore.GuardedStreamOutcome.BLOCKED));
                assertThat(reader.lookup(owner.scope(), id, owner.identityKey()).explanation())
                        .isEqualTo(pending);
                awaitPriorRead(reader, beforeRead, owner);
                beforeRead.add(() -> {}); // The next owner read must run before its marker.
                // A load started before finish must not restore the old pending view.
                assertThat(reader.lookup(owner.scope(), id, owner.identityKey())
                                .explanation()
                                .reason())
                        .isEqualTo("guardrail_blocked");
                awaitPriorRead(reader, beforeRead, owner);
                // A subsequent refresh sees a missing or older durable record.
                assertThat(reader.lookup(owner.scope(), id, owner.identityKey())
                                .explanation()
                                .reason())
                        .isEqualTo("guardrail_blocked");
                assertThat(reader.owner(owner.scope(), id)).isEqualTo(owner);
            }
        }
    }

    private static void awaitPriorRead(
            LlmAsyncExplanationLookup reader,
            java.util.Queue<Runnable> beforeRead,
            LlmUsageStore.ExplanationOwner owner)
            throws Exception {
        var marker = new CountDownLatch(1);
        beforeRead.add(marker::countDown);
        assertThat(reader.lookup(owner.scope(), UUID.randomUUID().toString(), owner.identityKey()))
                .isNull();
        assertThat(marker.await(5, TimeUnit.SECONDS)).isTrue();
    }

    private static void verifyDurableStreamAttempts(
            LlmRegistry registry,
            JdbcLlmUsageStore writer,
            LlmAsyncExplanationLookup reader,
            LlmUsageStore.ExplanationOwner owner)
            throws Exception {
        String team = owner.scope();
        String id = UUID.randomUUID().toString();
        var model = new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0);
        registry.createModel(model);
        var key = new LlmUsageStore.Key(id, 1);
        assertThat(writer.begin(key, owner.identityKey(), model, true, System.currentTimeMillis()))
                .isTrue();
        assertThat(writer.finish(key, SUCCESS, new LlmUsageStore.Counts(3, 5, null, 8), 25, 10L))
                .isTrue();
        var record = new LlmUsageStore.RouteExplanation("chat", "failover", 200, "stream_opened", List.of(), List.of());
        writer.saveExplanation(id, owner, record);

        // Queue the denied lookup first. The single reader has processed it by the time the owner gets a view.
        String stranger = "2".repeat(64);
        assertThat(reader.lookup(team, id, stranger)).isNull();
        assertThat(reader.lookup(team, id, owner.identityKey())).isNull();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        LlmAsyncExplanationLookup.View view;
        while ((view = reader.lookup(team, id, owner.identityKey())) == null && System.nanoTime() < deadline)
            Thread.sleep(25);
        assertThat(view).isNotNull();
        assertThat(view.explanation()).isEqualTo(record);
        assertThat(view.attempts()).singleElement().satisfies(attempt -> {
            assertThat(attempt.streaming()).isTrue();
            assertThat(attempt.totalTokens()).isEqualTo(8L);
        });
        assertThat(reader.lookup(team, id, stranger)).isNull();
    }
}
