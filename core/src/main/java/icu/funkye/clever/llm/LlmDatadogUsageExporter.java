package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Best-effort delivery of committed usage metadata to Datadog Logs HTTP intake. */
public final class LlmDatadogUsageExporter implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LlmDatadogUsageExporter.class);
    private static final Set<String> SITES = Set.of(
            "datadoghq.com",
            "us3.datadoghq.com",
            "us5.datadoghq.com",
            "datadoghq.eu",
            "ap1.datadoghq.com",
            "ap2.datadoghq.com",
            "ddog-gov.com");
    private static final Pattern API_KEY = Pattern.compile("[A-Za-z0-9]{16,128}");
    private static final Pattern SERVICE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    private static final int QUEUE_CAPACITY = 1024;
    private static final int BATCH_SIZE = 64;
    private static final int RESPONSE_LIMIT = 8192;
    private static final Duration DELIVERY_TIME = Duration.ofSeconds(2);
    private static final Duration CLOSE_TIME = Duration.ofSeconds(3);
    private static final long WARN_INTERVAL = Duration.ofMinutes(1).toNanos();

    private final ApacheLlmTransport transport;
    private final JdbcLlmUsageStore usage;
    private final URI intake;
    private final Map<String, String> headers;
    private final String service;
    private final ArrayBlockingQueue<LlmUsageStore.Key> pending;
    private final Thread worker;
    private volatile boolean running = true;
    private volatile boolean cancelled;
    private final AtomicBoolean overflow = new AtomicBoolean();
    private long lastWarning;

    public static LlmDatadogUsageExporter fromSystem(ApacheLlmTransport transport, JdbcLlmUsageStore usage) {
        String site = RuntimeSettings.getenv("CLEVER_LLM_DATADOG_SITE");
        String key = RuntimeSettings.getenv("CLEVER_LLM_DATADOG_API_KEY");
        String service = RuntimeSettings.getenv("CLEVER_LLM_DATADOG_SERVICE");
        if (site == null || site.isEmpty()) {
            if (key != null && !key.isEmpty())
                throw new IllegalArgumentException("A Datadog usage key requires a configured site");
            return null;
        }
        return new LlmDatadogUsageExporter(
                transport, usage, endpoint(site), key, service == null ? "clever" : service, QUEUE_CAPACITY);
    }

    static URI endpoint(String site) {
        if (!SITES.contains(site)) throw new IllegalArgumentException("Unsupported Datadog Logs site");
        return URI.create("https://http-intake.logs." + site + "/api/v2/logs");
    }

    LlmDatadogUsageExporter(
            ApacheLlmTransport transport,
            JdbcLlmUsageStore usage,
            URI intake,
            String key,
            String service,
            int capacity) {
        this.transport = Objects.requireNonNull(transport);
        this.usage = Objects.requireNonNull(usage);
        this.intake = Objects.requireNonNull(intake);
        if (key == null || !API_KEY.matcher(key).matches())
            throw new IllegalArgumentException("Invalid Datadog usage API key");
        if (!SERVICE.matcher(service).matches())
            throw new IllegalArgumentException("Invalid Datadog usage service name");
        this.service = service;
        headers = Map.of("DD-API-KEY", key, "Content-Encoding", "gzip");
        pending = new ArrayBlockingQueue<>(capacity);
        worker = Thread.ofVirtual().name("clever-datadog-usage").start(this::run);
        usage.observeSettledUsage(this::record);
    }

    private void record(LlmUsageStore.Key key) {
        if (running && !pending.offer(key)) overflow.set(true);
    }

    private void run() {
        var keys = new ArrayList<LlmUsageStore.Key>(BATCH_SIZE);
        try {
            while ((running || !pending.isEmpty()) && !Thread.currentThread().isInterrupted()) {
                var first = pending.poll(250, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                keys.add(first);
                pending.drainTo(keys, BATCH_SIZE - 1);
                if (overflow.getAndSet(false)) reportFailure();
                try {
                    deliver(keys);
                } catch (SQLException | IOException | RuntimeException unavailable) {
                    reportFailure();
                } finally {
                    keys.clear();
                }
            }
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        }
    }

    private void deliver(List<LlmUsageStore.Key> keys) throws SQLException, IOException, InterruptedException {
        var logs = JSON.createArrayNode();
        for (var event : usage.settledUsage(keys)) append(logs.addObject(), event);
        if (logs.isEmpty()) return;
        var compressed = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(compressed)) {
            gzip.write(JSON.writeValueAsBytes(logs));
        }
        var outgoing = new ApacheLlmTransport.Request(intake, headers, compressed.toByteArray());
        if (cancelled) return;
        var reply = transport.send(outgoing, DELIVERY_TIME, RESPONSE_LIMIT, RequestAbortSignal.NONE);
        if (reply.statusCode() < 200 || reply.statusCode() >= 300) reportFailure();
    }

    private void append(ObjectNode log, JdbcLlmUsageStore.SettledUsage event) {
        log.put("service", service)
                .put("ddsource", "clever")
                .put("message", "LLM usage settled")
                .put("timestamp", event.startedMillis())
                .put("clever.llm.outcome", event.outcome().toLowerCase(Locale.ROOT))
                .put("clever.llm.usage_state", event.usageState())
                .put("gen_ai.request.stream", event.streaming())
                .put("clever.llm.duration_ns", event.durationNanos());
        if (event.operation() != null)
            log.put("gen_ai.operation.name", event.operation().toLowerCase(Locale.ROOT));
        if (event.adapter() != null) log.put("gen_ai.provider.name", event.adapter());
        if (LlmUsageAttempt.traceModel(event.upstreamModel())) log.put("gen_ai.request.model", event.upstreamModel());
        if (event.fallback() != null) log.put("clever.llm.fallback", event.fallback());
        optional(log, "clever.llm.first_content_ns", event.firstContentNanos());
        if (event.usageState().startsWith("estimated")) {
            optional(log, "clever.llm.estimated_input_tokens", event.inputTokens());
            optional(log, "clever.llm.estimated_output_tokens", event.outputTokens());
        } else {
            optional(log, "gen_ai.usage.input_tokens", event.inputTokens());
            optional(log, "gen_ai.usage.output_tokens", event.outputTokens());
            optional(log, "clever.llm.cache_read_tokens", event.cachedTokens());
            optional(log, "clever.llm.cache_creation_tokens", event.cacheCreationTokens());
        }
        optional(log, "clever.llm.audio_duration_ms", event.audioDurationMillis());
    }

    private static void optional(ObjectNode log, String field, Long value) {
        if (value != null) log.put(field, value);
    }

    private void reportFailure() {
        long now = System.nanoTime();
        if (lastWarning != 0 && now - lastWarning < WARN_INTERVAL) return;
        lastWarning = now;
        LOG.warn("Datadog LLM usage events could not be delivered");
    }

    @Override
    public void close() throws InterruptedException {
        running = false;
        try {
            if (!worker.join(CLOSE_TIME)) {
                cancelled = true;
                worker.interrupt();
                worker.join(Duration.ofMillis(250));
            }
        } finally {
            cancelled = true;
            worker.interrupt();
            pending.clear();
        }
    }
}
