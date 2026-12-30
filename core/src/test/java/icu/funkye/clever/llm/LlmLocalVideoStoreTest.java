package icu.funkye.clever.llm;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmVideoSnapshotLoader;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmLocalVideoStoreTest {
    private static LlmJobStore.Entry video(String team, String upstream) {
        return new LlmJobStore.Entry(
                "video-id",
                "video",
                team,
                "caller",
                "video",
                "model",
                "provider",
                0,
                "cogvideox-3",
                upstream,
                Map.of(),
                1L,
                0,
                new LlmJobStore.Snapshot("{}", "queued", false, null, null, null, null));
    }

    @Test
    void failedSubmissionAndRemovedDurableBindingCannotPublishVideoProgress() throws Exception {
        String url = "jdbc:h2:mem:removed-video-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher);
                var queue = new LlmResourceWriteQueue(2, Duration.ofSeconds(5))) {
            var entry = video("team", "native-id");
            var videos = new AtomicReference<Map<String, LlmJobStore.Entry>>(Map.of());
            var local = new LlmLocalVideoStore(backend.stores().require(LlmJobStore.class), queue, videos::get, () -> {
                throw new AssertionError("A different resource kind must be rejected before authorization");
            });
            var released = local.reserve();
            released.close();
            assertThatThrownBy(() -> local.insert(entry, released))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Reservation");
            assertThat(local.findBound("team", "video", entry.id())).isEmpty();

            // The published generation still refers to a binding no longer present in JDBC.
            videos.set(Map.of(entry.id(), entry));
            assertThat(local.findBound("team", "batch", entry.id())).isEmpty();
            assertThat(local.find("team", "caller", "batch", entry.id())).isEmpty();
            assertThat(local.bindingConfirmed(video("foreign", "native-id"))).isFalse();
            assertThat(local.bindingConfirmed(video("team", "other"))).isFalse();
            try (var ticket = local.reserve()) {
                assertThatThrownBy(() -> local.insert(video("team", "other"), ticket))
                        .isInstanceOf(IllegalStateException.class);
            }
            var progress = new LlmJobStore.Snapshot("{}", "in_progress", false, null, null, null, null);
            assertThatThrownBy(() -> local.update(entry, progress, released))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Reservation");
            assertThat(local.findBound("team", "video", entry.id())).contains(entry);

            var drained = new CountDownLatch(1);
            try (var update = local.reserve();
                    var barrier = local.reserve()) {
                local.update(entry, progress, update);
                barrier.submit(drained::countDown);
            }
            assertThat(drained.await(5, TimeUnit.SECONDS)).isTrue();
            videos.set(Map.of());
            assertThat(local.findBound("team", "video", entry.id())).isEmpty();
            assertThat(local.bindingConfirmed(entry)).isFalse();
        }
    }

    @Test
    void videoBindingSurvivesOutageAndReplaysBeforeSnapshotReconciliation() throws Exception {
        String url = "jdbc:h2:mem:video-snapshot-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            var team = identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "http://127.0.0.1:1234/v1", "zhipuai", true, true, 0),
                    "secret");
            registry.createModel(new LlmRegistry.Model(
                    "model", team, "video", "provider", "cogvideox-3", true, 0, LlmRegistry.Capability.VIDEO));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model"));
            var authLoader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var auth = new AtomicReference<>(authLoader.load());
            var videoLoader = JdbcLlmVideoSnapshotLoader.forVerifiedStores(stores);
            var videos = new AtomicReference<>(videoLoader.load());
            var durable = stores.require(LlmJobStore.class);
            var unavailable = new AtomicBoolean(true);
            var unknownCommit = new AtomicBoolean(true);
            var failed = new CountDownLatch(1);
            var guarded = (LlmJobStore) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {LlmJobStore.class}, (proxy, method, args) -> {
                        if (!Thread.currentThread().getName().equals("clever-llm-resource-writes"))
                            throw new AssertionError("Request thread used the durable video store");
                        if (unavailable.get()) {
                            failed.countDown();
                            throw new SQLException("test database outage", "08006");
                        }
                        try {
                            Object result = method.invoke(durable, args);
                            if (method.getName().equals("insert") && unknownCommit.getAndSet(false))
                                throw new SQLException("test unknown commit outcome", "08006");
                            return result;
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            try (var queue = new LlmResourceWriteQueue(2, Duration.ofSeconds(5))) {
                var snapshotUnavailable = new AtomicBoolean();
                var local = new LlmLocalVideoStore(
                        guarded,
                        queue,
                        () -> {
                            if (snapshotUnavailable.get())
                                throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                            return videos.get();
                        },
                        auth::get);
                var start = new LlmJobStore.Snapshot("{}", "queued", false, null, null, null, null);
                var entry = new LlmJobStore.Entry(
                        "video-id",
                        "video",
                        team,
                        token.jti(),
                        "video",
                        "model",
                        "provider",
                        0,
                        "cogvideox-3",
                        "native-id",
                        Map.of(),
                        now,
                        0,
                        start);
                try (var ticket = local.reserve()) {
                    snapshotUnavailable.set(true);
                    local.insert(entry, ticket);
                    snapshotUnavailable.set(false);
                }
                assertThat(failed.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(local.bindingConfirmed(entry)).isFalse();
                assertThat(local.find(team, token.jti(), "video", entry.id())).contains(entry);
                assertThat(local.find(team, "foreign", "video", entry.id())).isEmpty();
                var finished = new LlmJobStore.Snapshot("{}", "completed", true, null, null, null, null);
                var foreign = video("foreign", "native-id");
                var rebound = video(team, "other");
                assertThat(local.bindingConfirmed(foreign)).isFalse();
                assertThat(local.bindingConfirmed(rebound)).isFalse();
                try (var ticket = local.reserve()) {
                    assertThatThrownBy(() -> local.insert(rebound, ticket)).isInstanceOf(IllegalStateException.class);
                    assertThatThrownBy(() -> local.update(foreign, finished, ticket))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("ownership");
                }
                var released = local.reserve();
                released.close();
                assertThatThrownBy(() -> local.update(entry, finished, released))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Reservation");
                assertThat(local.findBound(team, "video", entry.id())).contains(entry);
                try (var ticket = local.reserve()) {
                    assertThat(local.update(entry, finished, ticket).snapshot().terminal())
                            .isTrue();
                }
                assertThat(local.reserve()).isNull();
                unavailable.set(false);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline
                        && durable.findBound(team, "video", entry.id())
                                .map(value -> !value.snapshot().terminal())
                                .orElse(true)) Thread.sleep(25);
                assertThat(durable.findBound(team, "video", entry.id())
                                .orElseThrow()
                                .snapshot()
                                .terminal())
                        .isTrue();
                assertThat(unknownCommit).isFalse();
                // The committed overlay remains readable while the replica snapshot is still stale.
                while (!local.bindingConfirmed(entry) && System.nanoTime() < deadline) Thread.sleep(25);
                assertThat(local.bindingConfirmed(entry)).isTrue();
                assertThat(videos.get()).isEmpty();
                assertThat(local.findBound(team, "video", entry.id())
                                .orElseThrow()
                                .snapshot()
                                .terminal())
                        .isTrue();
                videos.set(videoLoader.load());
                assertThat(local.findBound(team, "video", entry.id())
                                .orElseThrow()
                                .snapshot()
                                .terminal())
                        .isTrue();
                assertThat(local.bindingConfirmed(entry)).isTrue();

                // A replica with only a published binding must also ignore a late non-terminal poll.
                var peer = new LlmLocalVideoStore(guarded, queue, videos::get, auth::get);
                var published =
                        peer.find(team, token.jti(), "video", entry.id()).orElseThrow();
                assertThat(published.revision()).isEqualTo(entry.revision() + 1);
                assertThat(published.snapshot()).isEqualTo(finished);
                try (var ticket = peer.reserve()) {
                    assertThat(ticket).isNotNull();
                    assertThat(peer.update(published, start, ticket)).isEqualTo(published);
                }
                assertThat(peer.findBound(team, "video", entry.id())).contains(published);
                assertThat(durable.findBound(team, "video", entry.id())).contains(published);
                var duplicate = new LlmJobStore.Entry(
                        "video-other",
                        "video",
                        team,
                        token.jti(),
                        "video",
                        "model",
                        "provider",
                        0,
                        "cogvideox-3",
                        "native-id",
                        Map.of(),
                        now,
                        0,
                        start);
                try (var ticket = local.reserve()) {
                    assertThatThrownBy(() -> local.insert(duplicate, ticket)).isInstanceOf(IllegalStateException.class);
                }
                // A second replica can have inserted the same provider ID after our snapshot.
                videos.set(Map.of());
                try (var ticket = local.reserve()) {
                    snapshotUnavailable.set(true);
                    local.insert(duplicate, ticket);
                    snapshotUnavailable.set(false);
                }
                long conflictDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < conflictDeadline
                        && local.findBound(team, "video", duplicate.id()).isPresent()) Thread.sleep(25);
                assertThat(local.findBound(team, "video", duplicate.id())).isEmpty();
                assertThat(local.bindingConfirmed(duplicate)).isFalse();
                var orphan = new LlmJobStore.Entry(
                        "video-orphan",
                        "video",
                        "missing-team",
                        token.jti(),
                        "video",
                        "model",
                        "provider",
                        0,
                        "cogvideox-3",
                        "native-orphan",
                        Map.of(),
                        now,
                        0,
                        start);
                try (var ticket = local.reserve()) {
                    local.insert(orphan, ticket);
                }
                while (System.nanoTime() < conflictDeadline
                        && local.findBound(orphan.teamId(), "video", orphan.id())
                                .isPresent()) Thread.sleep(25);
                assertThat(local.findBound(orphan.teamId(), "video", orphan.id()))
                        .isEmpty();
                stores.require(ApiTokenStore.class).revoke(token.jti(), owner.id(), false, now + 1);
                auth.set(authLoader.load());
                assertThat(local.find(team, token.jti(), "video", entry.id())).isEmpty();
            }
        }
    }

    @Test
    void platformCallerCanReadOnlyItsAuthorizedVideoAndRevocationTakesEffect() throws Exception {
        String url = "jdbc:h2:mem:platform-video-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("platform-owner", null, null, "hash", true, List.of());
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider",
                            LlmRegistry.PLATFORM,
                            "provider",
                            "http://127.0.0.1:1234/v1",
                            "zhipuai",
                            true,
                            true,
                            0),
                    "secret");
            registry.createModel(new LlmRegistry.Model(
                    "model",
                    LlmRegistry.PLATFORM,
                    "video",
                    "provider",
                    "cogvideox-3",
                    true,
                    0,
                    LlmRegistry.Capability.VIDEO));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "platform-caller",
                    owner.id(),
                    "caller",
                    Set.of("llm.invoke"),
                    Set.of(),
                    true,
                    now,
                    now + 3600,
                    null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("model"));
            var entry = new LlmJobStore.Entry(
                    "video-platform",
                    "video",
                    LlmRegistry.PLATFORM,
                    token.jti(),
                    "video",
                    "model",
                    "provider",
                    0,
                    "cogvideox-3",
                    "native-id",
                    Map.of(),
                    now,
                    0,
                    new LlmJobStore.Snapshot("{}", "queued", false, null, null, null, null));
            var authLoader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var auth = new AtomicReference<>(authLoader.load());
            try (var queue = new LlmResourceWriteQueue(1, Duration.ofSeconds(5))) {
                var local = new LlmLocalVideoStore(
                        stores.require(LlmJobStore.class), queue, () -> Map.of(entry.id(), entry), auth::get);
                assertThat(local.find(LlmRegistry.PLATFORM, token.jti(), "video", entry.id()))
                        .contains(entry);
                assertThat(local.find("other-team", token.jti(), "video", entry.id()))
                        .isEmpty();
                stores.require(ApiTokenStore.class).revoke(token.jti(), owner.id(), false, now + 1);
                auth.set(authLoader.load());
                assertThat(local.find(LlmRegistry.PLATFORM, token.jti(), "video", entry.id()))
                        .isEmpty();
            }
        }
    }
}
