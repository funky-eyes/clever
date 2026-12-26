package icu.funkye.clever.llm;

import icu.funkye.clever.llm.LlmUsageExportWorker.TimedWire;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore.SettledUsage;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Fixed per-sink layout and create-only upload policy. Object names never include caller data. */
record LlmUsageObjectFormat(String prefix, boolean gzip, int maxRetries, boolean cacheEvents, boolean jobEvents) {
    static final LlmUsageObjectFormat DEFAULT = new LlmUsageObjectFormat("clever/llm-usage", true, 0, false, false);
    private static final DateTimeFormatter PARTITION =
            DateTimeFormatter.ofPattern("'dt='uuuu-MM-dd'/hh='HH", Locale.ROOT).withZone(ZoneOffset.UTC);

    static LlmUsageObjectFormat from(Map<String, String> settings, String sink, String bucket) {
        String base = "CLEVER_LLM_" + sink + "_";
        String prefix = settings.get(base + "PREFIX");
        String compression = settings.get(base + "COMPRESSION");
        String retries = settings.get(base + "MAX_RETRIES");
        String cache = settings.get(base + "CACHE_EVENTS");
        String jobs = settings.get(base + "JOB_EVENTS");
        if (prefix == null && compression == null && retries == null && cache == null && jobs == null) return DEFAULT;
        if (bucket.isEmpty()) throw new IllegalArgumentException("Object format requires a configured destination");
        boolean gzip = compression == null
                || switch (compression) {
                    case "gzip" -> true;
                    case "none" -> false;
                    default -> throw new IllegalArgumentException("Unknown usage object compression");
                };
        int limit =
                switch (retries) {
                    case null -> 0;
                    case "0" -> 0;
                    case "1" -> 1;
                    case "2" -> 2;
                    default -> throw new IllegalArgumentException("Usage object max retries must be 0, 1 or 2");
                };
        return new LlmUsageObjectFormat(
                prefix == null ? DEFAULT.prefix : normalize(prefix), gzip, limit, enabled(cache), enabled(jobs));
    }

    private static boolean enabled(String value) {
        return switch (value) {
            case null -> false;
            case "false" -> false;
            case "true" -> true;
            default -> throw new IllegalArgumentException("Object event settings must be true or false");
        };
    }

    interface Target extends AutoCloseable {
        ApacheLlmTransport.Request request(String path, byte[] body, long deadline)
                throws IOException, InterruptedException;

        default void onUnauthorized() {}

        @Override
        default void close() {}
    }

    Upload objectWire(Target delegate, UpstreamTargetPolicy customTarget) {
        return new Upload(this, delegate, customTarget);
    }

    // Both kinds of uploads share the create-only protocol, retry budget and credentials.
    record Upload(LlmUsageObjectFormat format, Target delegate, UpstreamTargetPolicy customTarget)
            implements TimedWire {
        @Override
        public ApacheLlmTransport.Request request(List<SettledUsage> events, long deadline)
                throws IOException, InterruptedException {
            String path = format.objectPath(events.getFirst().startedMillis(), "");
            return delegate.request(path, LlmS3UsageExporter.encode(events, format.gzip), deadline);
        }

        ApacheLlmTransport.Request supplemental(List<LlmUsageObjectEvents.Event> events, long deadline)
                throws IOException, InterruptedException {
            var first = events.getFirst();
            String path = format.objectPath(first.occurredMillis(), first.type() + "/");
            return delegate.request(path, LlmUsageObjectEvents.encode(events, format.gzip), deadline);
        }

        @Override
        public boolean retry(
                int attempt, ApacheLlmTransport.Request request, ApacheLlmTransport.Response response, long deadline)
                throws InterruptedException {
            if (attempt > format.maxRetries) return false;
            long delay = retryDelayMillis(attempt, response);
            if (delay <= 0 || TimeUnit.MILLISECONDS.toNanos(delay) >= deadline - System.nanoTime()) return false;
            Thread.sleep(delay);
            if (customTarget != null) customTarget.validate(request.target().toASCIIString());
            return true;
        }

        @Override
        public void onUnauthorized() {
            delegate.onUnauthorized();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    static long retryDelayMillis(int attempt, ApacheLlmTransport.Response response) {
        switch (response.statusCode()) {
            case 429, 500, 502, 503, 504 -> {
                long delay = 50L * attempt;
                var hints = response.headers().allValues("Retry-After");
                if (hints.isEmpty()) return delay;
                if (hints.size() != 1) return 0;
                // A two-second delivery window only accommodates delays of zero or one second.
                // Never retry early on a date, malformed value or ambiguous header.
                return switch (hints.getFirst()) {
                    case "0" -> delay;
                    case "1" -> 1_000;
                    default -> 0;
                };
            }
            default -> {
                return 0;
            }
        }
    }

    private static String normalize(String raw) {
        if (raw.isEmpty() || raw.length() > 512) throw invalidPrefix();
        String path = raw.replaceFirst("^/+", "").replaceFirst("/+$", "");
        if (path.isEmpty()) return "";
        String[] segments = path.split("/", -1);
        if (segments.length > 16) throw invalidPrefix();
        for (String part : segments) {
            if (part.equals(".") || part.equals("..") || !part.matches("[A-Za-z0-9_.=-]{1,64}")) throw invalidPrefix();
        }
        return path;
    }

    private static IllegalArgumentException invalidPrefix() {
        return new IllegalArgumentException("Invalid usage object prefix");
    }

    private String objectPath(long startedMillis, String directory) {
        var partition = PARTITION.format(Instant.ofEpochMilli(startedMillis));
        // Distinct redacted batches can have identical bytes. Never collapse them into the same object.
        String root = prefix.isEmpty() ? "/" : "/" + prefix + "/";
        return BedrockSigV4.encode(
                root + directory + partition + "/" + UUID.randomUUID() + (gzip ? ".ndjson.gz" : ".ndjson"), true);
    }
}
