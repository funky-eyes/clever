package icu.funkye.clever.llm;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmResourceSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmLocalJobStoreTest {
    @Test
    void stalePollAndRejectedWritesPreservePublishedJobAndCursors() throws Exception {
        var observed = job("first", "upstream", 1, "queued");
        var saved = job("first", "upstream", 2, "running");
        var snapshot = new JdbcLlmResourceSnapshotLoader.Snapshot(
                Map.of(), Map.of(saved.id(), saved), Map.of(saved.id(), Map.of("first-event", "native")), 1L);
        try (var queue = new LlmResourceWriteQueue(1, Duration.ofSeconds(5))) {
            // These operations must resolve from the published snapshot without ever reaching a durable writer.
            var local = new LlmLocalJobStore(null, null, queue, () -> snapshot, null);
            try (var ticket = local.reserve()) {
                assertThat(local.update(observed, observed.snapshot(), List.of(), ticket))
                        .isEqualTo(saved);
                var duplicate = job("second", saved.upstreamId(), 0, "queued");
                assertThatThrownBy(() -> local.insert(duplicate, List.of(), ticket))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Job binding already exists");
            }

            var expired = local.reserve();
            expired.close();
            var terminal = new LlmJobStore.Snapshot("{}", "cancelled", true, null, null, null, null);
            assertThatThrownBy(() -> local.update(saved, terminal, List.of(), expired))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Reservation already completed");
            assertThat(local.findBound(saved.teamId(), saved.kind(), saved.id()))
                    .contains(saved);
            assertThatThrownBy(() -> local.rememberEvents(
                            saved.teamId(), saved.id(), Map.of("new-event", "uncommitted"), expired))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Reservation already completed");
            assertThat(local.eventCursor(saved.teamId(), saved.id(), "new-event"))
                    .isEmpty();
            assertThat(local.eventCursor(saved.teamId(), saved.id(), "first-event"))
                    .contains("native");
        }
    }

    private static LlmJobStore.Entry job(String id, String upstream, long revision, String status) {
        return new LlmJobStore.Entry(
                id,
                "fine_tuning",
                "team",
                "caller",
                "job",
                "model",
                "provider",
                0,
                "native",
                upstream,
                Map.of("training_file", new LlmJobStore.Input("file", "native-file", "files", "file-model")),
                1,
                revision,
                new LlmJobStore.Snapshot("{}", status, false, null, null, null, null));
    }

    @Test
    void pendingOwnershipIsHiddenAndJobAndEventsRecoverWithoutRequestThreadJdbc() throws Exception {
        String url = "jdbc:h2:mem:job-overlay-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        exercise(LlmSnapshotCallerTest.config(url));
    }

    @Test
    void postgres() throws Exception {
        external("POSTGRES", "postgresql");
    }

    @Test
    void mysql() throws Exception {
        external("MYSQL", "mysql");
    }

    private static void external(String engine, String dialect) throws Exception {
        String prefix = "CLEVER_TEST_" + engine + "_";
        String url = System.getenv(prefix + "URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null && !url.isBlank());
        var base = LlmSnapshotCallerTest.config(url);
        var components = icu.funkye.clever.config.CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "databaseDialect" -> dialect;
                case "databaseUser" -> System.getenv(prefix + "USER");
                case "databasePassword" -> System.getenv(prefix + "PASSWORD");
                default -> components[i].getAccessor().invoke(base);
            };
        }
        exercise(icu.funkye.clever.config.CleverConfig.class
                .getDeclaredConstructor(types)
                .newInstance(values));
    }

    private static void exercise(icu.funkye.clever.config.CleverConfig config) throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(config, cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner-" + suffix, null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("team-" + suffix, "", owner.id(), List.of())
                    .id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider-" + suffix,
                            team,
                            "provider",
                            "http://127.0.0.1:1234/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "secret");
            registry.createModel(new LlmRegistry.Model(
                    "files-" + suffix,
                    team,
                    "files",
                    "provider-" + suffix,
                    "native",
                    true,
                    0,
                    LlmRegistry.Capability.FILES));
            registry.createModel(new LlmRegistry.Model(
                    "job-" + suffix,
                    team,
                    "job",
                    "provider-" + suffix,
                    "native",
                    true,
                    0,
                    LlmRegistry.Capability.FINE_TUNING));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller-" + suffix,
                    owner.id(),
                    "caller",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("files-" + suffix, "job-" + suffix));
            var durableFiles = stores.require(LlmFileStore.class);
            var input = new LlmFileStore.Entry(
                    "file-input-" + suffix,
                    team,
                    "files",
                    "files-" + suffix,
                    "provider-" + suffix,
                    0,
                    "native-input",
                    "input.jsonl",
                    "fine-tune",
                    10,
                    now,
                    "processed",
                    null);
            durableFiles.insert(input);
            var jobInput = new LlmJobStore.Input(input.id(), input.upstreamId(), input.alias(), input.modelId());
            var entry = new LlmJobStore.Entry(
                    "job-id-" + suffix,
                    "fine_tuning",
                    team,
                    token.jti(),
                    "job",
                    "job-" + suffix,
                    "provider-" + suffix,
                    0,
                    "native",
                    "native-job",
                    Map.of("training_file", jobInput),
                    now,
                    0,
                    new LlmJobStore.Snapshot("{}", "queued", false, null, null, null, null));
            var output = new LlmFileStore.Entry(
                    "file-output-" + suffix,
                    team,
                    "files",
                    "files-" + suffix,
                    "provider-" + suffix,
                    0,
                    "native-output",
                    "output.jsonl",
                    "fine-tune-results",
                    10,
                    now,
                    "processed",
                    null);
            var loader = JdbcLlmResourceSnapshotLoader.forVerifiedStores(stores);
            var resources = new AtomicReference<>(loader.load());
            var stale = resources.get();
            var authLoader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var auth = new AtomicReference<>(authLoader.load());
            var durable = stores.require(LlmJobStore.class);
            var summaries = new LinkedBlockingQueue<LlmUsageObjectEvents.Event>();
            var detach = ((JdbcLlmUsageStore) stores.require(LlmUsageStore.class))
                    .objectEvents()
                    .subscribeJobs(summaries::add);
            var unavailable = new AtomicBoolean(true);
            var unknownCommit = new AtomicBoolean(true);
            var failEventOnce = new AtomicBoolean();
            var updateDuringOutage = new CountDownLatch(1);
            var guarded = (LlmJobStore) Proxy.newProxyInstance(
                    LlmLocalJobStoreTest.class.getClassLoader(),
                    new Class<?>[] {LlmJobStore.class},
                    (proxy, method, args) -> {
                        if (!Thread.currentThread().getName().equals("clever-llm-resource-writes"))
                            throw new AssertionError("Request thread used JDBC");
                        if (unavailable.get()) {
                            if (method.getName().equals("update")) updateDuringOutage.countDown();
                            throw new SQLException("database outage", "08006");
                        }
                        if (method.getName().equals("rememberEvents") && failEventOnce.getAndSet(false))
                            throw new SQLException("transient event write failure", "08006");
                        try {
                            Object result = method.invoke(durable, args);
                            if (method.getName().equals("insert") && unknownCommit.getAndSet(false))
                                throw new SQLException("unknown outcome", "08006");
                            return result;
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            try (var queue = new LlmResourceWriteQueue(1, Duration.ofSeconds(5))) {
                var snapshotUnavailable = new AtomicBoolean();
                var local = new LlmLocalJobStore(
                        guarded,
                        durableFiles,
                        queue,
                        () -> {
                            if (snapshotUnavailable.get())
                                throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                            return resources.get();
                        },
                        auth::get);
                // A second replica has its own resource generation and cannot see the
                // first replica's queued/confirmed overlay until its snapshot refreshes.
                var peerResources = new AtomicReference<>(stale);
                var peer = new LlmLocalJobStore(guarded, durableFiles, queue, peerResources::get, auth::get);
                try (var ticket = local.reserve()) {
                    snapshotUnavailable.set(true);
                    local.insert(entry, List.of(), ticket);
                    snapshotUnavailable.set(false);
                }
                assertThat(local.findBound(team, entry.kind(), entry.id())).isEmpty();
                assertThat(local.find(team, token.jti(), entry.kind(), entry.id()))
                        .isEmpty();
                assertThat(local.reserve()).isNull();
                unavailable.set(false);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (local.find(team, token.jti(), entry.kind(), entry.id()).isEmpty()
                        && System.nanoTime() < deadline) Thread.sleep(25);
                assertThat(local.find(team, token.jti(), entry.kind(), entry.id()))
                        .contains(entry);
                assertThat(unknownCommit).isFalse();
                assertThat(peer.findBound(team, entry.kind(), entry.id())).isEmpty();
                assertThat(peer.find(team, token.jti(), entry.kind(), entry.id()))
                        .isEmpty();
                assertThat(peer.list(team, token.jti(), entry.kind(), null, 10).data())
                        .isEmpty();
                peerResources.set(loader.load());
                assertThat(peer.findBound(team, entry.kind(), entry.id())).contains(entry);
                assertThat(peer.find(team, token.jti(), entry.kind(), entry.id()))
                        .contains(entry);
                assertThat(peer.list(team, token.jti(), entry.kind(), null, 10).data())
                        .containsExactly(entry);
                assertThat(peer.list(team, token.jti(), "batch", null, 10).data())
                        .isEmpty();
                assertThatThrownBy(() -> peer.list("another-team", token.jti(), entry.kind(), entry.id(), 10))
                        .isInstanceOf(NoSuchElementException.class);
                assertThatThrownBy(() -> peer.list(team, token.jti(), entry.kind(), null, 101))
                        .isInstanceOf(IllegalArgumentException.class);
                try (var ticket = reserve(peer, deadline)) {
                    assertThatThrownBy(() -> peer.insert(entry, List.of(), ticket))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage("Job binding already exists");
                }
                assertThat(peer.find("another-team", token.jti(), entry.kind(), entry.id()))
                        .isEmpty();
                assertThat(local.find("another-team", token.jti(), entry.kind(), entry.id()))
                        .isEmpty();
                assertThat(local.find(team, token.jti(), "batch", entry.id())).isEmpty();
                assertThat(local.list(team, token.jti(), entry.kind(), null, 1).data())
                        .containsExactly(entry);
                assertThat(local.list(team, token.jti(), entry.kind(), entry.id(), 1)
                                .data())
                        .isEmpty();
                assertThatThrownBy(() -> local.list(team, token.jti(), entry.kind(), "unknown", 1))
                        .isInstanceOf(NoSuchElementException.class);
                assertThatThrownBy(() -> local.list(team, token.jti(), entry.kind(), null, 0))
                        .isInstanceOf(IllegalArgumentException.class);
                assertThat(local.eventCursor("another-team", entry.id(), "event-public"))
                        .isEmpty();
                try (var ticket = reserve(local, deadline)) {
                    assertThatThrownBy(() -> local.insert(entry, List.of(), ticket))
                            .isInstanceOf(IllegalStateException.class);
                }
                resources.set(loader.load());
                unavailable.set(true);
                var event = Map.of("event-public", "event-native");
                try (var ticket = reserve(local, deadline)) {
                    local.rememberEvents(team, entry.id(), event, ticket);
                }
                assertThat(local.eventCursor(team, entry.id(), "event-public")).contains("event-native");
                assertThat(local.reserve()).isNull();
                unavailable.set(false);
                try (var ticket = reserve(local, deadline)) {
                    assertThatThrownBy(() -> local.rememberEvents(
                                    team, entry.id(), Map.of("event-public", "other-native"), ticket))
                            .isInstanceOf(IllegalStateException.class);
                }
                try (var ticket = reserve(local, deadline)) {
                    unavailable.set(true);
                    var completed = new LlmJobStore.Snapshot("{}", "succeeded", true, null, null, 5L, "trained");
                    assertThat(local.update(entry, completed, List.of(output), ticket)
                                    .snapshot()
                                    .terminal())
                            .isTrue();
                }
                // Keep the outage active until the worker actually tries to persist the terminal update.
                assertThat(updateDuringOutage.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(local.reserve()).isNull();
                assertThat(local.knowsOutput(team, entry.id(), output.id(), output.upstreamId()))
                        .isFalse();
                // The local overlay may be terminal before the write succeeds. Only a committed row can publish.
                assertThat(summaries).isEmpty();
                unavailable.set(false);
                var saved = (LlmUsageObjectEvents.JobTerminal) summaries.poll(10, TimeUnit.SECONDS);
                assertThat(saved).isNotNull();
                assertThat(saved.kind()).isEqualTo("fine_tuning");
                assertThat(saved.status()).isEqualTo("succeeded");
                assertThat(saved.trained()).isEqualTo(5);
                while (System.nanoTime() < deadline
                        && durable.findBound(team, entry.kind(), entry.id())
                                .map(e -> !e.snapshot().terminal())
                                .orElse(true)) Thread.sleep(25);
                assertThat(durable.findBound(team, entry.kind(), entry.id())
                                .orElseThrow()
                                .snapshot()
                                .terminal())
                        .isTrue();
                assertThat(durable.eventCursor(team, entry.id(), "event-public"))
                        .contains("event-native");
                assertThat(durableFiles.find(team, output.id())).contains(output);
                // Before the resource snapshot catches up, only the confirmed local binding can identify this output.
                try (var ticket = reserve(local, deadline)) {
                    assertThat(local.knowsOutput(team, entry.id(), output.id(), output.upstreamId()))
                            .isTrue();
                    assertThat(local.knowsOutput(team, entry.id(), input.id(), output.upstreamId()))
                            .isFalse();
                    assertThat(local.knowsOutput(team, entry.id(), output.id(), "other-native"))
                            .isFalse();
                    assertThat(local.knowsOutput("another-team", entry.id(), output.id(), output.upstreamId()))
                            .isFalse();
                }
                // A transient write error with no durable conflict must retry in the background.
                failEventOnce.set(true);
                try (var ticket = reserve(local, deadline)) {
                    local.rememberEvents(
                            team,
                            entry.id(),
                            Map.of("event-public", "event-native", "event-retry", "native-retry"),
                            ticket);
                }
                long retryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (durable.eventCursor(team, entry.id(), "event-retry").isEmpty()
                        && System.nanoTime() < retryDeadline) Thread.sleep(25);
                assertThat(failEventOnce).isFalse();
                assertThat(durable.eventCursor(team, entry.id(), "event-retry")).contains("native-retry");
                resources.set(loader.load());
                assertThat(local.findBound(team, entry.kind(), entry.id())).isPresent();
                // An already-persisted cursor with different data must not stall later writes.
                try (var ticket = reserve(local, deadline)) {
                    local.rememberEvents(team, entry.id(), Map.of("event-public", "different-native"), ticket);
                }
                try (var ticket = reserve(local, deadline)) {
                    assertThat(ticket).isNotNull();
                }
                assertThat(local.eventCursor(team, entry.id(), "event-public")).contains("event-native");
                assertThat(local.knowsOutput(team, entry.id(), output.id(), output.upstreamId()))
                        .isTrue();
                assertThat(local.knowsOutput(team, entry.id(), output.id(), "different-native"))
                        .isFalse();
                assertThat(local.knowsOutput("another-team", entry.id(), output.id(), output.upstreamId()))
                        .isFalse();
                assertThat(local.knowsOutput(team, "another-job", output.id(), output.upstreamId()))
                        .isFalse();
                try (var ticket = reserve(local, deadline)) {
                    var newer = new LlmJobStore.Snapshot("{}", "cancelled", true, null, null, null, null);
                    assertThat(local.update(entry, newer, List.of(), ticket)
                                    .snapshot()
                                    .status())
                            .isEqualTo("succeeded");
                }
                // An output already owned by a different job must neither bind nor block later writes.
                var otherJob = new LlmJobStore.Entry(
                        "job-other-" + suffix,
                        entry.kind(),
                        team,
                        entry.callerId(),
                        entry.alias(),
                        entry.modelId(),
                        entry.providerId(),
                        entry.providerVersion(),
                        entry.providerModel(),
                        "native-other",
                        entry.inputs(),
                        now + 1,
                        0,
                        entry.snapshot());
                try (var ticket = reserve(local, deadline)) {
                    local.insert(otherJob, List.of(), ticket);
                }
                while (local.findBound(team, otherJob.kind(), otherJob.id()).isEmpty() && System.nanoTime() < deadline)
                    Thread.sleep(25);
                assertThat(local.findBound(team, otherJob.kind(), otherJob.id()))
                        .isPresent();
                var first = local.list(team, token.jti(), entry.kind(), null, 1);
                assertThat(first.data()).containsExactly(otherJob);
                assertThat(first.hasMore()).isTrue();
                var last = local.list(team, token.jti(), entry.kind(), otherJob.id(), 1);
                assertThat(last.data()).extracting(LlmJobStore.Entry::id).containsExactly(entry.id());
                assertThat(last.hasMore()).isFalse();
                try (var ticket = reserve(local, deadline)) {
                    var completed = new LlmJobStore.Snapshot("{}", "succeeded", true, null, null, null, null);
                    local.update(otherJob, completed, List.of(output), ticket);
                }
                try (var ticket = reserve(local, deadline)) {
                    assertThat(ticket).isNotNull();
                }
                assertThat(durable.findBound(team, otherJob.kind(), otherJob.id())
                                .orElseThrow()
                                .snapshot()
                                .terminal())
                        .isFalse();
                assertThat(durableFiles.find(team, output.id())).contains(output);
                // Deleting the job while an event write is queued must not wedge the FIFO.
                unavailable.set(true);
                try (var ticket = reserve(local, deadline)) {
                    local.rememberEvents(team, otherJob.id(), Map.of("removed-event", "native"), ticket);
                }
                try (var connection = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(stores)
                                .primary()
                                .getConnection();
                        var deletion = connection.prepareStatement("DELETE FROM clever_llm_job WHERE id=?")) {
                    deletion.setString(1, otherJob.id());
                    assertThat(deletion.executeUpdate()).isOne();
                }
                unavailable.set(false);
                try (var ticket = reserve(local, deadline)) {
                    assertThat(ticket).isNotNull();
                }
                assertThat(durable.eventCursor(team, otherJob.id(), "removed-event"))
                        .isEmpty();
                // The repeated terminal update and the second job's conflicting output add no event.
                assertThat(summaries).isEmpty();
                detach.run();
                // Another replica may have persisted the same native identifier after this snapshot.
                resources.set(stale);
                var duplicate = new LlmJobStore.Entry(
                        "job-duplicate-" + suffix,
                        entry.kind(),
                        team,
                        entry.callerId(),
                        entry.alias(),
                        entry.modelId(),
                        entry.providerId(),
                        entry.providerVersion(),
                        entry.providerModel(),
                        entry.upstreamId(),
                        entry.inputs(),
                        entry.createdAt(),
                        0,
                        entry.snapshot());
                try (var ticket = reserve(local, deadline)) {
                    snapshotUnavailable.set(true);
                    local.insert(duplicate, List.of(), ticket);
                    snapshotUnavailable.set(false);
                }
                try (var ticket = reserve(local, deadline)) {
                    assertThat(ticket).isNotNull();
                }
                assertThat(local.findBound(team, duplicate.kind(), duplicate.id()))
                        .isEmpty();
                assertThat(durable.findBound(team, duplicate.kind(), duplicate.id()))
                        .isEmpty();
                resources.set(loader.load());
                // A deleted owner scope causes an actual FK violation, not a retryable outage.
                var orphan = new LlmJobStore.Entry(
                        "job-orphan-" + suffix,
                        entry.kind(),
                        "missing-" + suffix,
                        entry.callerId(),
                        entry.alias(),
                        entry.modelId(),
                        entry.providerId(),
                        entry.providerVersion(),
                        entry.providerModel(),
                        "native-orphan-" + suffix,
                        entry.inputs(),
                        now,
                        0,
                        entry.snapshot());
                try (var ticket = reserve(local, deadline)) {
                    local.insert(orphan, List.of(), ticket);
                }
                try (var ticket = reserve(local, deadline)) {
                    assertThat(ticket).isNotNull();
                }
                assertThat(local.findBound(orphan.teamId(), orphan.kind(), orphan.id()))
                        .isEmpty();
                assertThat(durable.findBound(orphan.teamId(), orphan.kind(), orphan.id()))
                        .isEmpty();
                stores.require(ApiTokenStore.class).revoke(token.jti(), owner.id(), false, now + 1);
                auth.set(authLoader.load());
                assertThat(local.find(team, token.jti(), entry.kind(), entry.id()))
                        .isEmpty();
                assertThatThrownBy(() -> local.list(team, token.jti(), entry.kind(), entry.id(), 1))
                        .isInstanceOf(NoSuchElementException.class);
            }
        }
    }

    private static LlmResourceWriteQueue.Reservation reserve(LlmLocalJobStore local, long deadline) throws Exception {
        LlmResourceWriteQueue.Reservation ticket;
        while ((ticket = local.reserve()) == null && System.nanoTime() < deadline) Thread.sleep(25);
        assertThat(ticket).isNotNull();
        return ticket;
    }
}
