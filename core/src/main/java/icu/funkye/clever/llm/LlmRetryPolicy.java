package icu.funkye.clever.llm;

import icu.funkye.clever.routing.RequestAbortSignal;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.time.format.SignStyle;
import java.time.temporal.ChronoField;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Versioned retry limits shared by all inference protocols for an alias. */
public record LlmRetryPolicy(
        int maxFallbacks,
        int sameTargetRetries,
        int delayMs,
        Set<Integer> retryableStatuses,
        int maxRetryAfterMs,
        Backoff backoff) {
    // Target overrides redistribute the existing attempt budget, including account failover.
    static final int MAX_INFERENCE_ATTEMPTS = 9;
    private static final int MAX_SAME_TARGET_RETRIES = 2;
    private static final int MAX_DELAY_MS = 5_000;
    private static final int MAX_JITTER_MS = 250;
    private static final Set<Integer> PROVIDER_REJECTIONS = Set.of(409, 425, 429, 500, 503, 529);
    private static final Set<String> FIELDS = Set.of(
            "max_fallbacks", "same_target_retries", "delay_ms", "retryable_statuses", "max_retry_after_ms", "backoff");
    public static final LlmRetryPolicy DEFAULT = new LlmRetryPolicy(LlmRegistry.MAX_FALLBACKS, 0, 0, Set.of(429), 0);

    public enum Backoff {
        FIXED,
        EXPONENTIAL;

        private static Backoff parse(JsonNode value, Backoff current) {
            if (value == null) return current;
            if (OpenAiChatJson.textEquals(value, "fixed")) return FIXED;
            if (OpenAiChatJson.textEquals(value, "exponential")) return EXPONENTIAL;
            throw new IllegalArgumentException("Retry backoff must be fixed or exponential");
        }
    }

    public LlmRetryPolicy(
            int maxFallbacks, int sameTargetRetries, int delayMs, Set<Integer> retryableStatuses, int maxRetryAfterMs) {
        this(maxFallbacks, sameTargetRetries, delayMs, retryableStatuses, maxRetryAfterMs, Backoff.FIXED);
    }

    public LlmRetryPolicy {
        java.util.Objects.requireNonNull(backoff);
        if (maxFallbacks < 0
                || maxFallbacks > LlmRegistry.MAX_FALLBACKS
                || sameTargetRetries < 0
                || sameTargetRetries > MAX_SAME_TARGET_RETRIES
                || delayMs < 0
                || delayMs > MAX_DELAY_MS
                || maxRetryAfterMs < 0
                || maxRetryAfterMs > MAX_DELAY_MS)
            throw new IllegalArgumentException("LLM retry policy limits are out of range");
        retryableStatuses = Set.copyOf(retryableStatuses);
        if (!PROVIDER_REJECTIONS.containsAll(retryableStatuses))
            throw new IllegalArgumentException("Retry statuses must be selected from 409, 425, 429, 500, 503 and 529");
    }

    public static LlmRetryPolicy parse(JsonNode node, LlmRetryPolicy current) {
        if (node == null) return current;
        if (node.isNull()) return DEFAULT;
        if (!node.isObject() || !FIELDS.containsAll(node.propertyNames()))
            throw new IllegalArgumentException("Invalid retry_policy object");
        return new LlmRetryPolicy(
                integer(node, "max_fallbacks", current.maxFallbacks()),
                integer(node, "same_target_retries", current.sameTargetRetries()),
                integer(node, "delay_ms", current.delayMs()),
                statuses(node.get("retryable_statuses"), current.retryableStatuses()),
                integer(node, "max_retry_after_ms", current.maxRetryAfterMs()),
                Backoff.parse(node.get("backoff"), current.backoff()));
    }

    public static LlmRetryPolicy fromStorage(String value) {
        return value == null ? DEFAULT : parse(OpenAiChatJson.JSON.readTree(value), DEFAULT);
    }

    public ObjectNode toJson() {
        var value = OpenAiChatJson.JSON
                .createObjectNode()
                .put("max_fallbacks", maxFallbacks)
                .put("same_target_retries", sameTargetRetries)
                .put("delay_ms", delayMs)
                .put("max_retry_after_ms", maxRetryAfterMs);
        var statuses = value.putArray("retryable_statuses");
        retryableStatuses.stream().sorted().forEach(statuses::add);
        if (backoff == Backoff.EXPONENTIAL) value.put("backoff", "exponential");
        return value;
    }

    private static int integer(JsonNode object, String field, int fallback) {
        var value = object.get(field);
        if (value == null) return fallback;
        if (!value.isIntegralNumber() || !value.canConvertToInt())
            throw new IllegalArgumentException(field + " must be an integer");
        return value.intValue();
    }

    private static Set<Integer> statuses(JsonNode node, Set<Integer> fallback) {
        if (node == null) return fallback;
        if (!node.isArray() || node.size() > PROVIDER_REJECTIONS.size())
            throw new IllegalArgumentException("Expected an array of up to six retry statuses");
        var result = new HashSet<Integer>();
        for (var value : node) {
            if (!value.isIntegralNumber() || !value.canConvertToInt() || !result.add(value.intValue()))
                throw new IllegalArgumentException("Retry statuses must be distinct integers");
        }
        return result;
    }

    static boolean providerRejection(int status) {
        return PROVIDER_REJECTIONS.contains(status);
    }

    static boolean preDispatchFailure(Throwable failure) {
        return failure instanceof ConnectException || failure instanceof HttpConnectTimeoutException;
    }

    boolean permits(Throwable failure) {
        return preDispatchFailure(failure)
                || failure instanceof LlmTargetTimeouts.Expired
                || failure instanceof OpenAiApi.Failure f && retryableStatuses.contains(f.upstreamStatus);
    }

    boolean pause(Throwable failure, Duration remaining, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        return pause(failure, 1, remaining, abort);
    }

    boolean pause(Throwable failure, int repeat, Duration remaining, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        if (abort.isAborted()) throw new IOException("Request aborted");
        int jitter = backoff == Backoff.EXPONENTIAL && repeat > 0
                ? ThreadLocalRandom.current().nextInt(MAX_JITTER_MS + 1)
                : 0;
        long delay = retryDelay(failure, repeat, jitter);
        return delay >= 0 && pause(delay, remaining, abort);
    }

    /** Repeat 1 is the first retry of this target. Repeat 0 switches targets. */
    long retryDelay(Throwable failure, int repeat, int jitter) {
        if (repeat < 0 || jitter < 0 || jitter > MAX_JITTER_MS) throw new IllegalArgumentException();
        if (backoff == Backoff.EXPONENTIAL && repeat == 0) return delayMs;
        long hint = maxRetryAfterMs > 0 && failure instanceof OpenAiApi.Failure f ? f.retryAfterMs : 0;
        // Stop when the provider requires a longer wait. Never truncate a valid hint.
        if (hint > maxRetryAfterMs) return -1;
        if (backoff == Backoff.FIXED) return Math.max(delayMs, hint);
        long base = hint > 0 ? hint : 250L << Math.min(repeat - 1, 3);
        return Math.min(MAX_DELAY_MS, Math.max(delayMs, base) + jitter);
    }

    boolean pauseWithoutProviderHint(Duration remaining, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        return pause(delayMs, remaining, abort);
    }

    private static boolean pause(long delay, Duration remaining, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        if (abort.isAborted()) throw new IOException("Request aborted");
        if (delay == 0) return true;
        if (Duration.ofMillis(delay).compareTo(remaining) >= 0) return false;
        try {
            abort.whenAborted().toCompletableFuture().get(delay, TimeUnit.MILLISECONDS);
            throw new IOException("Request aborted");
        } catch (TimeoutException elapsed) {
            if (abort.isAborted()) throw new IOException("Request aborted");
            return true;
        } catch (ExecutionException e) {
            throw new IOException("Request aborted");
        }
    }

    private static final DateTimeFormatter IMF_FIXDATE = new DateTimeFormatterBuilder()
            .appendPattern("EEE, ")
            .appendValue(ChronoField.DAY_OF_MONTH, 1, 2, SignStyle.NOT_NEGATIVE)
            .appendPattern(" MMM ")
            .appendValue(ChronoField.YEAR, 4)
            .appendPattern(" HH:mm:ss 'GMT'")
            .toFormatter(Locale.ENGLISH)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter ASCTIME_DATE = new DateTimeFormatterBuilder()
            .appendPattern("EEE MMM ppd HH:mm:ss ")
            .appendValue(ChronoField.YEAR, 4)
            .toFormatter(Locale.ENGLISH)
            .withResolverStyle(ResolverStyle.STRICT);

    static long retryAfterMillis(HttpHeaders headers, Instant now) {
        var values = headers.allValues("retry-after");
        if (values.size() != 1) return 0;
        String value = values.getFirst().strip();
        if (value.isEmpty()) return 0;
        if (value.chars().allMatch(c -> c >= '0' && c <= '9')) {
            try {
                return Math.multiplyExact(Long.parseLong(value), 1_000L);
            } catch (NumberFormatException | ArithmeticException oversized) {
                return Long.MAX_VALUE;
            }
        }
        if (value.length() > 40) return 0;
        try {
            LocalDateTime parsed;
            if (!value.endsWith(" GMT")) {
                parsed = LocalDateTime.parse(value, ASCTIME_DATE);
            } else if (value.indexOf(',') == 3) {
                parsed = LocalDateTime.parse(value, IMF_FIXDATE);
            } else {
                // RFC 9110 §5.6.7. A two-digit year beyond the 50-year boundary denotes a past date.
                var utcNow = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
                var rfc850 = new DateTimeFormatterBuilder()
                        .appendPattern("EEEE, dd-MMM-")
                        .appendValueReduced(ChronoField.YEAR, 2, 2, utcNow.getYear() - 49)
                        .appendPattern(" HH:mm:ss 'GMT'")
                        .toFormatter(Locale.ENGLISH)
                        .withResolverStyle(ResolverStyle.STRICT);
                parsed = LocalDateTime.parse(value, rfc850);
                if (parsed.isAfter(utcNow.plusYears(50))) return 0;
            }
            return Math.max(
                    0, Duration.between(now, parsed.toInstant(ZoneOffset.UTC)).toMillis());
        } catch (DateTimeException | ArithmeticException invalid) {
            return 0;
        }
    }
}
