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

/** One managed OpenAI-compatible upstream attempt. Caller headers and provider error bodies stay on their own side. */
public final class OpenAiChatAdapter implements AutoCloseable {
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
        if (http.followRedirects() != HttpClient.Redirect.NEVER)
            throw new IllegalArgumentException("Redirects must be disabled");
        this.streams = new OpenAiStreams(http, timeout, maxResponseBytes, metrics);
        this.http = http;
        this.timeout = timeout;
        this.maxRequestBytes = maxRequestBytes;
        this.maxResponseBytes = maxResponseBytes;
    }

    GatewayResponse complete(
            ObjectNode body, LlmRegistry.Model model, URI base, String secret, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        if (base.getRawQuery() != null || base.getRawFragment() != null || base.getRawUserInfo() != null)
            throw Failure.provider();
        String prefix = base.toASCIIString();
        URI target = URI.create(prefix + (prefix.endsWith("/") ? "" : "/") + "chat/completions");
        body.put("model", model.providerModel());
        boolean streaming = body.path("stream").asBoolean(false);
        boolean includeUsage = body.path("stream_options").path("include_usage").asBoolean(false);
        if (streaming) body.putObject("stream_options").put("include_usage", true);
        byte[] payload = OpenAiChatJson.JSON.writeValueAsBytes(body);
        if (payload.length > maxRequestBytes) throw Failure.tooLarge();
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(target)
                    .timeout(timeout)
                    .header("Accept", streaming ? "text/event-stream" : "application/json")
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + secret)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                    .build();
        } catch (IllegalArgumentException e) {
            throw Failure.provider();
        }
        if (streaming) return streams.open(request, model.name(), includeUsage, abort);
        HttpResponse<byte[]> response;
        try {
            response = BoundedHttpClient.send(http, request, timeout, maxResponseBytes, abort);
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
        return OpenAiApi.json(200, OpenAiChatJson.response(response.body(), model.name()));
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
