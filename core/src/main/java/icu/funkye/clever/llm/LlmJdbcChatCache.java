package icu.funkye.clever.llm;

import javax.sql.DataSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bounded shared storage for eligible LLM Chat replies on PostgreSQL and MySQL. */
public final class LlmJdbcChatCache implements LlmSharedChatCache {
    private static final int SLOTS = 1024;
    private static final int MAX_CANDIDATES = 32;
    private static final String TABLE = "clever_llm_chat_cache";
    private static final String INSERT =
            "INSERT INTO " + TABLE + " (slot,digest,generation,expires_at,reply,partition_digest,embedding) VALUES ";

    record Match(LlmExactChatCache.Key key, String generation, double similarity) {}

    record Snapshot(byte[] value, String generation, long expiresAt) {}

    private final Semaphore cacheQueries = new Semaphore(4);
    private final DataSource db;
    private final String now;
    private final String replace;
    private final String promote;

    public LlmJdbcChatCache(DataSource db, boolean mysql) {
        this.db = db;
        this.now = mysql
                ? "FLOOR(CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) AS DECIMAL(20,3))*1000)"
                : "CAST(EXTRACT(EPOCH FROM clock_timestamp())*1000 AS BIGINT)";
        this.replace = INSERT + "(?,?,?," + now + "+?, ?,?,?)"
                + (mysql
                        ? """
                  ON DUPLICATE KEY UPDATE digest=VALUES(digest),generation=VALUES(generation),
                      expires_at=VALUES(expires_at),reply=VALUES(reply),
                      partition_digest=VALUES(partition_digest),embedding=VALUES(embedding)
                  """
                        : """
                  ON CONFLICT (slot) DO UPDATE SET digest=EXCLUDED.digest,generation=EXCLUDED.generation,
                      expires_at=EXCLUDED.expires_at,reply=EXCLUDED.reply,
                      partition_digest=EXCLUDED.partition_digest,embedding=EXCLUDED.embedding
                  """);
        this.promote = INSERT + "(?,?,?,?,?,NULL,NULL)"
                + (mysql
                        ? """
                  ON DUPLICATE KEY UPDATE
                      digest=IF(expires_at<=%1$s,VALUES(digest),digest),
                      generation=IF(expires_at<=%1$s,VALUES(generation),generation),
                      reply=IF(expires_at<=%1$s,VALUES(reply),reply),
                      partition_digest=IF(expires_at<=%1$s,NULL,partition_digest),
                      embedding=IF(expires_at<=%1$s,NULL,embedding),
                      expires_at=IF(expires_at<=%1$s,VALUES(expires_at),expires_at)
                  """
                                .formatted(now)
                        : """
                  ON CONFLICT (slot) DO UPDATE SET digest=EXCLUDED.digest,generation=EXCLUDED.generation,
                      expires_at=EXCLUDED.expires_at,reply=EXCLUDED.reply,
                      partition_digest=NULL,embedding=NULL
                  WHERE %s.expires_at<=%s
                  """
                                .formatted(TABLE, now));
    }

    Snapshot read(LlmExactChatCache.Key key, int maxBytes) {
        return withinCacheBudget(() -> read(key, null, maxBytes));
    }

    Snapshot read(Match match, int maxBytes) {
        return withinCacheBudget(() -> read(match.key(), match.generation(), maxBytes));
    }

    private Snapshot read(LlmExactChatCache.Key key, String generation, int maxBytes) {
        String sql = "SELECT reply,generation,expires_at FROM " + TABLE + " WHERE slot=? AND digest=?"
                + " AND expires_at>" + now + " AND OCTET_LENGTH(reply)<=?"
                + (generation == null ? "" : " AND generation=?");
        try (var c = db.getConnection();
                var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(1);
            s.setInt(1, slot(key));
            s.setString(2, key.digest());
            s.setInt(3, maxBytes);
            if (generation != null) s.setString(4, generation);
            try (var row = s.executeQuery()) {
                return row.next() ? new Snapshot(row.getBytes(1), row.getString(2), row.getLong(3)) : null;
            }
        } catch (SQLException unavailable) {
            return null;
        }
    }

    boolean put(LlmExactChatCache.Key key, byte[] reply, int ttlSeconds, LlmSemanticProbe.Result semantic) {
        return Boolean.TRUE.equals(withinCacheBudget(() -> write(key, reply, ttlSeconds, semantic)));
    }

    private boolean write(LlmExactChatCache.Key key, byte[] reply, int ttlSeconds, LlmSemanticProbe.Result semantic) {
        try (var c = db.getConnection();
                var s = c.prepareStatement(replace)) {
            s.setQueryTimeout(1);
            s.setInt(1, slot(key));
            s.setString(2, key.digest());
            s.setString(3, UUID.randomUUID().toString());
            s.setLong(4, ttlSeconds * 1000L);
            s.setBytes(5, reply);
            if (semantic == null) {
                s.setNull(6, Types.VARCHAR);
                s.setNull(7, Types.VARBINARY);
            } else {
                s.setString(6, partition(semantic.query(), semantic.vector().dimensions()));
                s.setBytes(7, semantic.vector().sharedBytes());
            }
            return s.executeUpdate() > 0;
        } catch (SQLException unavailable) {
            return false;
        }
    }

    Match find(LlmSemanticChatCache.Query query, LlmSemanticChatCache.Vector vector, double threshold) {
        return withinCacheBudget(() -> nearest(query, vector, threshold));
    }

    private Match nearest(LlmSemanticChatCache.Query query, LlmSemanticChatCache.Vector vector, double threshold) {
        String sql = "SELECT digest,generation,embedding FROM " + TABLE + " WHERE partition_digest=?"
                + " AND expires_at>" + now + " ORDER BY expires_at DESC,slot LIMIT " + MAX_CANDIDATES;
        try (var c = db.getConnection();
                var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(1);
            s.setString(1, partition(query, vector.dimensions()));
            try (var rows = s.executeQuery()) {
                Match best = null;
                double bestScore = threshold;
                while (rows.next()) {
                    double score = vector.sharedSimilarity(rows.getBytes(3));
                    if (score >= threshold && (best == null || score > bestScore)) {
                        best = new Match(new LlmExactChatCache.Key(rows.getString(1)), rows.getString(2), score);
                        bestScore = score;
                    }
                }
                return best;
            }
        } catch (SQLException unavailable) {
            return null;
        }
    }

    void promote(Match source, LlmExactChatCache.Key target, Snapshot served) {
        withinCacheBudget(() -> {
            promoteIfCurrent(source, target, served);
            return null;
        });
    }

    private void promoteIfCurrent(Match source, LlmExactChatCache.Key target, Snapshot served) {
        int targetSlot = slot(target);
        if (slot(source.key()) == targetSlot) return;
        // Lock the exact generation that was inspected. A replacement or expired source cannot be copied.
        try (Connection c = db.getConnection()) {
            c.setAutoCommit(false);
            try (var sourceRow = c.prepareStatement("SELECT generation FROM " + TABLE
                            + " WHERE slot=? AND digest=? AND generation=? AND expires_at>" + now + " FOR UPDATE");
                    var write = c.prepareStatement(promote)) {
                sourceRow.setQueryTimeout(1);
                write.setQueryTimeout(1);
                sourceRow.setInt(1, slot(source.key()));
                sourceRow.setString(2, source.key().digest());
                sourceRow.setString(3, served.generation());
                try (var row = sourceRow.executeQuery()) {
                    if (row.next()) {
                        write.setInt(1, targetSlot);
                        write.setString(2, target.digest());
                        write.setString(3, UUID.randomUUID().toString());
                        write.setLong(4, served.expiresAt());
                        write.setBytes(5, served.value());
                        write.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException unavailable) {
                c.rollback();
            }
        } catch (SQLException unavailable) {
            // Promotion is optional. The current response has already passed the serving guards.
        }
    }

    private <T> T withinCacheBudget(Callable<T> operation) {
        if (Thread.currentThread().isInterrupted() || !cacheQueries.tryAcquire()) return null;
        var task = new FutureTask<>(operation);
        Thread.startVirtualThread(() -> {
            try {
                task.run();
            } finally {
                // Keep the permit while the driver is still working after cancellation.
                cacheQueries.release();
            }
        });
        try {
            return task.get(250, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException unavailable) {
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            task.cancel(true);
        }
    }

    void purgeExpired() throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement("DELETE FROM " + TABLE + " WHERE expires_at<=" + now)) {
            s.setQueryTimeout(1);
            s.executeUpdate();
        }
    }

    private static int slot(LlmExactChatCache.Key key) {
        return Integer.parseInt(key.digest(), 0, 3, 16) % SLOTS;
    }

    private static String partition(LlmSemanticChatCache.Query query, int dimensions) {
        var n = query.namespace();
        var data = OpenAiChatJson.JSON
                .createArrayNode()
                .add(n.chatFingerprint().digest())
                .add(n.embeddingModelId())
                .add(n.embeddingModelVersion())
                .add(n.embeddingProviderId())
                .add(n.embeddingProviderVersion())
                .add(n.embeddingAdapter())
                .add(n.embeddingEndpoint())
                .add(n.embeddingProviderModel())
                .add(dimensions);
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256").digest(OpenAiChatJson.JSON.writeValueAsBytes(data)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
