package icu.funkye.clever.llm;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmResourceSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmResourceSnapshotLoader.FileBinding;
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
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmLocalFileStoreTest {
    private static JdbcStorageBackend backend() throws Exception {
        String url = "jdbc:h2:mem:file-overlay-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        return new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher);
    }

    private static ApiTokenRecord authorizeFiles(JdbcStorageBackend backend) throws Exception {
        var stores = backend.stores();
        var identities = stores.require(IdentityStore.class);
        identities.ensureBuiltInRoles();
        var owner = identities.createUser("owner", null, null, "hash", false, List.of());
        String team = identities.createTeam("team", "", owner.id(), List.of()).id();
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
        return token;
    }

    private static LlmFileStore.Entry file(String id, String team, String upstream, String purpose, long created) {
        return new LlmFileStore.Entry(
                id,
                team,
                "files",
                "model",
                "provider",
                0,
                upstream,
                "input.jsonl",
                purpose,
                10,
                created,
                "processed",
                null);
    }

    @Test
    void paginationUsesOnlyVisibleFilesOfTheRequestedPurpose() throws Exception {
        try (var backend = backend();
                var queue = new LlmResourceWriteQueue(1, Duration.ofSeconds(5))) {
            var caller = authorizeFiles(backend);
            String team = caller.teams().iterator().next();
            var stores = backend.stores();
            var auth = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores).load();
            var a = file("a", team, "up-a", "batch", 10);
            var b = file("b", team, "up-b", "batch", 10);
            var c = file("c", team, "up-c", "fine-tune", 11);
            var snapshot = new JdbcLlmResourceSnapshotLoader.Snapshot(
                    Map.of(
                            "a", new FileBinding(a, null, false),
                            "b", new FileBinding(b, null, false),
                            "c", new FileBinding(c, null, false),
                            "deleted", new FileBinding(file("deleted", team, "up-d", "batch", 8), null, true),
                            "foreign", new FileBinding(file("foreign", "other", "up-e", "batch", 9), null, false),
                            "output", new FileBinding(file("output", team, "up-f", "batch", 12), "revoked-job", false)),
                    Map.of(),
                    Map.of(),
                    System.nanoTime());
            var local = new LlmLocalFileStore(stores.require(LlmFileStore.class), queue, () -> snapshot, () -> auth);
            String id = caller.jti();
            assertThat(local.list(team, id, "batch", null, true, 1)).isEqualTo(new LlmFileStore.Page(List.of(a), true));
            assertThat(local.list(team, id, "batch", "a", true, 1)).isEqualTo(new LlmFileStore.Page(List.of(b), false));
            assertThat(local.list(team, id, null, null, false, 10_000).data()).containsExactly(c, b, a);
            assertThat(local.list(team, id, null, "b", false, 1).data()).containsExactly(a);
            assertThat(local.list(team, "unknown-caller", null, null, true, 1).data())
                    .isEmpty();
            assertThat(local.findVisible(team, id, snapshot.files().keySet()))
                    .containsExactlyInAnyOrderEntriesOf(Map.of("a", a, "b", b, "c", c));
            for (String hidden : List.of("missing", "deleted", "foreign", "output")) {
                assertThat(local.originVisible(team, id, hidden)).isFalse();
                assertThatThrownBy(() -> local.list(team, id, null, hidden, true, 1))
                        .isInstanceOf(NoSuchElementException.class);
            }
            assertThatThrownBy(() -> local.list(team, id, "batch", "c", true, 1))
                    .isInstanceOf(NoSuchElementException.class);
            for (int limit : List.of(0, 10_001)) {
                assertThatThrownBy(() -> local.list(team, id, null, null, true, limit))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test
    void duplicateBindingsAndUnauthorizedDeletesLeaveTheOriginalFileIntact() throws Exception {
        try (var backend = backend();
                var queue = new LlmResourceWriteQueue(1, Duration.ofSeconds(5))) {
            var caller = authorizeFiles(backend);
            String team = caller.teams().iterator().next();
            var stores = backend.stores();
            var durable = stores.require(LlmFileStore.class);
            var original = file("first", team, "upstream", "batch", caller.issuedAt());
            durable.insert(original);
            var snapshot =
                    JdbcLlmResourceSnapshotLoader.forVerifiedStores(stores).load();
            var auth = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores).load();
            var local = new LlmLocalFileStore(durable, queue, () -> snapshot, () -> auth);
            assertThat(local.find("other", original.id())).isEmpty();
            assertThat(local.reserveDelete("other", original.id())).isNull();
            assertThat(local.reserveDelete(team, "missing")).isNull();
            for (var duplicate : List.of(
                    file(original.id(), team, "another", "batch", original.createdAt()),
                    file("second", team, original.upstreamId(), "batch", original.createdAt()))) {
                try (var ticket = local.reserve()) {
                    assertThat(ticket).isNotNull();
                    assertThat(local.reserveDelete(team, original.id())).isNull();
                    assertThatThrownBy(() -> local.insert(duplicate, ticket))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage("File binding already exists");
                }
            }
            try (var ticket = local.reserveDelete(team, original.id())) {
                assertThat(ticket).isNotNull();
            }
            assertThat(local.find(team, original.id())).contains(original);
            assertThat(durable.find(team, original.id())).contains(original);
            assertThat(local.find(team, "second")).isEmpty();
        }
    }

    @Test
    void pendingFilesStayPrivateAndDeletedFilesStayHiddenAcrossStaleSnapshots() throws Exception {
        try (var backend = backend()) {
            var stores = backend.stores();
            var token = authorizeFiles(backend);
            String team = token.teams().iterator().next();
            long now = token.issuedAt();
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
                var entry = file("file-id", team, "native-id", "batch", now);
                try (var ticket = local.reserve()) {
                    unavailableSnapshot.set(true);
                    local.insert(entry, ticket);
                    unavailableSnapshot.set(false);
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (failures.get() == 0 && System.nanoTime() < deadline) Thread.sleep(20);
                assertThat(failures.get()).isPositive();
                assertThat(local.find(team, entry.id())).isEmpty();
                assertThat(local.originVisible(team, token.jti(), entry.id())).isFalse();
                assertThat(local.reserveDelete(team, entry.id())).isNull();
                assertThat(local.list(team, token.jti(), null, null, true, 1).data())
                        .isEmpty();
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
                var duplicate = file("file-other", team, entry.upstreamId(), entry.purpose(), now);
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
                var orphan = file("file-orphan", "missing-team", "native-orphan", entry.purpose(), now);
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
                assertThat(local.reserveDelete(team, entry.id())).isNull();
                while (failures.get() == previousFailures && System.nanoTime() < deadline) Thread.sleep(20);
                assertThat(failures.get()).isGreaterThan(previousFailures);
                unavailable.set(false);
                while (durable.find(team, entry.id()).isPresent() && System.nanoTime() < deadline) Thread.sleep(20);
                assertThat(durable.find(team, entry.id())).isEmpty();
                var staleFiles = new HashMap<>(original.files());
                staleFiles.put(entry.id(), new FileBinding(entry, null, false));
                snapshot.set(new JdbcLlmResourceSnapshotLoader.Snapshot(
                        staleFiles, original.jobs(), original.events(), original.startedNanos()));
                assertThat(local.find(team, entry.id())).isEmpty();
                snapshot.set(loader.load());
                assertThat(local.find(team, entry.id())).isEmpty();
            }
        }
    }
}
