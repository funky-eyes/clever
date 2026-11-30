package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Map;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.*;

/** One managed OpenAI-compatible upstream attempt. Caller headers and provider error bodies stay on their own side. */
public final class OpenAiChatAdapter implements AutoCloseable {
    private final icu.funkye.clever.observability.PlatformRuntimeMetrics metrics;
    private final LlmUsageStore usageStore;
    private final OpenAiStreams streams;
    private final AzureOpenAi azure;
    private final ApacheLlmTransport http;
    private final Duration timeout;
    private final int maxRequestBytes;
    private final int maxResponseBytes;

    public OpenAiChatAdapter(ApacheLlmTransport http, Duration timeout, int maxRequestBytes, int maxResponseBytes) {
        this(
                http,
                timeout,
                maxRequestBytes,
                maxResponseBytes,
                icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled());
    }

    public OpenAiChatAdapter(
            ApacheLlmTransport http,
            Duration timeout,
            int maxRequestBytes,
            int maxResponseBytes,
            icu.funkye.clever.observability.PlatformRuntimeMetrics metrics) {
        this(http, timeout, maxRequestBytes, maxResponseBytes, metrics, null);
    }

    public OpenAiChatAdapter(
            ApacheLlmTransport http,
            Duration timeout,
            int maxRequestBytes,
            int maxResponseBytes,
            icu.funkye.clever.observability.PlatformRuntimeMetrics metrics,
            LlmUsageStore usageStore) {
        this.metrics = metrics;
        this.usageStore = usageStore;
        this.streams = new OpenAiStreams(http, timeout, maxResponseBytes, metrics);
        this.azure = new AzureOpenAi(http);
        this.http = http;
        this.timeout = timeout;
        this.maxRequestBytes = maxRequestBytes;
        this.maxResponseBytes = maxResponseBytes;
    }

    GatewayResponse respond(
            OpenAiResponses.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws IOException, InterruptedException {
        var upstream = OpenAiChatJson.JSON.createObjectNode().setAll(input.body());
        upstream.put("model", model.providerModel());
        var request = upstreamRequest(endpoint(base, "responses"), payload(upstream), secret, input.stream(), deadline);
        var usage = usageStore == null
                ? null
                : LlmUsageAttempt.begin(
                        usageStore, key, credential, model, input.stream(), timeout.toMillis() + 1000L, metrics);
        if (input.stream()) return streams.openResponses(request, model.name(), input, abort, usage, deadline);
        try {
            var response = boundedResponse(request, abort, remaining(deadline));
            checkStatus(response.statusCode());
            var types = response.headers().allValues("content-type");
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
            var result = OpenAiResponses.response(response.body(), model.name(), input);
            var output = OpenAiApi.json(200, result.body());
            if (output.body().length > maxResponseBytes) throw Failure.provider();
            if (usage != null) {
                if (!result.body().path("output").isEmpty()) usage.content();
                usage.finish(SUCCESS, result.counts(), null);
            }
            return output;
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e);
            throw e;
        }
    }

    GatewayResponse embed(
            OpenAiEmbeddings.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws IOException, InterruptedException {
        return embed(input, model, base, secret, abort, key, credential, deadline, null);
    }

    private GatewayResponse embed(
            OpenAiEmbeddings.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            AzureOpenAi.Authorization authorization)
            throws IOException, InterruptedException {
        var upstream = OpenAiChatJson.JSON.createObjectNode().setAll(input.body());
        upstream.put("model", model.providerModel());
        var payload = payload(upstream);
        var request = authorization == null
                ? upstreamRequest(endpoint(base, "embeddings"), payload, secret, false, deadline)
                : azureRequest(base, model, "embeddings", payload, false, authorization, deadline);
        var usage = usageStore == null
                ? null
                : LlmUsageAttempt.begin(usageStore, key, credential, model, false, timeout.toMillis() + 1000L, metrics);
        try {
            var upstreamResponse = boundedResponse(request, abort, remaining(deadline));
            checkStatus(upstreamResponse.statusCode());
            var types = upstreamResponse.headers().allValues("content-type");
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
            var result = OpenAiEmbeddings.response(upstreamResponse.body(), model.name(), input);
            var response = OpenAiApi.json(200, result);
            if (usage != null) {
                var counts = result.get("usage");
                usage.content();
                usage.finish(
                        SUCCESS,
                        counts == null
                                ? null
                                : new LlmUsageStore.Counts(
                                        counts.path("prompt_tokens").longValue(),
                                        0,
                                        null,
                                        counts.path("total_tokens").longValue()),
                        null);
            }
            return response;
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e);
            throw e;
        }
    }

    GatewayResponse messages(
            AnthropicMessages.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws IOException, InterruptedException {
        var upstream = OpenAiChatJson.JSON.createObjectNode().setAll(input.body());
        upstream.put("model", model.providerModel());
        var request =
                upstreamRequest(endpoint(base, "messages"), payload(upstream), secret, input.stream(), deadline, true);
        var usage = usageStore == null
                ? null
                : LlmUsageAttempt.begin(
                        usageStore, key, credential, model, input.stream(), timeout.toMillis() + 1000L, metrics);
        if (input.stream())
            return streams.openMessages(request, model.name(), input.outputTools(), abort, usage, deadline);
        try {
            var response = boundedResponse(request, abort, remaining(deadline));
            checkStatus(response.statusCode());
            var types = response.headers().allValues("content-type");
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
            var body = AnthropicMessages.message(OpenAiChatJson.object(response.body()), model.name());
            if (!AnthropicMessages.stopReason(body.path("stop_reason"))) throw Failure.provider();
            var toolIds = new java.util.HashSet<String>();
            boolean hasContent = false;
            for (var block : body.path("content")) {
                if (!AnthropicMessages.responseBlock(block, input.outputTools())) throw Failure.provider();
                if (OpenAiChatJson.textEquals(block.path("type"), "tool_use")) {
                    if (!toolIds.add(block.path("id").textValue())) throw Failure.provider();
                    hasContent = true;
                } else if (!block.path("text").textValue().isEmpty()) hasContent = true;
            }
            var counts = AnthropicMessages.counts(body.path("usage"));
            var result = OpenAiApi.json(200, body);
            if (result.body().length > maxResponseBytes) throw Failure.provider();
            if (usage != null) {
                if (hasContent) usage.content();
                usage.finish(SUCCESS, counts, null);
            }
            return result;
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e);
            throw e;
        }
    }

    GatewayResponse countTokens(
            ObjectNode body,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws IOException, InterruptedException {
        var upstream = OpenAiChatJson.JSON.createObjectNode().setAll(body).put("model", model.providerModel());
        var request = upstreamRequest(
                endpoint(base, "messages/count_tokens"), payload(upstream), secret, false, deadline, true);
        var usage = usageStore == null
                ? null
                : LlmUsageAttempt.beginCount(usageStore, key, credential, model, timeout.toMillis() + 1000L, metrics);
        try {
            var response = boundedResponse(request, abort, remaining(deadline));
            checkStatus(response.statusCode());
            var types = response.headers().allValues("content-type");
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
            var result = OpenAiApi.json(200, AnthropicMessages.countResponse(response.body()));
            if (usage != null) usage.finish(SUCCESS, null, null);
            return result;
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e);
            throw e;
        }
    }

    private static URI endpoint(URI base, String path) {
        if (base.getRawQuery() != null || base.getRawFragment() != null || base.getRawUserInfo() != null)
            throw Failure.provider();
        String prefix = base.toASCIIString();
        return URI.create(prefix + (prefix.endsWith("/") ? "" : "/") + path);
    }

    private byte[] payload(ObjectNode body) {
        byte[] payload = OpenAiChatJson.JSON.writeValueAsBytes(body);
        if (payload.length > maxRequestBytes) throw Failure.tooLarge();
        return payload;
    }

    private ApacheLlmTransport.Request upstreamRequest(
            URI target, byte[] payload, String secret, boolean streaming, long deadline) throws HttpTimeoutException {
        return upstreamRequest(target, payload, secret, streaming, deadline, false);
    }

    private ApacheLlmTransport.Request upstreamRequest(
            URI target, byte[] payload, String secret, boolean streaming, long deadline, boolean anthropic)
            throws HttpTimeoutException {
        if (secret == null || secret.isEmpty() || !secret.chars().allMatch(c -> c >= 33 && c <= 126))
            throw Failure.provider();
        remaining(deadline);
        String accept = streaming ? "text/event-stream" : "application/json";
        return new ApacheLlmTransport.Request(
                target,
                anthropic
                        ? Map.of("Accept", accept, "x-api-key", secret, "anthropic-version", "2023-06-01")
                        : Map.of("Accept", accept, "Authorization", "Bearer " + secret),
                payload);
    }

    private ApacheLlmTransport.Response boundedResponse(
            ApacheLlmTransport.Request request, RequestAbortSignal abort, Duration budget)
            throws IOException, InterruptedException {
        try {
            return http.send(request, budget, maxResponseBytes, abort);
        } catch (IOException e) {
            if (ApacheLlmTransport.isResponseLimitFailure(e))
                throw new Failure(
                        502,
                        "server_error",
                        "upstream_response_too_large",
                        null,
                        "The model provider response exceeds the size limit.");
            throw e;
        }
    }

    private static void finishFailure(LlmUsageAttempt usage, RequestAbortSignal abort, Exception e) {
        if (usage == null) return;
        var outcome = abort.isAborted() ? CLIENT_CLOSED : e instanceof HttpTimeoutException ? TIMEOUT : UPSTREAM_ERROR;
        if (OpenAiApi.safeToRetry(e)) usage.finishBeforeRetry(outcome);
        else usage.finish(outcome, null, null);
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
        return complete(body, model, base, secret, abort, key, credential, deadline, false);
    }

    GatewayResponse complete(
            ObjectNode body,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            boolean anthropic)
            throws IOException, InterruptedException {
        return complete(body, model, base, secret, abort, key, credential, deadline, anthropic, false);
    }

    GatewayResponse messagesFromChat(
            ObjectNode body,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws IOException, InterruptedException {
        return complete(body, model, base, secret, abort, key, credential, deadline, false, true);
    }

    private GatewayResponse complete(
            ObjectNode body,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            boolean anthropic,
            boolean messagesOutput)
            throws IOException, InterruptedException {
        return complete(body, model, base, secret, abort, key, credential, deadline, anthropic, messagesOutput, null);
    }

    AzureOpenAi.Authorization authorizeAzure(URI base, String secret, long deadline, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        return azure.authorize(base, secret, remaining(deadline), abort);
    }

    GatewayResponse invokeAzure(
            ObjectNode body,
            OpenAiEmbeddings.Request embeddings,
            LlmRegistry.Model model,
            URI base,
            AzureOpenAi.Authorization authorization,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            boolean messagesOutput)
            throws IOException, InterruptedException {
        if (embeddings != null)
            return embed(embeddings, model, base, null, abort, key, credential, deadline, authorization);
        return complete(
                body, model, base, null, abort, key, credential, deadline, false, messagesOutput, authorization);
    }

    private ApacheLlmTransport.Request azureRequest(
            URI base,
            LlmRegistry.Model model,
            String operation,
            byte[] payload,
            boolean streaming,
            AzureOpenAi.Authorization authorization,
            long deadline)
            throws HttpTimeoutException {
        remaining(deadline);
        var headers = new java.util.HashMap<>(authorization.headers());
        headers.put("Accept", streaming ? "text/event-stream" : "application/json");
        return new ApacheLlmTransport.Request(
                AzureOpenAi.endpoint(base, model.providerModel(), operation), headers, payload);
    }

    private GatewayResponse complete(
            ObjectNode body,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            boolean anthropic,
            boolean messagesOutput,
            AzureOpenAi.Authorization authorization)
            throws IOException, InterruptedException {
        // The public request remains unchanged across targets, including the client's usage preference.
        var upstream = anthropic
                ? AnthropicChat.request(body, model.providerModel())
                : OpenAiChatJson.JSON.createObjectNode().setAll(body).put("model", model.providerModel());
        boolean streaming = body.path("stream").asBoolean(false);
        boolean includeUsage = body.path("stream_options").path("include_usage").asBoolean(false);
        if (streaming && !anthropic) upstream.putObject("stream_options").put("include_usage", true);
        byte[] payload = payload(upstream);
        var request = authorization == null
                ? upstreamRequest(
                        endpoint(base, anthropic ? "messages" : "chat/completions"),
                        payload,
                        secret,
                        streaming,
                        deadline,
                        anthropic)
                : azureRequest(base, model, "chat/completions", payload, streaming, authorization, deadline);
        var tools = OpenAiTools.selection(body);
        var usage = usageStore == null
                ? null
                : LlmUsageAttempt.begin(
                        usageStore, key, credential, model, streaming, timeout.toMillis() + 1000L, metrics);
        if (streaming) {
            return messagesOutput
                    ? streams.openMessagesFromChat(
                            request, model.name(), tools, abort, usage, deadline, authorization != null)
                    : streams.open(
                            request,
                            model.name(),
                            includeUsage,
                            abort,
                            usage,
                            deadline,
                            tools,
                            anthropic,
                            authorization != null);
        }
        try {
            var result = buffered(request, abort, model.name(), remaining(deadline), tools, anthropic);
            var response = OpenAiApi.json(200, messagesOutput ? OpenAiAnthropicBridge.response(result) : result);
            if (messagesOutput && response.body().length > maxResponseBytes) throw Failure.provider();
            if (usage != null) {
                var msg = result.path("choices").path(0).path("message");
                if (OpenAiChatJson.hasContent(msg)) usage.content();
                usage.finish(SUCCESS, OpenAiChatJson.reported(result.get("usage")), null);
            }
            return response;
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e);
            throw e;
        }
    }

    private ObjectNode buffered(
            ApacheLlmTransport.Request request,
            RequestAbortSignal abort,
            String alias,
            Duration budget,
            OpenAiTools.Selection tools,
            boolean anthropic)
            throws IOException, InterruptedException {
        var response = boundedResponse(request, abort, budget);
        checkStatus(response.statusCode());
        var types = response.headers().allValues("content-type");
        if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
        return anthropic
                ? OpenAiChatJson.response(AnthropicChat.response(response.body()), alias, tools)
                : OpenAiChatJson.response(response.body(), alias, tools);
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
