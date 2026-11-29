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
public final class OpenAiChatAdapter {
    private final HttpClient http;
    private final Duration timeout;
    private final int maxRequestBytes;
    private final int maxResponseBytes;

    public OpenAiChatAdapter(HttpClient http, Duration timeout, int maxRequestBytes, int maxResponseBytes) {
        if (http.followRedirects() != HttpClient.Redirect.NEVER)
            throw new IllegalArgumentException("Redirects must be disabled");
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
        byte[] payload = OpenAiChatJson.JSON.writeValueAsBytes(body);
        if (payload.length > maxRequestBytes) throw Failure.tooLarge();
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(target)
                    .timeout(timeout)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + secret)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                    .build();
        } catch (IllegalArgumentException e) {
            throw Failure.provider();
        }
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
        int status = response.statusCode();
        if (status == 429)
            throw new Failure(
                    429, "rate_limit_error", "upstream_rate_limit", null, "The model provider rate limit was reached.");
        if (status == 408 || status == 504) throw new HttpTimeoutException("Provider timed out");
        if (status != 200) throw Failure.provider();
        var types = response.headers().allValues("content-type");
        if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
        return OpenAiApi.json(200, OpenAiChatJson.response(response.body(), model.name()));
    }
}
