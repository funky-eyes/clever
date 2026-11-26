package icu.funkye.clever.upstream;

import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.OAuthRuntimeMetrics;

import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bounded per-process cache for RFC 8693 token exchange results.
 *
 * <p>The cache key includes a SHA-256 fingerprint of the subject token so two credentials for the same Clever
 * principal cannot accidentally share a downstream token with different effective claims. The key also fingerprints
 * the exchange configuration so a Gateway update cannot reuse a token minted under an earlier trust boundary. Raw
 * subject tokens and client secrets are never retained as map keys. Concurrent misses are single-flighted; failures
 * are returned to their waiters and are not cached.</p>
 */
final class GatewayOAuthTokenExchangeCache implements OAuthCacheMaintenance.Cache {
    private static final long EXPIRY_SKEW_SECONDS = 60L;

    private final AtomicReference<Map<Key, Value>> positive = new AtomicReference<>(Map.of());
    private final ConcurrentHashMap<Key, CompletableFuture<Value>> inFlight = new ConcurrentHashMap<>();
    private final int maxEntries;
    private final OAuthRuntimeMetrics metrics;

    GatewayOAuthTokenExchangeCache(int maxEntries) {
        this(maxEntries, new OAuthRuntimeMetrics());
    }

    GatewayOAuthTokenExchangeCache(int maxEntries, OAuthRuntimeMetrics metrics) {
        if (maxEntries <= 0) throw new IllegalArgumentException("maxEntries must be positive");
        this.maxEntries = maxEntries;
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        OAuthCacheMaintenance.register(this);
    }

    Value getOrExchange(Key key, ExchangeOperation operation) throws Exception {
        return getOrExchange(key, operation, () -> () -> {});
    }

    Value getOrExchange(Key key, ExchangeOperation operation, java.util.function.Supplier<AutoCloseable> retainGuard)
            throws Exception {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(retainGuard, "retainGuard");
        long nowMillis = System.currentTimeMillis();
        long nowSeconds = Instant.ofEpochMilli(nowMillis).getEpochSecond();
        Value cached = positive.get().get(key);
        if (cached != null) {
            if (cached.expiresAtEpochSeconds() == null
                    || cached.expiresAtEpochSeconds() > nowSeconds + EXPIRY_SKEW_SECONDS) {
                metrics.localCacheHit();
                return cached;
            }
            Value stale = cached;
            OAuthBackgroundWork.call(() -> {
                removeIfSame(key, stale);
                return null;
            });
        }
        metrics.localCacheMiss();
        AutoCloseable retained = Objects.requireNonNull(retainGuard.get(), "retained guard");
        CompletableFuture<Value> mine = new CompletableFuture<>();
        CompletableFuture<Value> existing;
        try {
            existing = OAuthBackgroundWork.call(() -> inFlight.putIfAbsent(key, mine));
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenExchangeCache.java:75",
                    interrupted);
            mine.completeExceptionally(
                    new McpServiceException(-32001, "OAuth token exchange was interrupted; retry the request"));
            removeFlightBestEffort(key, mine);
            closeGuard(retained);
            throw interrupted;
        } catch (Exception | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenExchangeCache.java:84", failure);
            closeGuard(retained);
            throw failure;
        }
        if (existing != null) {
            closeGuard(retained);
            metrics.localSingleFlightWait();
            return await(existing);
        }

        // A prior owner can publish and remove its flight between our first cache read and our claim.
        // Recheck after ownership so that race cannot issue a redundant token-endpoint request.
        long claimedAtMillis = System.currentTimeMillis();
        Value published = positive.get().get(key);
        if (published != null
                && (published.expiresAtEpochSeconds() == null
                        || published.expiresAtEpochSeconds()
                                > Instant.ofEpochMilli(claimedAtMillis).getEpochSecond() + EXPIRY_SKEW_SECONDS)) {
            metrics.localCacheHit();
            mine.complete(published);
            removeFlightBestEffort(key, mine);
            closeGuard(retained);
            return published;
        }
        try {
            Thread.ofVirtual().name("clever-oauth-token-exchange").start(() -> {
                try {
                    Value value = operation.exchange();
                    if (cacheable(value, Instant.now().getEpochSecond())) publish(key, value);
                    inFlight.remove(key, mine);
                    mine.complete(value);
                } catch (InterruptedException interrupted) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenExchangeCache.java:117",
                            interrupted);
                    Thread.currentThread().interrupt();
                    inFlight.remove(key, mine);
                    mine.completeExceptionally(
                            new McpServiceException(-32001, "OAuth token exchange was interrupted; retry the request"));
                } catch (Throwable failure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenExchangeCache.java:125",
                            failure);
                    inFlight.remove(key, mine);
                    mine.completeExceptionally(failure);
                } finally {
                    closeGuard(retained);
                }
            });
        } catch (RuntimeException | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenExchangeCache.java:135", failure);
            removeFlightBestEffort(key, mine);
            closeGuard(retained);
            mine.completeExceptionally(failure);
            throw failure;
        }
        return await(mine);
    }

    private static void closeGuard(AutoCloseable guard) {
        try {
            guard.close();
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenExchangeCache.java:149", ignored);
            // Production guard release is non-throwing and must not mask the exchange outcome.
        }
    }

    private void removeFlightBestEffort(Key key, CompletableFuture<Value> mine) {
        try {
            OAuthBackgroundWork.call(() -> inFlight.remove(key, mine));
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenExchangeCache.java:159",
                    interrupted);
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenExchangeCache.java:164", ignored);
            // A failed worker must not leave waiters attached to a completed flight forever.
            inFlight.remove(key, mine);
        }
    }

    void invalidate(Key key) {
        if (key == null) return;
        while (true) {
            Map<Key, Value> current = positive.get();
            if (!current.containsKey(key)) return;
            Map<Key, Value> next = new HashMap<>(current);
            next.remove(key);
            if (positive.compareAndSet(current, Map.copyOf(next))) return;
        }
    }

    boolean invalidateIfAccessToken(Key key, String rejectedAccessToken) {
        if (key == null || rejectedAccessToken == null || rejectedAccessToken.isBlank()) return false;
        while (true) {
            Map<Key, Value> current = positive.get();
            Value value = current.get(key);
            if (value == null || !sameToken(value.accessToken(), rejectedAccessToken)) return false;
            Map<Key, Value> next = new HashMap<>(current);
            next.remove(key);
            if (positive.compareAndSet(current, Map.copyOf(next))) return true;
        }
    }

    void invalidateScope(String gatewayId, String userId, String audience) {
        while (true) {
            Map<Key, Value> current = positive.get();
            Map<Key, Value> next = new HashMap<>(current);
            boolean changed = next.keySet()
                    .removeIf(key -> key.gatewayId().equals(gatewayId)
                            && key.userId().equals(userId)
                            && key.audience().equals(audience));
            if (!changed || positive.compareAndSet(current, Map.copyOf(next))) return;
        }
    }

    int positiveSize() {
        return positive.get().size();
    }

    @Override
    public void evictExpired() {
        cleanExpired(Instant.now().getEpochSecond());
    }

    void cleanExpired(long nowSeconds) {
        while (true) {
            Map<Key, Value> current = positive.get();
            if (current.values().stream().allMatch(value -> cacheable(value, nowSeconds))) return;
            Map<Key, Value> next = new HashMap<>(current);
            next.values().removeIf(value -> !cacheable(value, nowSeconds));
            if (positive.compareAndSet(current, Map.copyOf(next))) return;
        }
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

    private void removeIfSame(Key key, Value expected) {
        while (true) {
            Map<Key, Value> current = positive.get();
            if (current.get(key) != expected) return;
            Map<Key, Value> next = new HashMap<>(current);
            next.remove(key);
            if (positive.compareAndSet(current, Map.copyOf(next))) return;
        }
    }

    private void publish(Key key, Value value) {
        while (true) {
            Map<Key, Value> current = positive.get();
            Map<Key, Value> next = new HashMap<>(current);
            if (!next.containsKey(key) && next.size() >= maxEntries) {
                long now = Instant.now().getEpochSecond();
                next.entrySet().removeIf(entry -> !cacheable(entry.getValue(), now));
                if (next.size() >= maxEntries) {
                    next.entrySet().stream()
                            .sorted(java.util.Comparator.comparingLong(
                                    entry -> entry.getValue().expiresAtEpochSeconds()))
                            .limit((long) maxEntries / 10 + 1)
                            .map(Map.Entry::getKey)
                            .toList()
                            .forEach(next::remove);
                }
            }
            next.put(key, value);
            if (positive.compareAndSet(current, Map.copyOf(next))) return;
        }
    }

    private static Value await(CompletableFuture<Value> future) throws Exception {
        try {
            return future.get();
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenExchangeCache.java:279", e);
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenExchangeCache.java:284", e);
            return rethrow(e.getCause());
        }
    }

    private static Value rethrow(Throwable failure) throws Exception {
        if (failure instanceof Exception exception) throw exception;
        if (failure instanceof Error error) throw error;
        throw new RuntimeException(failure);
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthTokenExchangeCache.java:308", e);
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

    record Value(String accessToken, Long expiresAtEpochSeconds) {
        @Override
        public String toString() {
            return "Value[redacted]";
        }
    }

    @FunctionalInterface
    interface ExchangeOperation {
        Value exchange() throws Exception;
    }
}
