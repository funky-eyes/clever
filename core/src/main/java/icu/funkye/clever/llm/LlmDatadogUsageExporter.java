package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Best-effort delivery of committed usage metadata to Datadog Logs HTTP intake. */
public final class LlmDatadogUsageExporter implements AutoCloseable {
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
    private final URI intake;
    private final Map<String, String> headers;
    private final String service;
    private final LlmUsageExportWorker worker;

    public static LlmDatadogUsageExporter fromSystem(ApacheLlmTransport transport, JdbcLlmUsageStore usage) {
        return fromSystem(transport, usage, PlatformRuntimeMetrics.disabled());
    }

    public static LlmDatadogUsageExporter fromSystem(
            ApacheLlmTransport transport, JdbcLlmUsageStore usage, PlatformRuntimeMetrics metrics) {
        String site = RuntimeSettings.getenv("CLEVER_LLM_DATADOG_SITE");
        String key = RuntimeSettings.getenv("CLEVER_LLM_DATADOG_API_KEY");
        String service = RuntimeSettings.getenv("CLEVER_LLM_DATADOG_SERVICE");
        if (site == null || site.isEmpty()) {
            if (key != null && !key.isEmpty())
                throw new IllegalArgumentException("A Datadog usage key requires a configured site");
            return null;
        }
        return new LlmDatadogUsageExporter(
                transport,
                usage,
                endpoint(site),
                key,
                service == null ? "clever" : service,
                LlmUsageExportWorker.QUEUE_CAPACITY,
                metrics.datadogExport());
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
        this(transport, usage, intake, key, service, capacity, new PlatformRuntimeMetrics.UsageExport());
    }

    LlmDatadogUsageExporter(
            ApacheLlmTransport transport,
            JdbcLlmUsageStore usage,
            URI intake,
            String key,
            String service,
            int capacity,
            PlatformRuntimeMetrics.UsageExport metrics) {
        this.intake = Objects.requireNonNull(intake);
        if (key == null || !API_KEY.matcher(key).matches())
            throw new IllegalArgumentException("Invalid Datadog usage API key");
        if (!SERVICE.matcher(service).matches())
            throw new IllegalArgumentException("Invalid Datadog usage service name");
        this.service = service;
        headers = Map.of("DD-API-KEY", key, "Content-Encoding", "gzip");
        worker = new LlmUsageExportWorker("Datadog", transport, usage, capacity, this::request, metrics);
    }

    private ApacheLlmTransport.Request request(List<JdbcLlmUsageStore.SettledUsage> events) throws IOException {
        var logs = JSON.createArrayNode();
        for (var event : events) append(logs.addObject(), event);
        return new ApacheLlmTransport.Request(intake, headers, LlmUsageExportWorker.gzip(JSON.writeValueAsBytes(logs)));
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
            optional(log, "clever.llm.estimated_total_tokens", event.totalTokens());
        } else {
            optional(log, "gen_ai.usage.input_tokens", event.inputTokens());
            optional(log, "gen_ai.usage.output_tokens", event.outputTokens());
            optional(log, "clever.llm.total_tokens", event.totalTokens());
            optional(log, "clever.llm.cache_read_tokens", event.cachedTokens());
            optional(log, "clever.llm.cache_creation_tokens", event.cacheCreationTokens());
        }
        optional(log, "clever.llm.audio_duration_ms", event.audioDurationMillis());
    }

    private static void optional(ObjectNode log, String field, Long value) {
        if (value != null) log.put(field, value);
    }

    @Override
    public void close() throws InterruptedException {
        worker.close();
    }
}
