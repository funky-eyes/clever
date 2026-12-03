package icu.funkye.clever.llm;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmResourceSnapshotLoader;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class LlmLocalFileStoreTest {
    @Test
    void pendingFilesStayPrivateAndDeletedFilesStayHiddenAcrossStaleSnapshots() throws Exception {
        String url = "jdbc:h2:mem:file-overlay-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            String team =
                    identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "http://127.0.0.1:1234/v1", "openai", true, true, 0),
                    "secret");
            registry.createModel(new LlmRegistry.Model(
                    "model", team, "files", "provider", "native", true, 0, LlmRegistry.Capability.FILES));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model"));
            var auth = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores).load();
            var loader = JdbcLlmResourceSnapshotLoader.forVerifiedStores(stores);
            var snapshot = new AtomicReference<>(loader.load());
            var original = snapshot.get();
            var durable = stores.require(LlmFileStore.class);
            var unavailable = new AtomicBoolean(true);
            var unknownCommit = new AtomicBoolean(true);
            var failures = new AtomicInteger();
            var guarded = (LlmFileStore) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {LlmFileStore.class}, (proxy, method, args) -> {
                        if (!Thread.currentThread().getName().equals("clever-llm-resource-writes"))
                            throw new AssertionError("Request thread used the durable file store");
                        if (unavailable.get()) {
                            failures.incrementAndGet();
                            throw new SQLException("test database outage", "08006");
                        }
                        try {
                            Object result = method.invoke(durable, args);
                            if (method.getName().equals("insert") && unknownCommit.getAndSet(false))
                                throw new SQLException("unknown commit outcome", "08006");
                            return result;
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            try (var queue = new LlmResourceWriteQueue(1, Duration.ofSeconds(5))) {
                var unavailableSnapshot = new AtomicBoolean();
                var local = new LlmLocalFileStore(
                        guarded,
                        queue,
                        () -> {
                            if (unavailableSnapshot.get())
                                throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                            return snapshot.get();
                        },
                        () -> auth);
                var entry = new LlmFileStore.Entry(
                        "file-id",
                        team,
                        "files",
                        "model",
                        "provider",
                        0,
                        "native-id",
                        "input.jsonl",
                        "batch",
                        10,
                        now,
                        "processed",
                        null);
                try (var ticket = local.reserve()) {
                    unavailableSnapshot.set(true);
                    local.insert(entry, ticket);
                    unavailableSnapshot.set(false);
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (failures.get() == 0 && System.nanoTime() < deadline) Thread.sleep(20);
                assertThat(failures.get()).isPositive();
                assertThat(local.find(team, entry.id())).isEmpty();
                assertThat(local.findVisible(team, token.jti(), Set.of(entry.id())))
                        .isEmpty();
                assertThat(local.reserve()).isNull();
                unavailable.set(false);
                while (local.find(team, entry.id()).isEmpty() && System.nanoTime() < deadline) Thread.sleep(20);
                assertThat(local.findVisible(team, token.jti(), Set.of(entry.id())))
                        .containsEntry(entry.id(), entry);
                assertThat(unknownCommit).isFalse();
                snapshot.set(loader.load());
                assertThat(local.find(team, entry.id())).contains(entry);
                snapshot.set(original);
                var duplicate = new LlmFileStore.Entry(
                        "file-other",
                        team,
                        entry.alias(),
                        entry.modelId(),
                        entry.providerId(),
                        entry.providerVersion(),
                        entry.upstreamId(),
                        entry.filename(),
                        entry.purpose(),
                        entry.bytes(),
                        entry.createdAt(),
                        entry.status(),
                        entry.expiresAt());
                LlmResourceWriteQueue.Reservation collisionTicket;
                while ((collisionTicket = local.reserve()) == null && System.nanoTime() < deadline) Thread.sleep(20);
                assertThat(collisionTicket).isNotNull();
                try (var ticket = collisionTicket) {
                    unavailableSnapshot.set(true);
                    local.insert(duplicate, ticket);
                    unavailableSnapshot.set(false);
                }
                LlmResourceWriteQueue.Reservation afterCollision;
                while ((afterCollision = local.reserve()) == null && System.nanoTime() < deadline) Thread.sleep(20);
                assertThat(afterCollision).isNotNull();
                afterCollision.close();
                assertThat(local.find(team, duplicate.id())).isEmpty();
                snapshot.set(loader.load());
                var orphan = new LlmFileStore.Entry(
                        "file-orphan",
                        "missing-team",
                        entry.alias(),
                        entry.modelId(),
                        entry.providerId(),
                        entry.providerVersion(),
                        "native-orphan",
                        entry.filename(),
                        entry.purpose(),
                        entry.bytes(),
                        entry.createdAt(),
                        entry.status(),
                        entry.expiresAt());
                LlmResourceWriteQueue.Reservation orphanTicket;
                while ((orphanTicket = local.reserve()) == null && System.nanoTime() < deadline) Thread.sleep(20);
                assertThat(orphanTicket).isNotNull();
                try (var ticket = orphanTicket) {
                    local.insert(orphan, ticket);
                }
                LlmResourceWriteQueue.Reservation afterOrphan;
                while ((afterOrphan = local.reserve()) == null && System.nanoTime() < deadline) Thread.sleep(20);
                assertThat(afterOrphan).isNotNull();
                afterOrphan.close();
                assertThat(local.find(orphan.teamId(), orphan.id())).isEmpty();
                unavailable.set(true);
                int previousFailures = failures.get();
                LlmLocalFileStore.DeleteReservation deleteTicket;
                while ((deleteTicket = local.reserveDelete(team, entry.id())) == null && System.nanoTime() < deadline)
                    Thread.sleep(20);
                assertThat(deleteTicket).isNotNull();
                try (var ticket = deleteTicket) {
                    unavailableSnapshot.set(true);
                    assertThat(local.remove(ticket)).isTrue();
                    unavailableSnapshot.set(false);
                }
                assertThat(local.find(team, entry.id())).isEmpty();
                while (failures.get() == previousFailures && System.nanoTime() < deadline) Thread.sleep(20);
                assertThat(failures.get()).isGreaterThan(previousFailures);
                unavailable.set(false);
                while (durable.find(team, entry.id()).isPresent() && System.nanoTime() < deadline) Thread.sleep(20);
                assertThat(durable.find(team, entry.id())).isEmpty();
                var staleFiles = new HashMap<>(original.files());
                staleFiles.put(entry.id(), new JdbcLlmResourceSnapshotLoader.FileBinding(entry, null, false));
                snapshot.set(new JdbcLlmResourceSnapshotLoader.Snapshot(
                        staleFiles, original.jobs(), original.events(), original.startedNanos()));
                assertThat(local.find(team, entry.id())).isEmpty();
                snapshot.set(loader.load());
                assertThat(local.find(team, entry.id())).isEmpty();
            }
        }
    }
}
