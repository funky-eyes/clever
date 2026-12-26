package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class LlmJdbcChatCacheTest {
    private static final LlmExactChatCache.Key FIRST = new LlmExactChatCache.Key("111" + "a".repeat(61));
    private static final LlmExactChatCache.Key SECOND = new LlmExactChatCache.Key("222" + "b".repeat(61));

    @Test
    void sharesExactAndSemanticEntriesAndRejectsChangedGenerations() throws Exception {
        try (var db = database()) {
            try (var c = db.getConnection();
                    var s = c.createStatement()) {
                s.execute("CREATE TABLE clever_llm_chat_cache (slot INTEGER PRIMARY KEY, digest VARCHAR(64),"
                        + " generation VARCHAR(36), expires_at BIGINT, reply BLOB, partition_digest VARCHAR(64),"
                        + " embedding BLOB)");
            }
            var left = new LlmJdbcChatCache(db, true);
            var right = new LlmJdbcChatCache(db, true);
            var query = new LlmSemanticChatCache.Query(
                    new LlmSemanticChatCache.Namespace(
                            FIRST, "model", 1, "provider", 1, "openai", "https://example.test", "embed"),
                    "hello");
            var vector = LlmSemanticChatCache.vector(GatewayResponse.json(
                    200,
                    "{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":[1,0]}]}"));
            var semantic = new LlmSemanticProbe.Result(query, vector);
            long beforeWrite = System.currentTimeMillis();
            assertThat(left.put(FIRST, "reply".getBytes(), 604800, semantic)).isTrue();
            var exact = right.read(FIRST, 256);
            assertThat(exact.value()).isEqualTo("reply".getBytes());
            assertThat(exact.expiresAt())
                    .isBetween(beforeWrite + 604800000L - 1000, System.currentTimeMillis() + 604800000L + 1000);
            assertThat(right.read(FIRST, 2)).isNull();
            var match = right.find(query, vector, 0.99);
            assertThat(match.key()).isEqualTo(FIRST);
            assertThat(match.similarity()).isEqualTo(1.0);
            var matched = right.read(match, 256);
            right.promote(match, SECOND, matched);
            assertThat(left.put(FIRST, "new".getBytes(), 60, null)).isTrue();
            assertThat(right.read(match, 256)).isNull();
            assertThat(right.find(query, vector, 0.99)).isNull();

            // Compare separate reads at the strictest supported threshold.
            assertThat(left.put(
                            FIRST, "diagonal".getBytes(), 604800, new LlmSemanticProbe.Result(query, vector("[1,1]"))))
                    .isTrue();
            var diagonal = right.find(query, vector("[1,1]"), 1);
            assertThat(diagonal).isNotNull();
            assertThat(diagonal.key()).isEqualTo(FIRST);
            assertThat(diagonal.similarity()).isEqualTo(1.0);
            assertThat(right.read(diagonal, 256).value()).isEqualTo("diagonal".getBytes());
            var nearMiss = vector("[1,1.0001]");
            var near = right.find(query, nearMiss, 0.99);
            assertThat(near.key()).isEqualTo(FIRST);
            assertThat(near.similarity()).isLessThan(1.0);
            assertThat(right.find(query, nearMiss, 1)).isNull();
            left.purgeExpired();
        }
    }

    @Test
    void aDistinctSharedVectorWhoseDotProductRoundsToOneIsNotAnExactMatch() throws Exception {
        try (var db = database()) {
            try (var c = db.getConnection();
                    var s = c.createStatement()) {
                s.execute("CREATE TABLE clever_llm_chat_cache (slot INTEGER PRIMARY KEY, digest VARCHAR(64),"
                        + " generation VARCHAR(36), expires_at BIGINT, reply BLOB, partition_digest VARCHAR(64),"
                        + " embedding BLOB)");
            }
            var writer = new LlmJdbcChatCache(db, true);
            var reader = new LlmJdbcChatCache(db, true);
            var query = new LlmSemanticChatCache.Query(
                    new LlmSemanticChatCache.Namespace(
                            FIRST, "model", 1, "provider", 1, "openai", "https://example.test", "embed"),
                    "hello");
            var stored = new LlmSemanticProbe.Result(query, vector("[1,0]"));
            assertThat(writer.put(FIRST, "unit".getBytes(), 60, stored)).isTrue();
            var distinct = vector("[1,1e-9]");
            assertThat(reader.find(query, distinct, 1)).isNull();
            var near = reader.find(query, distinct, 0.99);
            assertThat(near).isNotNull();
            assertThat(near.key()).isEqualTo(FIRST);
            assertThat(near.similarity()).isLessThan(1.0);
            assertThat(reader.read(near, 256).value()).isEqualTo("unit".getBytes());
            assertThat(reader.find(query, vector("[2,0]"), 1).key()).isEqualTo(FIRST);
            assertThat(reader.find(query, vector("[1,-0.0]"), 1).key()).isEqualTo(FIRST);
        }
    }

    @Test
    void corruptOrEvictedSharedVectorCannotHideTheNextQualifiedReply() throws Exception {
        try (var db = database()) {
            try (var c = db.getConnection();
                    var s = c.createStatement()) {
                s.execute("CREATE TABLE clever_llm_chat_cache (slot INTEGER PRIMARY KEY, digest VARCHAR(64),"
                        + " generation VARCHAR(36), expires_at BIGINT, reply BLOB, partition_digest VARCHAR(64),"
                        + " embedding BLOB)");
            }
            var writer = new LlmJdbcChatCache(db, true);
            var reader = new LlmJdbcChatCache(db, true);
            var query = new LlmSemanticChatCache.Query(
                    new LlmSemanticChatCache.Namespace(
                            FIRST, "model", 1, "provider", 1, "openai", "https://example.test", "embed"),
                    "hello");
            var best = vector("[1,0]");
            var near = vector("[1,0.05]");
            // The longer-lived, less similar row sorts first in the shared candidate scan.
            assertThat(writer.put(SECOND, "near".getBytes(), 300, new LlmSemanticProbe.Result(query, near)))
                    .isTrue();
            assertThat(writer.put(FIRST, "best".getBytes(), 60, new LlmSemanticProbe.Result(query, best)))
                    .isTrue();
            var original = reader.find(query, best, 0.98);
            assertThat(original.key()).isEqualTo(FIRST);
            assertThat(reader.read(original, 256).value()).isEqualTo("best".getBytes());

            try (var c = db.getConnection();
                    var damage = c.prepareStatement("UPDATE clever_llm_chat_cache SET embedding=? WHERE digest=?")) {
                damage.setString(2, FIRST.digest());
                byte[] nonFinite = java.nio.ByteBuffer.allocate(8)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .putFloat(Float.NaN)
                        .array();
                for (byte[] malformed : new byte[][] {null, new byte[1], new byte[8], nonFinite}) {
                    damage.setBytes(1, malformed);
                    assertThat(damage.executeUpdate()).isOne();
                    var fallback = reader.find(query, best, 0.98);
                    assertThat(fallback.key()).isEqualTo(SECOND);
                    assertThat(reader.read(fallback, 256).value()).isEqualTo("near".getBytes());
                    assertThat(reader.find(query, best, 1)).isNull();
                }
            }

            // Restore a valid vector, then evict it by replacing the slot from the other gateway.
            assertThat(writer.put(FIRST, "new".getBytes(), 60, new LlmSemanticProbe.Result(query, best)))
                    .isTrue();
            var restored = reader.find(query, best, 1);
            assertThat(restored.key()).isEqualTo(FIRST);
            assertThat(reader.read(original, 256)).isNull();
            var collision = new LlmExactChatCache.Key("111" + "c".repeat(61));
            assertThat(writer.put(collision, "other".getBytes(), 60, null)).isTrue();
            assertThat(reader.read(restored, 256)).isNull();
            assertThat(reader.read(FIRST, 256)).isNull();
            assertThat(reader.read(collision, 256).value()).isEqualTo("other".getBytes());
            assertThat(reader.find(query, best, 0.98).key()).isEqualTo(SECOND);
        }
    }

    private static LlmSemanticChatCache.Vector vector(String coordinates) {
        return LlmSemanticChatCache.vector(GatewayResponse.json(
                200,
                """
                {"object":"list","data":[{"object":"embedding","index":0,"embedding":%s}]}
                """
                        .formatted(coordinates)));
    }

    @Test
    void storageFailureIsAMiss() throws Exception {
        var db = database();
        db.close();
        var cache = new LlmJdbcChatCache(db, true);
        assertThat(cache.read(FIRST, 256)).isNull();
        assertThat(cache.put(FIRST, "reply".getBytes(), 60, null)).isFalse();
        assertThat(org.assertj.core.api.Assertions.catchThrowable(cache::purgeExpired))
                .isInstanceOf(SQLException.class);
        var postgres = new LlmJdbcChatCache(db, false);
        var query = new LlmSemanticChatCache.Query(
                new LlmSemanticChatCache.Namespace(
                        FIRST, "model", 1, "provider", 1, "openai", "https://example.test", "embed"),
                "hello");
        var vector = LlmSemanticChatCache.vector(GatewayResponse.json(
                200, "{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":[1,0]}]}"));
        assertThat(postgres.read(FIRST, 256)).isNull();
        assertThat(postgres.put(FIRST, "reply".getBytes(), 60, new LlmSemanticProbe.Result(query, vector)))
                .isFalse();
        assertThat(postgres.find(query, vector, 0.99)).isNull();
        var match = new LlmJdbcChatCache.Match(FIRST, "generation", 1);
        assertThat(postgres.read(match, 256)).isNull();
        postgres.promote(match, SECOND, new LlmJdbcChatCache.Snapshot("reply".getBytes(), "generation", 100));
    }

    @Test
    void expiredRowsAreNeverServedAndPurgingKeepsLiveEntries() throws Exception {
        try (var db = database()) {
            try (var c = db.getConnection();
                    var s = c.createStatement()) {
                s.execute("CREATE TABLE clever_llm_chat_cache (slot INTEGER PRIMARY KEY, digest VARCHAR(64),"
                        + " generation VARCHAR(36), expires_at BIGINT, reply BLOB, partition_digest VARCHAR(64),"
                        + " embedding BLOB)");
            }
            var cache = new LlmJdbcChatCache(db, true);
            assertThat(cache.put(FIRST, "old".getBytes(), 60, null)).isTrue();
            assertThat(cache.put(SECOND, "live".getBytes(), 60, null)).isTrue();
            try (var c = db.getConnection();
                    var s = c.prepareStatement("UPDATE clever_llm_chat_cache SET expires_at=0 WHERE digest=?")) {
                s.setString(1, FIRST.digest());
                assertThat(s.executeUpdate()).isEqualTo(1);
            }
            assertThat(cache.read(FIRST, 256)).isNull();
            cache.purgeExpired();
            assertThat(cache.read(SECOND, 256).value()).isEqualTo("live".getBytes());
            try (var c = db.getConnection();
                    var s = c.createStatement();
                    var rows = s.executeQuery("SELECT COUNT(*) FROM clever_llm_chat_cache")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(1);
            }
        }
    }

    @Test
    void stalledDriverIsBoundedAndPermitsRemainHeldUntilDriverActuallyReturns() throws Exception {
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(4);
        var attempts = new AtomicInteger();
        DataSource stalled = (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("getConnection")) throw new UnsupportedOperationException();
                    attempts.incrementAndGet();
                    try {
                        for (; ; ) {
                            try {
                                release.await();
                                break;
                            } catch (InterruptedException ignored) {
                                // Simulate a JDBC driver that cannot cancel its pending connection request.
                            }
                        }
                        throw new SQLException("connection unavailable");
                    } finally {
                        finished.countDown();
                    }
                });
        var cache = new LlmJdbcChatCache(stalled, true);
        try {
            for (int i = 0; i < 4; i++) assertThat(cache.read(FIRST, 256)).isNull();
            assertThat(attempts).hasValue(4);
            assertThat(cache.read(FIRST, 256)).isNull();
            assertThat(attempts).hasValue(4);
        } finally {
            release.countDown();
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void interruptedCacheReadReturnsMissAndPreservesInterrupt() throws Exception {
        var entered = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var waiting = new AtomicReference<Thread>();
        DataSource stalled = (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("getConnection")) throw new UnsupportedOperationException();
                    entered.countDown();
                    // The driver thread interrupts the reader, which is inside the bounded cache wait,
                    // instead of racing the main test thread against the 250 ms deadline.
                    waiting.get().interrupt();
                    try {
                        for (; ; ) {
                            try {
                                released.await();
                                break;
                            } catch (InterruptedException ignored) {
                                // The mock driver deliberately ignores cancellation.
                            }
                        }
                        throw new SQLException("connection unavailable");
                    } finally {
                        finished.countDown();
                    }
                });
        var cache = new LlmJdbcChatCache(stalled, false);
        var result = new AtomicReference<LlmJdbcChatCache.Snapshot>();
        var interrupted = new AtomicBoolean();
        var reader = Thread.startVirtualThread(() -> {
            waiting.set(Thread.currentThread());
            result.set(cache.read(FIRST, 256));
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            reader.join(5_000);
            assertThat(reader.isAlive()).isFalse();
            assertThat(result.get()).isNull();
            assertThat(interrupted).isTrue();
        } finally {
            released.countDown();
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void extendedSharedReplyCannotEscapeIntoSemanticOrDefaultReplay() throws Exception {
        try (var db = database()) {
            try (var c = db.getConnection();
                    var s = c.createStatement()) {
                s.execute("CREATE TABLE clever_llm_chat_cache (slot INTEGER PRIMARY KEY, digest VARCHAR(64),"
                        + " generation VARCHAR(36), expires_at BIGINT, reply BLOB, partition_digest VARCHAR(64),"
                        + " embedding BLOB)");
            }
            var writer = new LlmJdbcChatCache(db, true);
            var reader = new LlmJdbcChatCache(db, true);
            var key = new LlmExactChatCache.Key(FIRST.digest(), false, true);
            var query = new LlmSemanticChatCache.Query(
                    new LlmSemanticChatCache.Namespace(
                            FIRST, "model", 1, "provider", 1, "openai", "https://example.test", "embed"),
                    "hello");
            var vector = vector("[1,0]");
            var semantic = new LlmSemanticProbe.Result(query, vector);
            var shared = LlmRegistry.CacheBackend.SHARED;
            var input = new LlmExactChatCache(writer, true);
            var output = new LlmExactChatCache(reader, true);
            var body =
                    """
                    {"object":"chat.completion","model":"alias","choices":[{"index":0,"finish_reason":"stop",
                    "message":{"role":"assistant","content":null,"refusal":"declined"}}]}
                    """;
            var response =
                    GatewayResponse.json(200, body.replace("{\"object\"", "{\"id\":\"r\",\"created\":7,\"object\""));
            assertThat(writer.put(key, body.getBytes(java.nio.charset.StandardCharsets.UTF_8), 60, semantic))
                    .isTrue();
            var stale = reader.find(query, vector, 1);
            assertThat(stale).isNotNull();
            assertThat(output.readShared(stale)).isNull();
            assertThat(input.put(key, response, 60, shared, semantic)).isTrue();
            assertThat(reader.find(query, vector, 1)).isNull();
            assertThat(output.get(key, shared)).isNotNull();
            assertThat(output.get(FIRST, shared)).isNull();
            assertThat(output.get(new LlmExactChatCache.Key(FIRST.digest(), true), shared))
                    .isNull();
            var invalid = body.replace("null", "\"ambiguous\"");
            assertThat(writer.put(key, invalid.getBytes(java.nio.charset.StandardCharsets.UTF_8), 60, null))
                    .isTrue();
            assertThat(output.get(key, shared)).isNull();
        }
    }

    @Test
    void corruptSharedReplayIsAMissButValidCompletionIsServed() throws Exception {
        try (var db = database()) {
            try (var c = db.getConnection();
                    var s = c.createStatement()) {
                s.execute("CREATE TABLE clever_llm_chat_cache (slot INTEGER PRIMARY KEY, digest VARCHAR(64),"
                        + " generation VARCHAR(36), expires_at BIGINT, reply BLOB, partition_digest VARCHAR(64),"
                        + " embedding BLOB)");
            }
            var jdbc = new LlmJdbcChatCache(db, true);
            var key = new LlmExactChatCache.Key(FIRST.digest(), true);
            var cache = new LlmExactChatCache(jdbc);
            // Otherwise valid text completion without the public id/created fields the replay layer supplies.
            var completion = "{\"object\":\"chat.completion\",\"model\":\"model-alias\",\"choices\":[{\"index\":0,"
                    + "\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"hello\"}}]}";

            assertThat(jdbc.put(key, completion.replace("hello", "[]").getBytes(), 60, null))
                    .isTrue();
            assertThat(cache.get(key, LlmRegistry.CacheBackend.SHARED)).isNull();

            assertThat(jdbc.put(key, completion.replace("hello", "{} {}").getBytes(), 60, null))
                    .isTrue();
            assertThat(cache.get(key, LlmRegistry.CacheBackend.SHARED)).isNull();

            // Both outer rows are valid UTF-8. Check unpaired escapes inside keys and values on replay.
            for (String inner : java.util.List.of("{\"nested\":[{\"\\uDC00\":0}]}", "{\"nested\":[\"\\uD800\"]}")) {
                var malformed = completion.replace("\"hello\"", OpenAiChatJson.JSON.writeValueAsString(inner));
                assertThat(jdbc.put(key, malformed.getBytes(java.nio.charset.StandardCharsets.UTF_8), 60, null))
                        .isTrue();
                assertThat(cache.get(key, LlmRegistry.CacheBackend.SHARED)).isNull();
            }

            // A plain (non JSON-object) shared row whose assistant content carries a raw JSON escape
            // decoding to an isolated surrogate half must not be replayed, even though the outer bytes
            // are valid UTF-8. A well-formed escaped pair remains served.
            for (String escape : java.util.List.of("\\uD800", "\\uDC00")) {
                var lone = completion.replace("\"hello\"", "\"" + escape + "\"");
                assertThat(jdbc.put(FIRST, lone.getBytes(java.nio.charset.StandardCharsets.UTF_8), 60, null))
                        .isTrue();
                // The semantic-match replay gate must decline the same corrupt row at its current generation.
                var loneSnapshot = jdbc.read(FIRST, 4096);
                assertThat(loneSnapshot).isNotNull();
                assertThat(cache.readShared(new LlmJdbcChatCache.Match(FIRST, loneSnapshot.generation(), 1.0)))
                        .as("readShared lone <%s>", escape)
                        .isNull();
                assertThat(cache.get(FIRST, LlmRegistry.CacheBackend.SHARED))
                        .as("lone <%s>", escape)
                        .isNull();
            }
            var paired = completion.replace("\"hello\"", "\"\\uD83D\\uDE03\"");
            assertThat(jdbc.put(FIRST, paired.getBytes(java.nio.charset.StandardCharsets.UTF_8), 60, null))
                    .isTrue();
            var pairedSnapshot = jdbc.read(FIRST, 4096);
            assertThat(pairedSnapshot).isNotNull();
            assertThat(cache.readShared(new LlmJdbcChatCache.Match(FIRST, pairedSnapshot.generation(), 1.0)))
                    .isNotNull();
            assertThat(cache.get(FIRST, LlmRegistry.CacheBackend.SHARED)).isNotNull();

            assertThat(jdbc.put(key, completion.replace("hello", "{}").getBytes(), 60, null))
                    .isTrue();
            assertThat(cache.get(key, LlmRegistry.CacheBackend.SHARED)).isNotNull();

            // An escaped lone surrogate in the model alias is corrupt even though the row is valid UTF-8.
            // Both the exact and the semantic-match replay gates must decline it.
            for (String alias : java.util.List.of("bad\\uD800alias", "bad\\uDC00alias")) {
                var aliasRow = completion.replace("model-alias", alias);
                assertThat(jdbc.put(FIRST, aliasRow.getBytes(java.nio.charset.StandardCharsets.UTF_8), 60, null))
                        .as("put <%s>", alias)
                        .isTrue();
                var aliasSnapshot = jdbc.read(FIRST, 4096);
                assertThat(aliasSnapshot).isNotNull();
                assertThat(cache.readShared(new LlmJdbcChatCache.Match(FIRST, aliasSnapshot.generation(), 1.0)))
                        .as("readShared <%s>", alias)
                        .isNull();
                assertThat(cache.get(FIRST, LlmRegistry.CacheBackend.SHARED))
                        .as("get <%s>", alias)
                        .isNull();
            }
            // A valid supplementary alias stays replayable.
            var supplementary = completion.replace("model-alias", "model-\\uD83D\\uDE03-alias");
            assertThat(jdbc.put(FIRST, supplementary.getBytes(java.nio.charset.StandardCharsets.UTF_8), 60, null))
                    .isTrue();
            var supplementarySnapshot = jdbc.read(FIRST, 4096);
            assertThat(supplementarySnapshot).isNotNull();
            assertThat(cache.readShared(new LlmJdbcChatCache.Match(FIRST, supplementarySnapshot.generation(), 1.0)))
                    .isNotNull();
            var hit = cache.get(FIRST, LlmRegistry.CacheBackend.SHARED);
            assertThat(hit).isNotNull();
            assertThat(OpenAiChatJson.object(hit.body()).path("model").textValue())
                    .isEqualTo("model-😃-alias");
        }
    }

    @Test
    void sharedRowWithInconsistentUsageTotalIsNeverReplayedWhileConsistentRowIsServed() throws Exception {
        try (var db = database()) {
            try (var c = db.getConnection();
                    var s = c.createStatement()) {
                s.execute("CREATE TABLE clever_llm_chat_cache (slot INTEGER PRIMARY KEY, digest VARCHAR(64),"
                        + " generation VARCHAR(36), expires_at BIGINT, reply BLOB, partition_digest VARCHAR(64),"
                        + " embedding BLOB)");
            }
            var jdbc = new LlmJdbcChatCache(db, true);
            var key = new LlmExactChatCache.Key(FIRST.digest());
            var cache = new LlmExactChatCache(jdbc);
            var completion = "{\"object\":\"chat.completion\",\"model\":\"model-alias\",\"choices\":[{\"index\":0,"
                    + "\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"hello\"}}],"
                    + "\"usage\":{\"prompt_tokens\":13,\"completion_tokens\":4,\"total_tokens\":%d}}";

            // A pre-existing shared row whose aggregate total is below prompt + completion must not be replayed.
            assertThat(jdbc.put(
                            key, completion.formatted(16).getBytes(java.nio.charset.StandardCharsets.UTF_8), 60, null))
                    .isTrue();
            assertThat(cache.get(key, LlmRegistry.CacheBackend.SHARED)).isNull();

            // Valid control: an internally consistent aggregate total is served.
            assertThat(jdbc.put(
                            key, completion.formatted(17).getBytes(java.nio.charset.StandardCharsets.UTF_8), 60, null))
                    .isTrue();
            assertThat(cache.get(key, LlmRegistry.CacheBackend.SHARED)).isNotNull();
        }
    }

    private static HikariDataSource database() {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        return new HikariDataSource(config);
    }
}
