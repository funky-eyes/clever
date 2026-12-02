package icu.funkye.clever.llm;

import redis.clients.jedis.RedisClient;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.search.IndexDefinition;
import redis.clients.jedis.search.IndexOptions;
import redis.clients.jedis.search.Query;
import redis.clients.jedis.search.Schema;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/** One bounded query-engine index for a deployment. Indexed documents point to exact replies. */
final class LlmRedisSemanticCache {
    private static final long RETRY_NANOS = Duration.ofSeconds(30).toNanos();
    private static final int PARTITIONS = 32;
    private static final int SLOTS_PER_PARTITION = 32;
    private static final String SCOPE = "scope_fp";
    private static final String EMBEDDING = "embedding";
    private static final String EXACT = "exact_digest";
    private static final String DISTANCE = "dist";
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private final RedisClient redis;
    private final LlmRedisReplyStore exact;
    private final String index;
    private final String prefix;
    private final AtomicLong nextProbe = new AtomicLong(System.nanoTime());
    private volatile boolean ready;

    LlmRedisSemanticCache(LlmRedisReplyStore exact) {
        this.exact = exact;
        this.redis = exact.client();
        this.index = "clever:llm-vector:v1:" + exact.namespace();
        this.prefix = index + ":slot:";
    }

    boolean available() {
        if (ready) return true;
        long now = System.nanoTime();
        long previous = nextProbe.get();
        if (now - previous < 0 || !nextProbe.compareAndSet(previous, now + RETRY_NANOS)) return false;
        try {
            redis.ftInfo(index);
            ready = true;
        } catch (JedisDataException failure) {
            String reason = failure.getMessage();
            if (reason == null) return false;
            String error = reason.toLowerCase(java.util.Locale.ROOT);
            if (!error.contains("unknown index") && !error.contains("index not found")) return false;
            createIndex();
        } catch (JedisException failure) {
            return false;
        }
        return ready;
    }

    private void createIndex() {
        var schema = new Schema()
                .addTagField(SCOPE)
                .addVectorField(
                        EMBEDDING,
                        Schema.VectorField.VectorAlgo.FLAT,
                        Map.of(
                                "TYPE",
                                "FLOAT32",
                                "DIM",
                                LlmSemanticChatCache.MAX_DIMENSIONS,
                                "DISTANCE_METRIC",
                                "COSINE"));
        try {
            var options = IndexOptions.defaultOptions()
                    .setDefinition(new IndexDefinition(IndexDefinition.Type.HASH).setPrefixes(prefix));
            ready = "OK".equals(redis.ftCreate(index, options, schema));
        } catch (JedisDataException conflict) {
            // Another replica may have created the same versioned index after FT.INFO.
            String reason = conflict.getMessage();
            ready = reason != null && reason.toLowerCase(java.util.Locale.ROOT).contains("already exists");
        } catch (JedisException failure) {
            ready = false;
        }
    }

    LlmExactChatCache.Key find(
            LlmSemanticChatCache.Query query, LlmSemanticChatCache.Vector vector, double threshold, long deadline) {
        if (!ready) return null;
        long remaining = deadline - System.nanoTime();
        if (remaining < Duration.ofMillis(1).toNanos()) return null;
        String scope = scope(query, vector);
        var command = new Query("(@" + SCOPE + ":{" + scope + "})=>[KNN 1 @" + EMBEDDING + " $vec AS " + DISTANCE + "]")
                .addParam("vec", vector.redisBytes())
                .returnFields(SCOPE, EXACT, DISTANCE)
                .setSortBy(DISTANCE, true)
                .limit(0, 1)
                .timeout(Math.min(50, Math.max(1, remaining / 1_000_000)))
                .dialect(2);
        try {
            var documents = redis.ftSearch(index, command).getDocuments();
            if (documents == null || documents.size() != 1) return null;
            var document = documents.getFirst();
            if (!scope.equals(document.getString(SCOPE))) return null;
            String fingerprint = document.getString(EXACT);
            String distance = document.getString(DISTANCE);
            if (fingerprint == null
                    || distance == null
                    || !DIGEST.matcher(fingerprint).matches()
                    || !slot(scope, fingerprint).equals(document.getId())) return null;
            double cosineDistance = Double.parseDouble(distance);
            if (!Double.isFinite(cosineDistance)
                    || cosineDistance < -0.000001
                    || 1 - Math.max(0, cosineDistance) < threshold) return null;
            return new LlmExactChatCache.Key(fingerprint);
        } catch (JedisException failure) {
            disableTemporarily();
            return null;
        } catch (NumberFormatException malformed) {
            return null;
        }
    }

    void put(LlmSemanticChatCache.Query query, LlmSemanticChatCache.Vector vector, LlmExactChatCache.Key key) {
        if (!ready) return;
        try {
            long expiry = redis.pexpireTime(exact.key(key));
            if (expiry <= 0) return;
            String scope = scope(query, vector);
            byte[] doc = bytes(slot(scope, key.digest()));
            try (var write = redis.multi()) {
                write.hset(
                        doc,
                        Map.of(
                                bytes(SCOPE), bytes(scope),
                                bytes(EXACT), bytes(key.digest()),
                                bytes(EMBEDDING), vector.redisBytes()));
                write.pexpireAt(doc, expiry);
                var applied = write.exec();
                if (applied == null
                        || applied.size() != 2
                        || !(applied.get(0) instanceof Long)
                        || !Long.valueOf(1L).equals(applied.get(1))) disableTemporarily();
            }
        } catch (JedisException failure) {
            disableTemporarily();
        }
    }

    private void disableTemporarily() {
        nextProbe.set(System.nanoTime() + RETRY_NANOS);
        ready = false;
    }

    private static String scope(LlmSemanticChatCache.Query query, LlmSemanticChatCache.Vector vector) {
        var namespace = query.namespace();
        var scoped = OpenAiChatJson.JSON
                .createArrayNode()
                .add(namespace.chatFingerprint().digest())
                .add(namespace.embeddingModelId())
                .add(namespace.embeddingModelVersion())
                .add(namespace.embeddingProviderId())
                .add(namespace.embeddingProviderVersion())
                .add(namespace.embeddingAdapter())
                .add(namespace.embeddingEndpoint())
                .add(namespace.embeddingProviderModel())
                .add(vector.dimensions());
        try {
            byte[] fingerprint =
                    MessageDigest.getInstance("SHA-256").digest(OpenAiChatJson.JSON.writeValueAsBytes(scoped));
            return HexFormat.of().formatHex(fingerprint);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private String slot(String scope, String fingerprint) {
        int partition = Integer.parseInt(scope.substring(0, 4), 16) % PARTITIONS;
        int offset = Integer.parseInt(fingerprint.substring(0, 4), 16) % SLOTS_PER_PARTITION;
        return prefix + (partition * SLOTS_PER_PARTITION + offset);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }
}
