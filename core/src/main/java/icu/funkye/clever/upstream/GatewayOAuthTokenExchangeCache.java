package icu.funkye.clever.upstream;

import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.OAuthRuntimeMetrics;

import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;

/**
 * Bounded per-process cache for RFC 8693 token exchange results.
 *
 * <p>The cache key includes a SHA-256 fingerprint of the subject token so two credentials for the same Clever
 * principal cannot accidentally share a downstream token with different effective claims. The key also fingerprints
 * the exchange configuration so a Gateway update cannot reuse a token minted under an earlier trust boundary. Raw
 * subject tokens and client secrets are never retained as map keys. Concurrent misses are single-flighted and failures
 * are negatively cached for a short
 * cooldown to avoid hammering an unavailable Authorization Server.</p>
 */
final class GatewayOAuthTokenExchangeCache {
    private static final long EXPIRY_SKEW_SECONDS = 5L;

    private final ConcurrentHashMap<Key, Value> positive = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Key, Long> negativeUntil = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Key, CompletableFuture<Value>> inFlight = new ConcurrentHashMap<>();
    private final long negativeTtlMillis;
    private final int maxEntries;
    private final OAuthRuntimeMetrics metrics;

    GatewayOAuthTokenExchangeCache(Duration negativeTtl, int maxEntries) {
        this(negativeTtl, maxEntries, new OAuthRuntimeMetrics());
    }

    GatewayOAuthTokenExchangeCache(Duration negativeTtl, int maxEntries, OAuthRuntimeMetrics metrics) {
        if (negativeTtl == null || negativeTtl.isNegative() || negativeTtl.isZero()) {
            throw new IllegalArgumentException("negativeTtl must be positive");
        }
        if (maxEntries <= 0) throw new IllegalArgumentException("maxEntries must be positive");
        this.negativeTtlMillis = negativeTtl.toMillis();
        this.maxEntries = maxEntries;
        this.metrics = Objects.requireNonNull(metrics, "metrics");
    }

    Value getOrExchange(Key key, ExchangeOperation operation) throws Exception {
        return getOrExchange(key, operation, ignored -> false);
    }

    Value getOrExchange(
            Key key, ExchangeOperation operation, java.util.function.Predicate<Throwable> notUpstreamFailure)
            throws Exception {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(operation, "operation");
        long nowMillis = System.currentTimeMillis();
        long nowSeconds = Instant.ofEpochMilli(nowMillis).getEpochSecond();
        Value cached = positive.get(key);
        if (cached != null) {
            if (cached.expiresAtEpochSeconds() == null
                    || cached.expiresAtEpochSeconds() > nowSeconds + EXPIRY_SKEW_SECONDS) {
                metrics.localCacheHit();
                return cached;
            }
            positive.remove(key, cached);
        }
        Long blockedUntil = negativeUntil.get(key);
        if (blockedUntil != null) {
            if (blockedUntil > nowMillis) {
                metrics.negativeCacheHit();
                throw new McpServiceException(-32001, "OAuth token exchange is temporarily unavailable; retry shortly");
            }
            negativeUntil.remove(key, blockedUntil);
        }

        metrics.localCacheMiss();
        CompletableFuture<Value> mine = new CompletableFuture<>();
        CompletableFuture<Value> existing = inFlight.putIfAbsent(key, mine);
        if (existing != null) {
            metrics.localSingleFlightWait();
            return await(existing);
        }

        try {
            Value value = operation.exchange();
            negativeUntil.remove(key);
            if (cacheable(value, nowSeconds)) {
                trimIfNeeded();
                positive.put(key, value);
            }
            mine.complete(value);
            return value;
        } catch (InterruptedException interrupted) {
            // A local request cancellation is not evidence that the Authorization Server is unhealthy. Do not poison
            // this trust key's negative cache. Waiters receive a retryable service failure rather than inheriting the
            // owner thread's interruption, while the owner keeps normal Java interruption semantics.
            mine.completeExceptionally(
                    new McpServiceException(-32001, "OAuth token exchange was interrupted; retry the request"));
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (Throwable failure) {
            if (!notUpstreamFailure.test(failure)) {
                trimIfNeeded();
                negativeUntil.put(key, safeAddMillis(nowMillis, negativeTtlMillis));
            }
            mine.completeExceptionally(failure);
            return rethrow(failure);
        } finally {
            inFlight.remove(key, mine);
        }
    }

    void invalidate(Key key) {
        if (key == null) return;
        positive.remove(key);
        negativeUntil.remove(key);
    }

    boolean invalidateIfAccessToken(Key key, String rejectedAccessToken) {
        if (key == null || rejectedAccessToken == null || rejectedAccessToken.isBlank()) return false;
        boolean[] removed = {false};
        positive.computeIfPresent(key, (ignored, current) -> {
            if (sameToken(current.accessToken(), rejectedAccessToken)) {
                removed[0] = true;
                return null;
            }
            return current;
        });
        return removed[0];
    }

    void invalidateScope(String gatewayId, String userId, String audience) {
        positive.keySet()
                .removeIf(key -> key.gatewayId().equals(gatewayId)
                        && key.userId().equals(userId)
                        && key.audience().equals(audience));
        negativeUntil
                .keySet()
                .removeIf(key -> key.gatewayId().equals(gatewayId)
                        && key.userId().equals(userId)
                        && key.audience().equals(audience));
    }

    int positiveSize() {
        return positive.size();
    }

    int negativeSize() {
        return negativeUntil.size();
    }

    static Key key(
            String gatewayId, String userId, String audience, String subjectToken, String exchangeConfiguration) {
        return new Key(
                required(gatewayId, "gatewayId"),
                required(userId, "userId"),
                required(audience, "audience"),
                fingerprint(required(exchangeConfiguration, "exchangeConfiguration")),
                fingerprint(required(subjectToken, "subjectToken")));
    }

    static boolean cacheable(Value value, long nowSeconds) {
        return value != null
                && value.accessToken() != null
                && !value.accessToken().isBlank()
                && value.expiresAtEpochSeconds() != null
                && value.expiresAtEpochSeconds() > nowSeconds + EXPIRY_SKEW_SECONDS;
    }

    private void trimIfNeeded() {
        if (positive.size() + negativeUntil.size() < maxEntries) return;
        long nowMillis = System.currentTimeMillis();
        long nowSeconds = Instant.ofEpochMilli(nowMillis).getEpochSecond();
        positive.entrySet()
                .removeIf(entry -> entry.getValue().expiresAtEpochSeconds() != null
                        && entry.getValue().expiresAtEpochSeconds() <= nowSeconds + EXPIRY_SKEW_SECONDS);
        negativeUntil.entrySet().removeIf(entry -> entry.getValue() <= nowMillis);
        while (positive.size() + negativeUntil.size() >= maxEntries) {
            Key key = positive.keySet().stream().findAny().orElse(null);
            if (key != null) {
                positive.remove(key);
                continue;
            }
            key = negativeUntil.keySet().stream().findAny().orElse(null);
            if (key == null) break;
            negativeUntil.remove(key);
        }
    }

    private static Value await(CompletableFuture<Value> future) throws Exception {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            return rethrow(e.getCause());
        }
    }

    private static Value rethrow(Throwable failure) throws Exception {
        if (failure instanceof Exception exception) throw exception;
        if (failure instanceof Error error) throw error;
        throw new RuntimeException(failure);
    }

    private static long safeAddMillis(long left, long right) {
        try {
            return Math.addExact(left, right);
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        }
    }

    private static boolean sameToken(String left, String right) {
        if (left == null || right == null) return left == right;
        return MessageDigest.isEqual(
                left.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                right.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String fingerprint(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
        return value;
    }

    static String audienceFingerprint(String audience) {
        return fingerprint(required(audience, "audience"));
    }

    record Key(
            String gatewayId,
            String userId,
            String audience,
            String configurationFingerprint,
            String subjectFingerprint) {
        String audienceFingerprint() {
            return fingerprint(audience);
        }

        String exchangeKeyFingerprint() {
            return fingerprint(configurationFingerprint + "\u0000" + subjectFingerprint);
        }
    }

    record Value(String accessToken, Long expiresAtEpochSeconds) {}

    @FunctionalInterface
    interface ExchangeOperation {
        Value exchange() throws Exception;
    }
}
