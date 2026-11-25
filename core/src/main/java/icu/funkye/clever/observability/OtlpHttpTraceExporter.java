package icu.funkye.clever.observability;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

/** Bounded asynchronous OTLP/HTTP JSON trace exporter implemented only with the JDK HTTP client. */
public final class OtlpHttpTraceExporter implements TraceSpanExporter {
    private static final System.Logger LOG = System.getLogger(OtlpHttpTraceExporter.class.getName());
    private static final int MAX_ATTEMPTS = 3;
    private static final SpanData SHUTDOWN_MARKER = new SpanData(
            "11111111111111111111111111111111",
            "1111111111111111",
            null,
            null,
            "__shutdown__",
            TelemetryTracer.SPAN_KIND_INTERNAL,
            1L,
            1L,
            Map.of(),
            false);

    private final TelemetrySettings settings;
    private final PlatformRuntimeMetrics metrics;
    private final HttpClient client;
    private final ArrayBlockingQueue<SpanData> queue;
    private final Thread worker;
    private volatile boolean closed;

    public OtlpHttpTraceExporter(TelemetrySettings settings, PlatformRuntimeMetrics metrics) {
        this(
                settings,
                metrics,
                HttpClient.newBuilder()
                        .connectTimeout(settings.exportTimeout())
                        .version(HttpClient.Version.HTTP_2)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                true);
    }

    OtlpHttpTraceExporter(
            TelemetrySettings settings, PlatformRuntimeMetrics metrics, HttpClient client, boolean startWorker) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.client = Objects.requireNonNull(client, "client");
        this.queue = new ArrayBlockingQueue<>(settings.queueCapacity());
        this.worker =
                Thread.ofPlatform().daemon(true).name("clever-otlp-traces").unstarted(this::runLoop);
        if (startWorker) worker.start();
    }

    @Override
    public void export(SpanData span) {
        if (span == null || closed) return;
        if (queue.offer(span)) metrics.telemetrySpanEnqueued();
        else metrics.telemetrySpanDropped();
    }

    private void runLoop() {
        List<SpanData> batch = new ArrayList<>(settings.batchSize());
        while (!closed || !queue.isEmpty()) {
            try {
                SpanData first = queue.poll(settings.flushInterval().toMillis(), TimeUnit.MILLISECONDS);
                if (first != null && first != SHUTDOWN_MARKER) batch.add(first);
                queue.drainTo(batch, Math.max(0, settings.batchSize() - batch.size()));
                batch.removeIf(span -> span == SHUTDOWN_MARKER);
                if (!batch.isEmpty()) {
                    sendBatch(List.copyOf(batch));
                    batch.clear();
                }
            } catch (InterruptedException interrupted) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java:86",
                        interrupted);
                if (!closed) {
                    // The exporter owns this daemon thread; an unrelated interrupt must not leave it permanently
                    // interrupted and spinning on subsequent blocking queue polls.
                    LOG.log(System.Logger.Level.WARNING, "OTLP trace exporter worker was interrupted unexpectedly");
                }
            } catch (Throwable failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java:95", failure);
                metrics.telemetryExportFailed();
                LOG.log(System.Logger.Level.WARNING, "OTLP trace exporter worker failure: {0}", safeMessage(failure));
                batch.clear();
            }
        }
    }

    private void sendBatch(List<SpanData> spans) {
        byte[] uncompressed = encodeJson(settings.serviceName(), spans).getBytes(StandardCharsets.UTF_8);
        if (uncompressed.length > settings.maxRequestBytes()) {
            if (spans.size() == 1) {
                metrics.telemetrySpansDropped(1);
                LOG.log(
                        System.Logger.Level.WARNING,
                        "Dropping an OTLP span whose encoded batch exceeds the configured request-size limit");
                return;
            }
            int middle = spans.size() / 2;
            sendBatch(List.copyOf(spans.subList(0, middle)));
            sendBatch(List.copyOf(spans.subList(middle, spans.size())));
            return;
        }
        byte[] payload;
        try {
            payload = settings.gzip() ? gzip(uncompressed) : uncompressed;
        } catch (Exception compressionFailure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java:123",
                    compressionFailure);
            metrics.telemetryExportFailed();
            LOG.log(System.Logger.Level.WARNING, "OTLP trace compression failed: {0}", safeMessage(compressionFailure));
            return;
        }
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(settings.tracesEndpoint())
                        .timeout(settings.exportTimeout())
                        .header("content-type", "application/json")
                        .header("accept", "application/json")
                        .header(
                                "user-agent",
                                "Clever-OTLP-Exporter/0.3 Java/"
                                        + Runtime.version().feature());
                if (settings.gzip()) requestBuilder.header("content-encoding", "gzip");
                settings.headers().forEach(requestBuilder::header);
                HttpRequest request = requestBuilder
                        .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                        .build();
                HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                byte[] responseBody;
                try (InputStream body = response.body()) {
                    responseBody = readBounded(body, settings.maxResponseBytes());
                }
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    // OTLP partial_success is an accepted response and must not be retried.
                    metrics.telemetrySpansExported(spans.size());
                    return;
                }
                if (!retryable(status) || attempt == MAX_ATTEMPTS) {
                    metrics.telemetryExportFailed();
                    LOG.log(
                            System.Logger.Level.WARNING,
                            "OTLP trace export failed with HTTP {0}: {1}",
                            status,
                            boundedBody(responseBody));
                    return;
                }
                sleepBeforeRetry(
                        attempt, response.headers().firstValue("retry-after").orElse(null));
            } catch (ResponseTooLargeException oversized) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java:168", oversized);
                metrics.telemetryExportFailed();
                LOG.log(System.Logger.Level.WARNING, "OTLP trace response exceeded the configured size limit");
                return;
            } catch (InterruptedException interrupted) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java:174",
                        interrupted);
                Thread.currentThread().interrupt();
                if (!closed) metrics.telemetryExportFailed();
                return;
            } catch (Exception failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java:181", failure);
                if (attempt == MAX_ATTEMPTS) {
                    metrics.telemetryExportFailed();
                    LOG.log(System.Logger.Level.WARNING, "OTLP trace export failed: {0}", safeMessage(failure));
                    return;
                }
                try {
                    sleepBeforeRetry(attempt, null);
                } catch (InterruptedException interrupted) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java:191",
                            interrupted);
                    Thread.currentThread().interrupt();
                    metrics.telemetryExportFailed();
                    return;
                }
            }
        }
    }

    static String encodeJson(String serviceName, List<SpanData> spans) {
        StringBuilder out = new StringBuilder(Math.max(512, spans.size() * 512));
        out.append(
                        "{\"resourceSpans\":[{\"resource\":{\"attributes\":[{\"key\":\"service.name\",\"value\":{\"stringValue\":\"")
                .append(json(serviceName))
                .append("\"}}]},\"scopeSpans\":[{\"scope\":{\"name\":\"icu.funkye.clever\"},\"spans\":[");
        for (int i = 0; i < spans.size(); i++) {
            if (i > 0) out.append(',');
            appendSpan(out, spans.get(i));
        }
        return out.append("]}]}]}").toString();
    }

    private static void appendSpan(StringBuilder out, SpanData span) {
        out.append("{\"traceId\":\"")
                .append(span.traceId())
                .append("\",\"spanId\":\"")
                .append(span.spanId())
                .append('"');
        if (span.parentSpanId() != null)
            out.append(",\"parentSpanId\":\"").append(span.parentSpanId()).append('"');
        if (span.traceState() != null)
            out.append(",\"traceState\":\"").append(json(span.traceState())).append('"');
        out.append(",\"name\":\"")
                .append(json(span.name()))
                .append("\",\"kind\":")
                .append(span.kind())
                .append(",\"startTimeUnixNano\":\"")
                .append(span.startTimeUnixNano())
                .append("\",\"endTimeUnixNano\":\"")
                .append(span.endTimeUnixNano())
                .append('"');
        if (!span.attributes().isEmpty()) {
            out.append(',');
            appendAttributes(out, span.attributes());
        }
        if (!span.events().isEmpty()) {
            out.append(",\"events\":[");
            for (int i = 0; i < span.events().size(); i++) {
                if (i > 0) out.append(',');
                SpanEvent event = span.events().get(i);
                out.append("{\"timeUnixNano\":\"")
                        .append(event.timeUnixNano())
                        .append("\",\"name\":\"")
                        .append(json(event.name()))
                        .append('"');
                if (!event.attributes().isEmpty()) {
                    out.append(',');
                    appendAttributes(out, event.attributes());
                }
                out.append('}');
            }
            out.append(']');
        }
        if (!span.links().isEmpty()) {
            out.append(",\"links\":[");
            for (int i = 0; i < span.links().size(); i++) {
                if (i > 0) out.append(',');
                SpanLink link = span.links().get(i);
                out.append("{\"traceId\":\"")
                        .append(link.traceId())
                        .append("\",\"spanId\":\"")
                        .append(link.spanId())
                        .append('"');
                if (link.traceState() != null) {
                    out.append(",\"traceState\":\"")
                            .append(json(link.traceState()))
                            .append('"');
                }
                if (link.flags() != 0) out.append(",\"flags\":").append(link.flags());
                if (!link.attributes().isEmpty()) {
                    out.append(',');
                    appendAttributes(out, link.attributes());
                }
                out.append('}');
            }
            out.append(']');
        }
        if (span.error()) out.append(",\"status\":{\"code\":2}");
        out.append('}');
    }

    private static void appendAttributes(StringBuilder out, Map<String, Object> attributes) {
        out.append("\"attributes\":[");
        int index = 0;
        for (Map.Entry<String, Object> entry : attributes.entrySet()) {
            if (index++ > 0) out.append(',');
            out.append("{\"key\":\"").append(json(entry.getKey())).append("\",\"value\":{");
            appendAnyValue(out, entry.getValue());
            out.append("}}");
        }
        out.append(']');
    }

    private static void appendAnyValue(StringBuilder out, Object value) {
        if (value instanceof String text)
            out.append("\"stringValue\":\"").append(json(text)).append('"');
        else if (value instanceof Boolean bool) out.append("\"boolValue\":").append(bool);
        else if (value instanceof Float || value instanceof Double)
            out.append("\"doubleValue\":").append(value);
        else if (value instanceof Number number)
            out.append("\"intValue\":\"").append(number.longValue()).append('"');
        else out.append("\"stringValue\":\"\"");
    }

    private static String json(String value) {
        StringBuilder out = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.toString();
    }

    private static boolean retryable(int status) {
        return status == 429 || status == 502 || status == 503 || status == 504;
    }

    private static void sleepBeforeRetry(int attempt, String retryAfter) throws InterruptedException {
        long retryAfterMillis = parseRetryAfterMillis(retryAfter);
        long exponential = Math.min(5000L, 200L << Math.min(attempt - 1, 4));
        long jitter = ThreadLocalRandom.current().nextLong(0, Math.max(1L, exponential / 4));
        long delay = retryAfterMillis >= 0 ? Math.min(retryAfterMillis, 30_000L) : exponential + jitter;
        Thread.sleep(delay);
    }

    static long parseRetryAfterMillis(String value) {
        if (value == null || value.isBlank()) return -1;
        String text = value.trim();
        try {
            long seconds = Long.parseLong(text);
            return seconds < 0 ? -1 : Math.min(30_000L, Math.multiplyExact(seconds, 1000L));
        } catch (ArithmeticException | NumberFormatException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java:347", ignored);
            try {
                long millis = Duration.between(
                                java.time.Instant.now(),
                                ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME)
                                        .toInstant())
                        .toMillis();
                return Math.max(0L, Math.min(30_000L, millis));
            } catch (RuntimeException invalidDate) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java:357",
                        invalidDate);
                return -1;
            }
        }
    }

    private static byte[] readBounded(InputStream input, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 4096));
        byte[] buffer = new byte[4096];
        int total = 0;
        for (int read; (read = input.read(buffer)) >= 0; ) {
            total += read;
            if (total > maxBytes) throw new ResponseTooLargeException();
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static byte[] gzip(byte[] input) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, input.length / 2));
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(input);
        }
        return out.toByteArray();
    }

    private static final class ResponseTooLargeException extends Exception {}

    private static String boundedBody(byte[] body) {
        if (body == null || body.length == 0) return "<empty>";
        String value =
                new String(body, StandardCharsets.UTF_8).replace('\n', ' ').replace('\r', ' ');
        return value.length() <= 512 ? value : value.substring(0, 512);
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank()
                ? failure.getClass().getSimpleName()
                : (message.length() <= 512 ? message : message.substring(0, 512));
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        // Wake an idle poll without interrupting an in-flight HttpClient.send(). Interrupting the exporter thread
        // here can lose the final batch after the collector has already accepted the request but before the response
        // is observed locally. If the queue is full, it is already non-empty and therefore needs no wake marker.
        queue.offer(SHUTDOWN_MARKER);
        if (Thread.currentThread() == worker || !worker.isAlive()) return;
        try {
            worker.join(Math.min(
                    10_000L,
                    settings.exportTimeout().toMillis()
                            + settings.flushInterval().toMillis()));
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/observability/OtlpHttpTraceExporter.java:416", interrupted);
            Thread.currentThread().interrupt();
        }
    }
}
