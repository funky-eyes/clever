package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.BoundedHttpClient;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.*;

/** One managed OpenAI-compatible upstream attempt. Caller headers and provider error bodies stay on their own side. */
public final class OpenAiChatAdapter implements AutoCloseable {
    private final icu.funkye.clever.observability.PlatformRuntimeMetrics metrics;
    private final LlmUsageStore usageStore;
    private final OpenAiStreams streams;
    private final HttpClient http;
    private final Duration timeout;
    private final int maxRequestBytes;
    private final int maxResponseBytes;

    public OpenAiChatAdapter(HttpClient http, Duration timeout, int maxRequestBytes, int maxResponseBytes) {
        this(
                http,
                timeout,
                maxRequestBytes,
                maxResponseBytes,
                icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled());
    }

    public OpenAiChatAdapter(
            HttpClient http,
            Duration timeout,
            int maxRequestBytes,
            int maxResponseBytes,
            icu.funkye.clever.observability.PlatformRuntimeMetrics metrics) {
        this(http, timeout, maxRequestBytes, maxResponseBytes, metrics, null);
    }

    public OpenAiChatAdapter(
            HttpClient http,
            Duration timeout,
            int maxRequestBytes,
            int maxResponseBytes,
            icu.funkye.clever.observability.PlatformRuntimeMetrics metrics,
            LlmUsageStore usageStore) {
        this.metrics = metrics;
        this.usageStore = usageStore;
        if (http.followRedirects() != HttpClient.Redirect.NEVER)
            throw new IllegalArgumentException("Redirects must be disabled");
        this.streams = new OpenAiStreams(http, timeout, maxResponseBytes, metrics);
        this.http = http;
        this.timeout = timeout;
        this.maxRequestBytes = maxRequestBytes;
        this.maxResponseBytes = maxResponseBytes;
    }

    long deadline() {
        return System.nanoTime() + timeout.toNanos();
    }

    Duration remaining(long deadline) throws HttpTimeoutException {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw new HttpTimeoutException("LLM request deadline expired");
        return Duration.ofNanos(nanos);
    }

    GatewayResponse complete(
            ObjectNode body, LlmRegistry.Model model, URI base, String secret, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        return complete(body, model, base, secret, abort, null, null);
    }

    GatewayResponse complete(
            ObjectNode body,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential)
            throws IOException, InterruptedException {
        return complete(body, model, base, secret, abort, key, credential, deadline());
    }

    GatewayResponse complete(
            ObjectNode body,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws IOException, InterruptedException {
        if (base.getRawQuery() != null || base.getRawFragment() != null || base.getRawUserInfo() != null)
            throw Failure.provider();
        String prefix = base.toASCIIString();
        URI target = URI.create(prefix + (prefix.endsWith("/") ? "" : "/") + "chat/completions");
        // The public request remains unchanged across targets, including the client's usage preference.
        var upstream = OpenAiChatJson.JSON.createObjectNode().setAll(body);
        upstream.put("model", model.providerModel());
        boolean streaming = body.path("stream").asBoolean(false);
        boolean includeUsage = body.path("stream_options").path("include_usage").asBoolean(false);
        if (streaming) upstream.putObject("stream_options").put("include_usage", true);
        byte[] payload = OpenAiChatJson.JSON.writeValueAsBytes(upstream);
        if (payload.length > maxRequestBytes) throw Failure.tooLarge();
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(target)
                    .timeout(remaining(deadline))
                    .header("Accept", streaming ? "text/event-stream" : "application/json")
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + secret)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                    .build();
        } catch (IllegalArgumentException e) {
            throw Failure.provider();
        }
        var tools = OpenAiTools.selection(body);
        var usage = usageStore == null
                ? null
                : LlmUsageAttempt.begin(
                        usageStore, key, credential, model, streaming, timeout.toMillis() + 1000L, metrics);
        if (streaming) return streams.open(request, model.name(), includeUsage, abort, usage, deadline, tools);
        try {
            var result = buffered(request, abort, model.name(), remaining(deadline), tools);
            if (usage != null) {
                var msg = result.path("choices").path(0).path("message");
                if (OpenAiChatJson.hasContent(msg)) usage.content();
                usage.finish(SUCCESS, OpenAiChatJson.reported(result.get("usage")), null);
            }
            return OpenAiApi.json(200, result);
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (usage != null) {
                var outcome = abort.isAborted()
                        ? CLIENT_CLOSED
                        : e instanceof HttpTimeoutException ? TIMEOUT : UPSTREAM_ERROR;
                if (OpenAiApi.safeToRetry(e)) usage.finishBeforeRetry(outcome);
                else usage.finish(outcome, null, null);
            }
            throw e;
        }
    }

    private ObjectNode buffered(
            HttpRequest request, RequestAbortSignal abort, String alias, Duration budget, OpenAiTools.Selection tools)
            throws IOException, InterruptedException {
        HttpResponse<byte[]> response;
        try {
            response = BoundedHttpClient.send(http, request, budget, maxResponseBytes, abort);
        } catch (IOException e) {
            if (BoundedHttpClient.isResponseLimitFailure(e))
                throw new Failure(
                        502,
                        "server_error",
                        "upstream_response_too_large",
                        null,
                        "The model provider response exceeds the size limit.");
            throw e;
        }
        checkStatus(response.statusCode());
        var types = response.headers().allValues("content-type");
        if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
        return OpenAiChatJson.response(response.body(), alias, tools);
    }

    @Override
    public void close() {
        streams.close();
    }

    static void checkStatus(int status) throws HttpTimeoutException {
        if (status == 429)
            throw new Failure(
                    429, "rate_limit_error", "upstream_rate_limit", null, "The model provider rate limit was reached.");
        if (status == 408 || status == 504) throw new HttpTimeoutException("Provider timed out");
        if (status != 200) throw Failure.provider();
    }
}
