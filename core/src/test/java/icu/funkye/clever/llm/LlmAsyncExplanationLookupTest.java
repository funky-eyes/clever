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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class LlmAsyncExplanationLookupTest {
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
            var guarded = (DataSource) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getConnection")) {
                            if (!Thread.currentThread().getName().equals("clever-llm-explanation-lookup")
                                    && !Thread.currentThread().getName().equals("clever-llm-usage-writes"))
                                throw new AssertionError("Request thread used JDBC");
                            if (down.get()) throw new SQLException("database unavailable", "08006");
                        }
                        try {
                            return method.invoke(source, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            try (var local = new LlmAsyncExplanationLookup(new JdbcLlmUsageStore(guarded));
                    var remote = new LlmAsyncExplanationLookup(new JdbcLlmUsageStore(guarded))) {
                local.remember(id, requestOwner, record);
                down.set(true);
                assertThat(local.lookup(team, id, ownerKey).explanation()).isEqualTo(record);
                assertThat(local.lookup(team, id, "2".repeat(64))).isNull();
                assertThat(remote.lookup(team, id, ownerKey)).isNull();
                local.finish(requestOwner, id, LlmUsageStore.GuardedStreamOutcome.BLOCKED);
                assertThat(local.lookup(team, id, ownerKey).explanation().reason())
                        .isEqualTo("guardrail_blocked");
                durable.saveExplanation(id, requestOwner, record);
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
}
