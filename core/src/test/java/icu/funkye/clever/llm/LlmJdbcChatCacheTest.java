package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.UUID;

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
            assertThat(left.put(FIRST, "reply".getBytes(), 60, semantic)).isTrue();
            var exact = right.read(FIRST, 256);
            assertThat(exact.value()).isEqualTo("reply".getBytes());
            assertThat(right.read(FIRST, 2)).isNull();
            var match = right.find(query, vector, 0.99);
            assertThat(match.key()).isEqualTo(FIRST);
            var matched = right.read(match, 256);
            right.promote(match, SECOND, matched);
            assertThat(left.put(FIRST, "new".getBytes(), 60, null)).isTrue();
            assertThat(right.read(match, 256)).isNull();
            assertThat(right.find(query, vector, 0.99)).isNull();
            left.purgeExpired();
        }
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
        var match = new LlmJdbcChatCache.Match(FIRST, "generation");
        assertThat(postgres.read(match, 256)).isNull();
        postgres.promote(match, SECOND, new LlmJdbcChatCache.Snapshot("reply".getBytes(), "generation", 100));
    }

    private static HikariDataSource database() {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        return new HikariDataSource(config);
    }
}
