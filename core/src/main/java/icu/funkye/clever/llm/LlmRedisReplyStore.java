package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import org.apache.commons.pool2.impl.DefaultEvictionPolicy;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import redis.clients.jedis.Connection;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.RedisClient;
import redis.clients.jedis.SslOptions;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.params.SetParams;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.regex.Pattern;

/** Standalone Redis storage for complete, normalized LLM cache entries. */
public final class LlmRedisReplyStore implements AutoCloseable {
    private static final String URL = "CLEVER_LLM_REDIS_CACHE_URL";
    private static final String NAMESPACE = "CLEVER_LLM_REDIS_CACHE_NAMESPACE";
    private static final String USER = "CLEVER_LLM_REDIS_CACHE_USER";
    private static final String PASSWORD = "CLEVER_LLM_REDIS_CACHE_PASSWORD";
    private static final Pattern NAMESPACE_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Pattern DATABASE = Pattern.compile("/(?:0|[1-9][0-9]{0,4})");
    private static final int IO_TIMEOUT_MILLIS = 200;

    record Snapshot(byte[] value, long expiresAt) {}

    private final RedisClient redis;
    private final String namespace;
    private final String prefix;

    private LlmRedisReplyStore(RedisClient redis, String namespace) {
        this.redis = redis;
        this.namespace = namespace;
        this.prefix = "clever:llm-exact:v1:" + namespace + ":";
    }

    public static LlmRedisReplyStore fromSystem() {
        String url = RuntimeSettings.getenv(URL);
        String namespace = RuntimeSettings.getenv(NAMESPACE);
        String user = RuntimeSettings.getenv(USER);
        String password = RuntimeSettings.getenv(PASSWORD);
        if (url == null || url.isBlank()) {
            if (present(namespace) || present(user) || present(password))
                throw invalid("cache settings require a Redis URL");
            return null;
        }
        return open(url, namespace, user, password, SslOptions.defaults());
    }

    static LlmRedisReplyStore open(String url, String namespace, String user, String password, SslOptions tls) {
        if (namespace == null || !NAMESPACE_PATTERN.matcher(namespace).matches())
            throw invalid("expected a deployment namespace");
        if (user != null && (user.isBlank() || user.length() > 256 || !present(password))
                || password != null && (password.isEmpty() || password.length() > 4096))
            throw invalid("invalid Redis credentials");
        final URI endpoint;
        try {
            endpoint = URI.create(url);
        } catch (IllegalArgumentException malformed) {
            throw invalid("invalid Redis URL");
        }
        boolean secure = "rediss".equals(endpoint.getScheme());
        if ((!secure && !"redis".equals(endpoint.getScheme()))
                || endpoint.getHost() == null
                || endpoint.getHost().length() > 253
                || endpoint.getRawUserInfo() != null
                || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null
                || endpoint.getPort() == 0
                || endpoint.getPort() > 65535)
            throw invalid("expected redis:// or rediss:// with a host and optional port/database");
        String path = endpoint.getRawPath();
        if (!(path.isEmpty() || "/".equals(path) || DATABASE.matcher(path).matches()))
            throw invalid("invalid Redis database");
        int database = path.length() < 2 ? 0 : Integer.parseInt(path.substring(1));
        var config = DefaultJedisClientConfig.builder()
                .serverDefaultProtocol()
                .connectionTimeoutMillis(IO_TIMEOUT_MILLIS)
                .socketTimeoutMillis(IO_TIMEOUT_MILLIS)
                .database(database)
                .user(user)
                .password(password);
        if (secure) config.sslOptions(tls);
        var pool = new GenericObjectPoolConfig<Connection>();
        pool.setMaxTotal(8);
        pool.setMaxIdle(8);
        pool.setBlockWhenExhausted(false);
        pool.setJmxEnabled(false);
        pool.setEvictionPolicy(new DefaultEvictionPolicy<>());
        var host = endpoint.getHost();
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        return new LlmRedisReplyStore(
                RedisClient.builder()
                        .hostAndPort(host, endpoint.getPort() < 0 ? 6379 : endpoint.getPort())
                        .clientConfig(config.build())
                        .poolConfig(pool)
                        .build(),
                namespace);
    }

    byte[] get(LlmExactChatCache.Key key, int maxBytes) {
        try {
            // GETRANGE has an inclusive end. The extra byte detects oversized entries.
            byte[] value = redis.getrange(key(key), 0, maxBytes);
            return value == null || value.length == 0 || value.length > maxBytes ? null : value;
        } catch (JedisException e) {
            return null;
        }
    }

    boolean put(LlmExactChatCache.Key key, byte[] value, int ttlSeconds) {
        try {
            return "OK".equals(redis.set(key(key), value, SetParams.setParams().ex(ttlSeconds)));
        } catch (JedisException e) {
            return false;
        }
    }

    Snapshot snapshot(LlmExactChatCache.Key key, int maxBytes) {
        try (var read = redis.multi()) {
            byte[] address = key(key);
            var body = read.getrange(address, 0, maxBytes);
            var expiry = read.pexpireTime(address);
            read.exec();
            byte[] value = body.get();
            long expiresAt = expiry.get();
            return value == null || value.length == 0 || value.length > maxBytes || expiresAt <= 0
                    ? null
                    : new Snapshot(value, expiresAt);
        } catch (JedisException failure) {
            return null;
        }
    }

    void promote(LlmExactChatCache.Key source, LlmExactChatCache.Key target, Snapshot captured) {
        if (source.equals(target)) return;
        // WATCH and the follow-up transaction must use the same pooled connection.
        try (var connection = new Jedis(redis.getPool().getResource())) {
            byte[] matched = key(source);
            connection.watch(matched);
            try {
                if (connection.pexpireTime(matched) != captured.expiresAt()
                        || !Arrays.equals(connection.getrange(matched, 0, captured.value().length), captured.value()))
                    return;
                try (var backfill = connection.multi()) {
                    backfill.set(
                            key(target),
                            captured.value(),
                            SetParams.setParams().nx().pxAt(captured.expiresAt()));
                    backfill.exec();
                }
            } finally {
                connection.unwatch();
            }
        } catch (JedisException failure) {
            // Backfill is opportunistic. The checked semantic hit can still be served.
        }
    }

    RedisClient client() {
        return redis;
    }

    String namespace() {
        return namespace;
    }

    byte[] key(LlmExactChatCache.Key key) {
        return (prefix + key.digest()).getBytes(StandardCharsets.US_ASCII);
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static IllegalArgumentException invalid(String detail) {
        return new IllegalArgumentException("Invalid LLM Redis cache configuration. " + detail);
    }

    @Override
    public void close() {
        redis.close();
    }
}
