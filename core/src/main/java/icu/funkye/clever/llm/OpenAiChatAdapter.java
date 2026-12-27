package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.RequestBinding;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.ApacheRemoteMediaClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.*;

/** One managed OpenAI-compatible upstream attempt. Caller headers and provider error bodies stay on their own side. */
public final class OpenAiChatAdapter implements AutoCloseable {
    private static final RequestBinding<MediaUsage> MEDIA_USAGE = new RequestBinding<>();

    /** The account changed after admission but before dispatch. The usage key is already consumed. */
    static final class AccountUnavailableAfterAdmission extends Exception {}

    private static final class MediaUsage {
        final LlmUsageStore.Key key;
        final LlmUsageAttempt attempt;
        final LlmCallerStore.Recheck recheck;
        boolean claimed;

        MediaUsage(LlmUsageStore.Key key, LlmUsageAttempt attempt, LlmCallerStore.Recheck recheck) {
            this.key = key;
            this.attempt = attempt;
            this.recheck = recheck;
        }
    }

    private final icu.funkye.clever.observability.PlatformRuntimeMetrics metrics;
    private final LlmUsageStore usageStore;
    private final OpenAiStreams streams;
    private final boolean completeToolDeltas;
    private final boolean meterDuration;
    private final boolean continuousUsage;
    private final AzureOpenAi azure;
    private final BedrockLlm bedrock = new BedrockLlm();
    private final VertexLlm vertex = new VertexLlm();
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
        this(http, timeout, maxRequestBytes, maxResponseBytes, metrics, usageStore, new AzureOpenAi(http));
    }

    OpenAiChatAdapter(
            ApacheLlmTransport http,
            Duration timeout,
            int maxRequestBytes,
            int maxResponseBytes,
            icu.funkye.clever.observability.PlatformRuntimeMetrics metrics,
            LlmUsageStore usageStore,
            AzureOpenAi azure) {
        this(http, timeout, maxRequestBytes, maxResponseBytes, metrics, usageStore, azure, RuntimeSettings.getenv());
    }

    OpenAiChatAdapter(
            ApacheLlmTransport http,
            Duration timeout,
            int maxRequestBytes,
            int maxResponseBytes,
            icu.funkye.clever.observability.PlatformRuntimeMetrics metrics,
            LlmUsageStore usageStore,
            AzureOpenAi azure,
            Map<String, String> settings) {
        this.completeToolDeltas = completeToolDeltas(settings);
        this.meterDuration = enabled(settings, "CLEVER_LLM_AUDIO_REPORTED_DURATION");
        this.continuousUsage = enabled(settings, "CLEVER_LLM_CHAT_CONTINUOUS_USAGE_STATS");
        this.metrics = metrics;
        this.usageStore = usageStore;
        this.streams = new OpenAiStreams(http, timeout, maxResponseBytes, metrics);
        this.azure = azure;
        this.http = http;
        this.timeout = timeout;
        this.maxRequestBytes = maxRequestBytes;
        this.maxResponseBytes = maxResponseBytes;
    }

    private static boolean enabled(Map<String, String> settings, String key) {
        return switch (settings.getOrDefault(key, "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + " must be true or false");
        };
    }

    ObjectNode chatRequest(byte[] body, LlmRegistry.Capability capability) {
        return OpenAiChatJson.request(body, continuousUsage && capability == LlmRegistry.Capability.CHAT);
    }

    static boolean completeToolDeltas(Map<String, String> settings) {
        String key = "CLEVER_LLM_CHAT_COMPLETE_TOOL_DELTAS";
        var value = settings.get(key);
        if (value == null || value.isBlank() || "false".equalsIgnoreCase(value)) return false;
        if ("true".equalsIgnoreCase(value)) return true;
        throw new IllegalArgumentException(key + " must be true or false");
    }

    private OpenAiTools.Selection streamTools(OpenAiTools.Selection tools, boolean anthropic, boolean azure) {
        return completeToolDeltas && !anthropic && !azure ? tools.withCompleteDeltas() : tools;
    }

    LlmHeadroom headroom(UpstreamTargetPolicy targets) {
        return new LlmHeadroom(http, targets);
    }

    LlmUsageStore usageStore() {
        return usageStore;
    }

    GatewayResponse respondWithRemoteMedia(
            OpenAiResponses.Request input,
            ApacheRemoteMediaClient downloads,
            LlmRegistry.Model model,
            String wire,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            boolean bridge,
            boolean acceptsEffort,
            OpenAiResponses.NativeIds ids,
            LlmCallerStore.Recheck recheck)
            throws Exception {
        boolean anthropic = "anthropic".equals(wire);
        var cloudBridge = bridge ? nativeProvider(wire) : null;
        boolean cloudPdf =
                cloudBridge == bedrock && input.media().pdf() && BedrockLlm.supportsConversePdf(model.providerModel());
        if (downloads == null
                || usageStore == null
                || !LlmRegistry.openAiChatWire(wire) && !(bridge && (anthropic || cloudBridge == vertex || cloudPdf)))
            throw Failure.provider();
        var media = new MediaUsage(key, begin(key, credential, model, input.stream()), recheck);
        try {
            var hydrated = OpenAiResponsesMedia.hydrate(input, downloads, maxRequestBytes, deadline, abort, recheck);
            recheck.run();
            if (abort.isAborted()) throw new IOException("Request aborted");
            return MEDIA_USAGE.call(media, () -> {
                if (!bridge)
                    return respond(
                            hydrated,
                            model,
                            new MediaProvider(base, wire, secret, recheck),
                            abort,
                            key,
                            credential,
                            deadline,
                            ids,
                            null);
                if (cloudBridge != null)
                    return invokeNative(
                            cloudBridge,
                            OpenAiResponsesChatBridge.request(hydrated, acceptsEffort),
                            null,
                            model,
                            base,
                            secret,
                            abort,
                            key,
                            credential,
                            deadline,
                            recheck,
                            hydrated);
                if (AzureOpenAi.ADAPTER.equals(wire))
                    return invokeAzure(
                            OpenAiResponsesChatBridge.request(hydrated, acceptsEffort),
                            null,
                            model,
                            base,
                            secret,
                            abort,
                            key,
                            credential,
                            deadline,
                            false,
                            recheck,
                            hydrated);
                return respondFromChat(
                        hydrated,
                        model,
                        base,
                        secret,
                        abort,
                        key,
                        credential,
                        deadline,
                        anthropic,
                        acceptsEffort,
                        null);
            });
        } catch (LlmProviderAccountStore.Unavailable stale) {
            if (media.claimed) throw stale;
            throw settleBeforeAccountRefresh(media.attempt, abort);
        } catch (Exception failure) {
            if (!media.claimed) finishFailure(media.attempt, abort, failure, deadline);
            throw failure;
        }
    }

    GatewayResponse respondFromChat(
            OpenAiResponses.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            boolean anthropic)
            throws Exception {
        return respondFromChat(input, model, base, secret, abort, key, credential, deadline, anthropic, false, null);
    }

    GatewayResponse respondFromChat(
            OpenAiResponses.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            boolean anthropic,
            boolean acceptsEffort,
            LlmCallerStore.Recheck beforeSend)
            throws Exception {
        var chat = OpenAiResponsesChatBridge.request(input, acceptsEffort);
        var target = endpoint(base, anthropic ? "messages" : "chat/completions");
        var outbound = anthropic ? chat : LlmInstructionHistory.translatedChat(chat, target);
        var request = upstreamRequest(
                target,
                chatPayload(outbound, model, target, anthropic, input.stream() && !anthropic),
                secret,
                input.stream(),
                deadline,
                anthropic);
        var mediaUsage = MEDIA_USAGE.current();
        if (mediaUsage != null) mediaUsage.recheck.run();
        var usage = begin(key, credential, model, input.stream());
        verifyBeforeSend(beforeSend, usage, abort);
        return completeResponsesFromChat(input, chat, model, request, abort, deadline, anthropic, false, usage);
    }

    private GatewayResponse completeResponsesFromChat(
            OpenAiResponses.Request input,
            ObjectNode chat,
            LlmRegistry.Model model,
            ApacheLlmTransport.Request request,
            RequestAbortSignal abort,
            long deadline,
            boolean anthropic,
            boolean azure,
            LlmUsageAttempt usage)
            throws IOException, InterruptedException {
        var tools = OpenAiTools.selection(chat);
        if (usage != null && input.stream() && !anthropic) usage.expectChat(chat, model.providerModel(), azure);
        if (input.stream())
            return streams.openResponsesFromChat(
                    request,
                    model.name(),
                    input,
                    streamTools(tools, anthropic, azure),
                    abort,
                    usage,
                    deadline,
                    anthropic,
                    azure);
        try {
            var result = buffered(
                    request, abort, model.name(), remaining(deadline), tools, anthropic, azure, usage, null, false, 1);
            return bridgeResponse(input, chat, model, result, usage, !anthropic, azure);
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e);
            throw e;
        }
    }

    private GatewayResponse bridgeResponse(
            OpenAiResponses.Request input,
            ObjectNode chat,
            LlmRegistry.Model model,
            ObjectNode result,
            LlmUsageAttempt usage,
            boolean estimateUsage,
            boolean azure) {
        var output = OpenAiResponsesChatBridge.response(result, model.name(), input);
        var response = OpenAiApi.json(200, output.body());
        if (response.body().length > maxResponseBytes) throw Failure.provider();
        if (usage != null) {
            if (!output.body().path("output").isEmpty()) usage.content();
            var counts = output.counts();
            if (counts == null && estimateUsage) {
                usage.expectChat(chat, model.providerModel(), azure);
                usage.observedChat(result.path("choices").path(0).path("message"));
            }
            usage.finish(SUCCESS, LlmHeadroomEstimates.metered(counts), null);
        }
        return response;
    }

    GatewayResponse respond(
            OpenAiResponses.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            OpenAiResponses.NativeIds ids)
            throws Exception {
        return respond(
                input,
                model,
                new MediaProvider(base, "openai", secret, null),
                abort,
                key,
                credential,
                deadline,
                ids,
                null);
    }

    GatewayResponse respond(
            OpenAiResponses.Request input,
            LlmRegistry.Model model,
            MediaProvider provider,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            OpenAiResponses.NativeIds ids,
            LlmCallerStore.Recheck beforeSend)
            throws Exception {
        var upstream = OpenAiChatJson.JSON.createObjectNode().setAll(input.body());
        upstream.put("model", model.providerModel());
        if (ids.upstreamPrevious() != null) upstream.put("previous_response_id", ids.upstreamPrevious());
        var body = payload(model.requestParameters().responses(upstream));
        ApacheLlmTransport.Request request;
        LlmUsageAttempt usage;
        if (provider.azure()) {
            var target = AzureOpenAi.responsesEndpoint(provider.base());
            remaining(deadline);
            usage = begin(key, credential, model, input.stream());
            try {
                var authorization = azure.authorizeResource(provider.secret(), remaining(deadline), abort);
                var headers = new HashMap<>(authorization.headers());
                headers.put("Accept", input.stream() ? "text/event-stream" : "application/json");
                request = new ApacheLlmTransport.Request(target, headers, body);
            } catch (Exception failure) {
                finishFailure(usage, abort, failure, deadline);
                throw failure;
            }
            verifyBeforeSend(provider.recheck(), usage, abort);
        } else {
            request = upstreamRequest(
                    endpoint(provider.base(), "responses"), body, provider.secret(), input.stream(), deadline);
            var mediaUsage = MEDIA_USAGE.current();
            if (mediaUsage != null) mediaUsage.recheck.run();
            usage = begin(key, credential, model, input.stream());
        }
        verifyBeforeSend(beforeSend, usage, abort);
        if (input.stream()) return streams.openResponses(request, model.name(), input, abort, usage, deadline, ids);
        try {
            var response = boundedResponse(request, abort, remaining(deadline), usage);
            ids.checkStatus(response.statusCode());
            checkStatus(response.statusCode(), response.headers(), response.body());
            var types = response.headers().allValues("content-type");
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
            var result = OpenAiResponses.response(
                    LlmHeadroomEstimates.complete(
                            LlmHeadroomTranscript.Wire.RESPONSES, request.body(), response.body(), false),
                    model.name(),
                    input);
            result.body().put("id", ids.expose().apply(result.body().path("id").textValue()));
            var output = OpenAiApi.json(200, result.body());
            if (output.body().length > maxResponseBytes) throw Failure.provider();
            if (usage != null) {
                if (result.hasAnswerContent()) usage.content();
                usage.finish(SUCCESS, LlmHeadroomEstimates.metered(result.counts()), null);
            }
            return output;
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e);
            throw e;
        }
    }

    private static void verifyBeforeSend(
            LlmCallerStore.Recheck beforeSend, LlmUsageAttempt usage, RequestAbortSignal abort) throws Exception {
        if (beforeSend == null) return;
        try {
            beforeSend.run();
        } catch (LlmProviderAccountStore.Unavailable stale) {
            if (usage == null) throw stale;
            throw settleBeforeAccountRefresh(usage, abort);
        } catch (Exception failure) {
            finishFailure(usage, abort, failure);
            throw failure;
        }
    }

    private static AccountUnavailableAfterAdmission settleBeforeAccountRefresh(
            LlmUsageAttempt usage, RequestAbortSignal abort) {
        usage.finishBeforeRetry(abort.isAborted() ? CLIENT_CLOSED : UPSTREAM_ERROR, true);
        return new AccountUnavailableAfterAdmission();
    }

    GatewayResponse completeText(
            OpenAiTextCompletions.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws IOException, InterruptedException {
        var request = upstreamRequest(
                endpoint(base, "completions"),
                payload(modelPayload(input.body(), model)),
                secret,
                input.stream(),
                deadline);
        var usage = begin(key, credential, model, input.stream());
        if (input.stream()) return streams.openText(request, model.name(), input, abort, usage, deadline);
        try {
            var response = boundedResponse(request, abort, remaining(deadline), usage);
            checkStatus(response.statusCode(), response.headers(), response.body());
            var types = response.headers().allValues("content-type");
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
            var result = OpenAiTextCompletions.response(response.body(), model.name(), input);
            var output = OpenAiApi.json(200, result);
            if (output.body().length > maxResponseBytes) throw Failure.provider();
            if (usage != null) {
                for (var choice : result.path("choices")) {
                    if (!choice.get("text").textValue().isEmpty()) {
                        usage.content();
                        break;
                    }
                }
                usage.finish(SUCCESS, OpenAiChatJson.reported(result.get("usage")), null);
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
        var request = upstreamRequest(
                endpoint(base, "embeddings"), payload(modelPayload(input.body(), model)), secret, false, deadline);
        return embed(input, model, request, abort, deadline, begin(key, credential, model, false));
    }

    GatewayResponse embedGoogle(
            OpenAiEmbeddings.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            LlmCallerStore.Recheck beforeSend)
            throws Exception {
        var request = GoogleGemini.prepareEmbeddings(input, model.providerModel(), base, secret);
        var usage = begin(key, credential, model, false);
        try {
            beforeSend.run();
        } catch (Exception failure) {
            finishFailure(usage, abort, failure, deadline);
            throw failure;
        }
        return embed(input, model, request, abort, deadline, usage, true);
    }

    private GatewayResponse embed(
            OpenAiEmbeddings.Request input,
            LlmRegistry.Model model,
            ApacheLlmTransport.Request request,
            RequestAbortSignal abort,
            long deadline,
            LlmUsageAttempt usage)
            throws IOException, InterruptedException {
        return embed(input, model, request, abort, deadline, usage, false);
    }

    private GatewayResponse embed(
            OpenAiEmbeddings.Request input,
            LlmRegistry.Model model,
            ApacheLlmTransport.Request request,
            RequestAbortSignal abort,
            long deadline,
            LlmUsageAttempt usage,
            boolean google)
            throws IOException, InterruptedException {
        try {
            var upstreamResponse = boundedResponse(request, abort, remaining(deadline), usage);
            checkStatus(upstreamResponse.statusCode(), upstreamResponse.headers(), upstreamResponse.body());
            var types = upstreamResponse.headers().allValues("content-type");
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
            var result = OpenAiEmbeddings.response(
                    OpenAiChatJson.object(upstreamResponse.body()), model.name(), input, google);
            var estimate = google && !result.has("usage") ? LlmUsageEstimator.embedding(input) : null;
            if (estimate != null) {
                result.putObject("usage").put("prompt_tokens", estimate.input()).put("total_tokens", estimate.total());
                if (usage != null) {
                    usage.content();
                    usage.finish(SUCCESS, estimate, null);
                }
            } else {
                finishEmbedding(result, usage);
            }
            return OpenAiApi.json(200, result);
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e, deadline);
            throw e;
        }
    }

    private static void finishEmbedding(ObjectNode result, LlmUsageAttempt usage) {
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
    }

    GatewayResponse speech(
            OpenAiSpeech.Request input,
            LlmRegistry.Model model,
            MediaProvider provider,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws Exception {
        URI target = provider.endpoint(model, "audio/speech");
        byte[] body = payload(modelPayload(input.body(), model));
        var request = new ApacheLlmTransport.Request(
                target,
                Map.of(
                        "Accept",
                        input.format().mediaType() + ", application/octet-stream",
                        "Accept-Encoding",
                        "identity"),
                body);
        var attempt = prepareMedia(request, provider, model, abort, key, credential, true, deadline);
        return streams.openSpeech(attempt.request(), input.format(), abort, attempt.usage(), deadline);
    }

    GatewayResponse uploadAudio(
            OpenAiAudioUpload.Request input,
            LlmRegistry.Model model,
            MediaProvider provider,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws Exception {
        var request = input.upstream(provider.endpoint(model, input.operation().path()), model.providerModel());
        var attempt = prepareMedia(request, provider, model, abort, key, credential, input.stream(), deadline);
        var usage = attempt.usage();
        if (input.stream())
            return streams.openTranscription(attempt.request(), input, abort, usage, deadline, meterDuration);
        try {
            var upstream = boundedResponse(attempt.request(), abort, remaining(deadline), usage);
            checkStatus(upstream.statusCode(), upstream.headers(), upstream.body());
            var result = input.response(upstream, meterDuration);
            if (result.response().body().length > maxResponseBytes) throw Failure.provider();
            if (usage != null) {
                usage.content();
                if (result.audioDurationMillis() != null) usage.finishAudio(SUCCESS, result.audioDurationMillis());
                else usage.finish(SUCCESS, result.counts(), null);
            }
            return result.response();
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e);
            throw e;
        }
    }

    GatewayResponse generateImage(
            OpenAiImageGeneration.Request input,
            LlmRegistry.Model model,
            MediaProvider provider,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws Exception {
        var body = modelPayload(input.body(), model);
        if (provider.deploymentImage()) body.remove("model");
        var request = new ApacheLlmTransport.Request(
                provider.endpoint(model, "images/generations"), Map.of("Accept", "application/json"), payload(body));
        var attempt = prepareMedia(request, provider, model, abort, key, credential, false, deadline);
        return bufferedJsonResponse(
                attempt.request(),
                bytes -> OpenAiImageGeneration.response(bytes, input),
                abort,
                deadline,
                attempt.usage());
    }

    GatewayResponse editImage(
            OpenAiImageEdit.Request input,
            LlmRegistry.Model model,
            MediaProvider provider,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws Exception {
        var request = input.upstream(
                provider.endpoint(model, "images/edits"), provider.deploymentImage() ? null : model.providerModel());
        var attempt = prepareMedia(request, provider, model, abort, key, credential, false, deadline);
        return bufferedJsonResponse(attempt.request(), input::response, abort, deadline, attempt.usage());
    }

    record MediaProvider(URI base, String adapter, String secret, LlmCallerStore.Recheck recheck) {
        boolean azure() {
            return AzureOpenAi.ADAPTER.equals(adapter);
        }

        boolean deploymentImage() {
            return azure() && !"v1".equals(AzureOpenAi.version(base));
        }

        URI endpoint(LlmRegistry.Model model, String operation) {
            return azure()
                    ? AzureOpenAi.mediaEndpoint(base, model.providerModel(), operation)
                    : OpenAiChatAdapter.endpoint(base, operation);
        }

        @Override
        public String toString() {
            return "LLM media provider";
        }
    }

    private record MediaAttempt(ApacheLlmTransport.Request request, LlmUsageAttempt usage) {}

    private MediaAttempt prepareMedia(
            ApacheLlmTransport.Request request,
            MediaProvider provider,
            LlmRegistry.Model model,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            boolean streaming,
            long deadline)
            throws Exception {
        var headers = new HashMap<>(request.headers());
        if (!provider.azure()) {
            String secret = provider.secret();
            if (secret == null || secret.isEmpty() || !secret.chars().allMatch(c -> c >= 33 && c <= 126))
                throw Failure.provider();
            headers.put("Authorization", "Bearer " + secret);
        }
        remaining(deadline);
        var usage = begin(key, credential, model, streaming);
        try {
            if (provider.azure()) {
                var authorization = azure.authorize(provider.base(), provider.secret(), remaining(deadline), abort);
                if (authorization.exchanged()) provider.recheck().run();
                headers.putAll(authorization.headers());
            }
            remaining(deadline);
            if (abort.isAborted()) throw new IOException("Request aborted");
            return new MediaAttempt(
                    new ApacheLlmTransport.Request(request.target(), headers, request.body(), request.contentType()),
                    usage);
        } catch (Exception failure) {
            finishFailure(usage, abort, failure, deadline);
            throw failure;
        }
    }

    interface JsonResult {
        ObjectNode body();

        LlmUsageStore.Counts counts();
    }

    private GatewayResponse bufferedJsonResponse(
            ApacheLlmTransport.Request request,
            java.util.function.Function<byte[], ? extends JsonResult> decode,
            LlmRegistry.Model model,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws IOException, InterruptedException {
        return bufferedJsonResponse(request, decode, abort, deadline, begin(key, credential, model, false));
    }

    private GatewayResponse bufferedJsonResponse(
            ApacheLlmTransport.Request request,
            java.util.function.Function<byte[], ? extends JsonResult> decode,
            RequestAbortSignal abort,
            long deadline,
            LlmUsageAttempt usage)
            throws IOException, InterruptedException {
        try {
            var upstream = boundedResponse(request, abort, remaining(deadline), usage);
            checkStatus(upstream.statusCode(), upstream.headers(), upstream.body());
            var types = upstream.headers().allValues("content-type");
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
            var result = decode.apply(upstream.body());
            var response = OpenAiApi.json(200, result.body());
            if (response.body().length > maxResponseBytes) throw Failure.provider();
            if (usage != null) {
                usage.content();
                usage.finish(SUCCESS, result.counts(), null);
            }
            return response;
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e, deadline);
            throw e;
        }
    }

    GatewayResponse rerank(
            OpenAiRerank.Request input,
            LlmRegistry.Model model,
            URI base,
            String wire,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            LlmCallerStore.Recheck beforeSend)
            throws Exception {
        if (!input.supportedBy(wire))
            throw Failure.invalid(input.nativeOption(), "The target does not support this rerank option.");
        var body = modelPayload(input.body(), model);
        if (OpenAiRerank.JINA.equals(wire) && !body.has("return_documents")) body.put("return_documents", false);
        var request = "bedrock".equals(wire)
                ? bedrock.prepareRerank(input, model, base, secret, deadline, abort)
                : upstreamRequest(OpenAiRerank.endpoint(base, wire), payload(body), secret, false, deadline);
        if (request.body().length > maxRequestBytes) throw Failure.tooLarge();
        var usage = begin(key, credential, model, false);
        verifyBeforeSend(beforeSend, usage, abort);
        return bufferedJsonResponse(
                request, bytes -> OpenAiRerank.response(bytes, model.name(), input), abort, deadline, usage);
    }

    GatewayResponse invokeSystemOne(
            OpenAiDecisions.Request input,
            LlmRegistry.Model model,
            String wire,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            LlmCallerStore.Recheck beforeSend)
            throws Exception {
        URI target = SystemOne.endpoint(wire, base);
        byte[] payload = payload(SystemOne.request(input, model.providerModel()));
        remaining(deadline);
        var usage = begin(key, credential, model, false);
        ApacheLlmTransport.Request request;
        try {
            if (AzureOpenAi.ADAPTER.equals(wire)) {
                var authorization = azure.authorizeResource(secret, remaining(deadline), abort);
                var headers = new java.util.HashMap<>(authorization.headers());
                headers.put("Accept", "application/json");
                request = new ApacheLlmTransport.Request(target, headers, payload);
            } else {
                LlmNativeClassifier.validateKey(secret);
                request = upstreamRequest(target, payload, secret, false, deadline);
            }
        } catch (Exception e) {
            finishFailure(usage, abort, e, deadline);
            throw e;
        }
        verifyBeforeSend(beforeSend, usage, abort);
        return bufferedJsonResponse(
                request, bytes -> SystemOne.response(bytes, model.name(), input), abort, deadline, usage);
    }

    GatewayResponse decide(
            OpenAiDecisions.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws IOException, InterruptedException {
        var request = upstreamRequest(
                endpoint(base, "decisions"), payload(modelPayload(input.body(), model)), secret, false, deadline);
        return bufferedJsonResponse(
                request,
                bytes -> OpenAiDecisions.response(bytes, model.name(), input),
                model,
                abort,
                key,
                credential,
                deadline);
    }

    GatewayResponse classify(
            LlmNativeClassifier.Input input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws IOException, InterruptedException {
        var request = LlmNativeClassifier.prepare(input, model, base, secret);
        if (request.body().length > maxRequestBytes) throw Failure.tooLarge();
        return bufferedJsonResponse(
                request,
                bytes -> LlmNativeClassifier.response(input.backend(), bytes),
                model,
                abort,
                key,
                credential,
                deadline);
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
        var request = upstreamRequest(
                endpoint(base, input.options().endpoint("messages")),
                payload(model.requestParameters().messages(AnthropicPromptCache.apply(upstream, model))),
                secret,
                input.stream(),
                deadline,
                true,
                input.options().beta());
        return relayMessages(
                input, model, request, abort, deadline, begin(key, credential, model, input.stream()), false);
    }

    GatewayResponse messagesOnCloud(
            AnthropicMessages.Request input,
            boolean count,
            boolean aws,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            LlmCallerStore.Recheck recheck,
            UpstreamTargetPolicy targets)
            throws Exception {
        var usage = count ? beginCount(key, credential, model) : begin(key, credential, model, input.stream());
        ApacheLlmTransport.Request request;
        try {
            request = aws
                    ? bedrock.prepareAnthropic(input, count, model, base, secret, deadline, abort)
                    : vertex.prepareAnthropic(input, count, model, base, secret, http, deadline, abort, recheck);
            if (request.body().length > maxRequestBytes) throw Failure.tooLarge();
            recheck.run();
            remaining(deadline);
            if (abort.isAborted()) throw new IOException("Request aborted");
        } catch (Exception e) {
            finishFailure(usage, abort, e, deadline);
            throw e;
        }
        if (!count) return relayMessages(input, model, request, abort, deadline, usage, aws);
        if (!aws) return relayCount(request, abort, deadline, usage);
        try {
            var response = boundedResponse(request, abort, remaining(deadline), usage);
            if (response.statusCode() == 400 || response.statusCode() == 404) {
                var fallback = bedrock.prepareMantleCount(input, model, base, secret, deadline, abort, targets);
                if (fallback != null) {
                    if (fallback.body().length > maxRequestBytes) throw Failure.tooLarge();
                    recheck.run();
                    response = boundedResponse(fallback, abort, remaining(deadline), usage);
                    return finishCount(response, usage, "input_tokens");
                }
            }
            return finishCount(response, usage, "inputTokens");
        } catch (Exception e) {
            finishFailure(usage, abort, e);
            throw e;
        }
    }

    private GatewayResponse relayMessages(
            AnthropicMessages.Request input,
            LlmRegistry.Model model,
            ApacheLlmTransport.Request request,
            RequestAbortSignal abort,
            long deadline,
            LlmUsageAttempt usage,
            boolean aws)
            throws IOException, InterruptedException {
        if (input.stream())
            return streams.openMessages(
                    request,
                    model.name(),
                    input.outputTools(),
                    abort,
                    usage,
                    deadline,
                    input.options().enabled(),
                    aws);
        try {
            var response = boundedResponse(request, abort, remaining(deadline), usage);
            checkStatus(response.statusCode(), response.headers(), response.body());
            var types = response.headers().allValues("content-type");
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
            var body = AnthropicMessages.message(
                    OpenAiChatJson.object(LlmHeadroomEstimates.complete(
                            LlmHeadroomTranscript.Wire.MESSAGES, request.body(), response.body(), false)),
                    model.name());
            if (!AnthropicMessages.stopReason(body.path("stop_reason"))) throw Failure.provider();
            var toolIds = new java.util.HashSet<String>();
            boolean hasContent = false;
            for (var block : body.path("content")) {
                if (input.options().enabled() && AnthropicRequestOptions.thinkingBlock(block)) continue;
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
                usage.finish(SUCCESS, LlmHeadroomEstimates.metered(counts), null);
            }
            return result;
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e);
            throw e;
        }
    }

    GatewayResponse countTokens(
            AnthropicMessages.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline)
            throws IOException, InterruptedException {
        var upstream =
                OpenAiChatJson.JSON.createObjectNode().setAll(input.body()).put("model", model.providerModel());
        var request = upstreamRequest(
                endpoint(base, input.options().endpoint("messages/count_tokens")),
                payload(upstream),
                secret,
                false,
                deadline,
                true,
                input.options().beta());
        return relayCount(request, abort, deadline, beginCount(key, credential, model));
    }

    private LlmUsageAttempt beginCount(LlmUsageStore.Key key, String credential, LlmRegistry.Model model) {
        return usageStore == null
                ? null
                : LlmUsageAttempt.beginCount(usageStore, key, credential, model, timeout.toMillis() + 1000L, metrics);
    }

    private GatewayResponse relayCount(
            ApacheLlmTransport.Request request, RequestAbortSignal abort, long deadline, LlmUsageAttempt usage)
            throws IOException, InterruptedException {
        try {
            return finishCount(boundedResponse(request, abort, remaining(deadline), usage), usage, "input_tokens");
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e);
            throw e;
        }
    }

    private static GatewayResponse finishCount(
            ApacheLlmTransport.Response response, LlmUsageAttempt usage, String field) throws HttpTimeoutException {
        checkStatus(response.statusCode(), response.headers(), response.body());
        var types = response.headers().allValues("content-type");
        if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
        var result = OpenAiApi.json(200, AnthropicMessages.countResponse(response.body(), field));
        if (usage != null) usage.finish(SUCCESS, null, null);
        return result;
    }

    int maxResponseBytes() {
        return maxResponseBytes;
    }

    LlmPassthrough passthrough(
            LlmCallerAccess callers, int maxUploadBytes, TelemetryTracer telemetry, LlmChatGuardrails guardrails) {
        return new LlmPassthrough(
                callers, streams, timeout, maxUploadBytes, usageStore, metrics, telemetry, guardrails);
    }

    OpenAiVideoJobs videoJobs(
            LlmCallerAccess callers,
            LlmJobStore jobs,
            int maxUploadBytes,
            UpstreamTargetPolicy targets,
            TelemetryTracer telemetry) {
        return new OpenAiVideoJobs(
                callers,
                jobs,
                http,
                streams,
                timeout,
                maxUploadBytes,
                maxResponseBytes,
                usageStore,
                metrics,
                targets,
                telemetry);
    }

    OpenAiJobs jobs(LlmCallerAccess callers, LlmFileStore files, LlmJobStore store, LlmRegistry.Capability capability) {
        return new OpenAiJobs(
                callers, files, store, capability, http, azure, timeout, maxRequestBytes, maxResponseBytes);
    }

    OpenAiFiles files(LlmCallerAccess callers, LlmFileStore store, int maxUploadBytes) {
        return new OpenAiFiles(callers, store, http, timeout, maxUploadBytes, maxResponseBytes, streams, azure);
    }

    record BackgroundResponse(int status, boolean valid) {}

    BackgroundResponse backgroundProbe(
            LlmRegistry.Model model, URI base, String secret, LlmHealthPolicy.Background check)
            throws IOException, InterruptedException {
        var requestedBudget = Duration.ofSeconds(check.timeoutSeconds());
        var budget = requestedBudget.compareTo(timeout) < 0 ? requestedBudget : timeout;
        long deadline = System.nanoTime() + budget.toNanos();
        var target = endpoint(base, "chat/completions");
        String tokenField =
                "api.openai.com".equalsIgnoreCase(target.getHost()) ? "max_completion_tokens" : "max_tokens";
        var body = OpenAiChatJson.JSON
                .createObjectNode()
                .put("model", model.name())
                .put(tokenField, check.maxTokens());
        body.putArray("messages").addObject().put("role", "user").put("content", check.prompt());
        var request = upstreamRequest(target, chatPayload(body, model, target, false, false), secret, false, deadline);
        var result =
                http.send(request, remaining(deadline), Math.min(maxResponseBytes, 64 * 1024), RequestAbortSignal.NONE);
        if (result.statusCode() >= 200 && result.statusCode() < 300) {
            try {
                OpenAiChatJson.response(result.body(), model.name(), null);
                return new BackgroundResponse(result.statusCode(), true);
            } catch (Failure invalid) {
                return new BackgroundResponse(result.statusCode(), false);
            }
        }
        return new BackgroundResponse(result.statusCode(), false);
    }

    static URI endpoint(URI base, String path) {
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
        return upstreamRequest(target, payload, secret, streaming, deadline, anthropic, null);
    }

    private ApacheLlmTransport.Request upstreamRequest(
            URI target, byte[] payload, String secret, boolean streaming, long deadline, boolean anthropic, String beta)
            throws HttpTimeoutException {
        if (secret == null || secret.isEmpty() || !secret.chars().allMatch(c -> c >= 33 && c <= 126))
            throw Failure.provider();
        remaining(deadline);
        String accept = streaming ? "text/event-stream" : "application/json";
        if (!anthropic)
            return new ApacheLlmTransport.Request(
                    target, Map.of("Accept", accept, "Authorization", "Bearer " + secret), payload);
        var headers = new java.util.HashMap<>(
                Map.of("Accept", accept, "x-api-key", secret, "anthropic-version", AnthropicMessages.VERSION));
        if (beta != null) headers.put("anthropic-beta", beta);
        return new ApacheLlmTransport.Request(target, headers, payload);
    }

    private ApacheLlmTransport.Response boundedResponse(
            ApacheLlmTransport.Request request, RequestAbortSignal abort, Duration budget, LlmUsageAttempt usage)
            throws IOException, InterruptedException {
        try {
            if (abort.isAborted()) throw new IOException("Request aborted");
            if (usage != null) usage.dispatched();
            LlmHealthAttempt.dispatched();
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

    private static void finishFailure(LlmUsageAttempt usage, RequestAbortSignal abort, Exception e, long deadline) {
        // A stage deadline can interrupt the worker before the transport reports its own timeout.
        Exception outcome = e instanceof InterruptedException && deadline - System.nanoTime() <= 0
                ? new HttpTimeoutException("Model request timed out")
                : e;
        finishFailure(usage, abort, outcome);
    }

    private static void finishFailure(LlmUsageAttempt usage, RequestAbortSignal abort, Exception e) {
        if (usage == null) return;
        var outcome = abort.isAborted() ? CLIENT_CLOSED : e instanceof HttpTimeoutException ? TIMEOUT : UPSTREAM_ERROR;
        if (OpenAiApi.safeToRetry(e)) usage.finishBeforeRetry(outcome, OpenAiApi.refundableRejection(e));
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
        boolean streaming = body.path("stream").asBoolean(false);
        var target = endpoint(base, anthropic ? "messages" : "chat/completions");
        var outbound = messagesOutput ? LlmInstructionHistory.translatedChat(body, target) : body;
        var request = upstreamRequest(
                target,
                chatPayload(outbound, model, target, anthropic, streaming && !anthropic),
                secret,
                streaming,
                deadline,
                anthropic);
        return complete(
                body,
                model,
                request,
                abort,
                deadline,
                anthropic,
                messagesOutput,
                false,
                begin(key, credential, model, streaming));
    }

    private LlmUsageAttempt begin(
            LlmUsageStore.Key key, String credential, LlmRegistry.Model model, boolean streaming) {
        var media = MEDIA_USAGE.current();
        if (media != null) {
            if (media.claimed || !media.key.equals(key))
                throw new IllegalStateException("Invalid remote media admission");
            media.claimed = true;
            return media.attempt;
        }
        return usageStore == null
                ? null
                : LlmUsageAttempt.begin(
                        usageStore, key, credential, model, streaming, timeout.toMillis() + 1000L, metrics);
    }

    GatewayResponse invokeGoogleGemini(
            GeminiGenerateContent.Request input,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            LlmCallerStore.Recheck recheck)
            throws Exception {
        var request = GoogleGemini.prepare(input, model.providerModel(), base, secret);
        remaining(deadline);
        var usage = begin(key, credential, model, input.stream());
        try {
            recheck.run();
            remaining(deadline);
            if (abort.isAborted()) throw new IOException("Request aborted");
        } catch (Exception e) {
            finishFailure(usage, abort, e, deadline);
            throw e;
        }
        if (input.stream()) return streams.openGoogleGemini(request, abort, usage, deadline);
        try {
            var upstream = boundedResponse(request, abort, remaining(deadline), usage);
            checkStatus(upstream.statusCode(), upstream.headers(), upstream.body());
            var types = upstream.headers().allValues("content-type");
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
            var counts = GoogleGemini.response(upstream.body(), usage);
            if (usage != null) usage.finish(SUCCESS, counts, null);
            return GatewayResponse.of(200, "application/json", upstream.body()).withNoStore();
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e, deadline);
            throw e;
        }
    }

    NativeLlmProvider nativeProvider(String adapter) {
        return switch (adapter) {
            case "bedrock" -> bedrock;
            case "vertex" -> vertex;
            default -> null;
        };
    }

    GatewayResponse invokeNative(
            NativeLlmProvider provider,
            ObjectNode body,
            OpenAiEmbeddings.Request embeddings,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            LlmCallerStore.Recheck recheck)
            throws Exception {
        return invokeNative(
                provider, body, embeddings, model, base, secret, abort, key, credential, deadline, recheck, null);
    }

    GatewayResponse invokeNative(
            NativeLlmProvider provider,
            ObjectNode body,
            OpenAiEmbeddings.Request embeddings,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            LlmCallerStore.Recheck recheck,
            OpenAiResponses.Request responses)
            throws Exception {
        boolean streaming = embeddings == null && body.path("stream").asBoolean(false);
        boolean vertexClaude = provider instanceof VertexLlm && VertexLlm.claudeModel(model.providerModel());
        if ((vertexClaude && responses != null) || !provider.supportsRequest(body, embeddings, model.providerModel()))
            throw Failure.invalid("model", "The configured provider does not support this request.");
        remaining(deadline);
        var usage = begin(key, credential, model, streaming);
        ApacheLlmTransport.Request request;
        try {
            request = provider.prepare(body, embeddings, model, base, secret, http, deadline, abort, recheck);
            if (request.body().length > maxRequestBytes) throw Failure.tooLarge();
            recheck.run();
            remaining(deadline);
            if (abort.isAborted()) throw new IOException("Request aborted");
        } catch (Exception e) {
            finishFailure(usage, abort, e, deadline);
            throw e;
        }
        if (streaming) {
            var tools = OpenAiTools.selection(body);
            if (responses != null)
                return streams.openResponsesFromNative(
                        request,
                        model.name(),
                        responses,
                        tools,
                        abort,
                        usage,
                        deadline,
                        provider,
                        model.providerModel());
            boolean includeUsage =
                    body.path("stream_options").path("include_usage").asBoolean(false);
            if (vertexClaude)
                return streams.open(request, model.name(), includeUsage, abort, usage, deadline, tools, true, false);
            return streams.openNative(
                    request,
                    model.name(),
                    includeUsage,
                    abort,
                    usage,
                    deadline,
                    tools,
                    provider,
                    model.providerModel());
        }
        try {
            var upstream = boundedResponse(request, abort, remaining(deadline), usage);
            checkStatus(upstream.statusCode(), upstream.headers(), upstream.body());
            var types = upstream.headers().allValues("content-type");
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
            if (embeddings != null) {
                var result = OpenAiEmbeddings.response(
                        provider.embeddingsResponse(upstream.body(), embeddings, model.providerModel()),
                        model.name(),
                        embeddings);
                var response = OpenAiApi.json(200, result);
                if (response.body().length > maxResponseBytes) throw Failure.provider();
                finishEmbedding(result, usage);
                return response;
            }
            var tools = OpenAiTools.selection(body);
            var wire = vertexClaude
                            || provider instanceof BedrockLlm
                                    && LlmStructuredOutput.bufferedClaude(body, model.providerModel())
                    ? AnthropicChat.response(upstream.body(), tools.legacy())
                    : provider.chatResponse(upstream.body(), tools.legacy());
            var result = OpenAiChatJson.response(wire, model.name(), tools);
            if (responses != null) return bridgeResponse(responses, body, model, result, usage, false, false);
            var response = OpenAiApi.json(200, result);
            if (response.body().length > maxResponseBytes) throw Failure.provider();
            if (usage != null) {
                if (OpenAiChatJson.hasContent(result.path("choices").path(0).path("message"))) usage.content();
                usage.finish(SUCCESS, OpenAiChatJson.reported(result.get("usage")), null);
            }
            return response;
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e, deadline);
            throw e;
        }
    }

    GatewayResponse invokeAzure(
            ObjectNode body,
            OpenAiEmbeddings.Request embeddings,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            boolean messagesOutput,
            LlmCallerStore.Recheck afterExchange)
            throws Exception {
        return invokeAzure(
                body,
                embeddings,
                model,
                base,
                secret,
                abort,
                key,
                credential,
                deadline,
                messagesOutput,
                afterExchange,
                null);
    }

    GatewayResponse invokeAzure(
            ObjectNode body,
            OpenAiEmbeddings.Request embeddings,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            boolean messagesOutput,
            LlmCallerStore.Recheck afterExchange,
            OpenAiResponses.Request responses)
            throws Exception {
        boolean streaming = embeddings == null && body.path("stream").asBoolean(false);
        var target = AzureOpenAi.endpoint(
                base, model.providerModel(), embeddings == null ? "chat/completions" : "embeddings");
        var outbound = embeddings == null
                        && (messagesOutput || responses != null)
                        && LlmInstructionPolicy.current() != LlmInstructionPolicy.LEGACY
                ? LlmInstructionHistory.translatedChat(body, target)
                : body;
        byte[] payload = embeddings == null
                ? chatPayload(outbound, model, target, false, streaming && AzureOpenAi.supportsStreamUsage(base, body))
                : payload(modelPayload(embeddings.body(), model));
        remaining(deadline);
        var usage = begin(key, credential, model, streaming);
        ApacheLlmTransport.Request request;
        try {
            var authorization = azure.authorize(base, secret, remaining(deadline), abort);
            if (authorization.exchanged() || MEDIA_USAGE.current() != null) afterExchange.run();
            remaining(deadline);
            if (abort.isAborted()) throw new IOException("Request aborted");
            var headers = new java.util.HashMap<>(authorization.headers());
            headers.put("Accept", streaming ? "text/event-stream" : "application/json");
            request = new ApacheLlmTransport.Request(target, headers, payload);
        } catch (Exception e) {
            finishFailure(usage, abort, e, deadline);
            throw e;
        }
        if (embeddings != null) return embed(embeddings, model, request, abort, deadline, usage);
        if (responses != null)
            return completeResponsesFromChat(responses, body, model, request, abort, deadline, false, true, usage);
        return complete(body, model, request, abort, deadline, false, messagesOutput, true, usage);
    }

    GatewayResponse invokeAzureCohere(
            OpenAiRerank.Request rerank,
            OpenAiEmbeddings.Request embeddings,
            LlmRegistry.Model model,
            URI base,
            String secret,
            RequestAbortSignal abort,
            LlmUsageStore.Key key,
            String credential,
            long deadline,
            LlmCallerStore.Recheck afterExchange)
            throws Exception {
        if (rerank != null && !rerank.supportedBy(AzureCohere.ADAPTER))
            throw Failure.invalid(rerank.nativeOption(), "The target does not support this rerank option.");
        var target = AzureCohere.endpoint(base, rerank == null ? "embed" : "rerank");
        var body = rerank == null
                ? AzureCohere.embeddingsRequest(embeddings, model.providerModel())
                : modelPayload(rerank.body(), model);
        byte[] payload = payload(body);
        remaining(deadline);
        var usage = begin(key, credential, model, false);
        ApacheLlmTransport.Request request;
        try {
            var authorization = azure.authorizeCohere(secret, remaining(deadline), abort);
            if (authorization.exchanged() || rerank != null) afterExchange.run();
            remaining(deadline);
            if (abort.isAborted()) throw new IOException("Request aborted");
            var headers = new java.util.HashMap<>(authorization.headers());
            headers.put("Accept", "application/json");
            request = new ApacheLlmTransport.Request(target, headers, payload);
        } catch (Exception e) {
            finishFailure(usage, abort, e, deadline);
            throw e;
        }
        return bufferedJsonResponse(
                request,
                bytes -> rerank == null
                        ? AzureCohere.embeddingsResponse(bytes, model.name(), embeddings)
                        : OpenAiRerank.response(bytes, model.name(), rerank),
                abort,
                deadline,
                usage);
    }

    private static ObjectNode modelPayload(ObjectNode body, LlmRegistry.Model model) {
        return OpenAiChatJson.JSON.createObjectNode().setAll(body).put("model", model.providerModel());
    }

    private byte[] chatPayload(
            ObjectNode body, LlmRegistry.Model model, URI target, boolean anthropic, boolean requestUsage) {
        // Preserve the caller's response preferences across attempts.
        var upstream =
                anthropic ? AnthropicChat.request(body, model.providerModel(), target) : modelPayload(body, model);
        if (requestUsage) {
            var options = upstream.putObject("stream_options").put("include_usage", true);
            var progress = body.path("stream_options").get("continuous_usage_stats");
            if (continuousUsage && progress != null) options.set("continuous_usage_stats", progress);
        } else upstream.remove("stream_options");
        return payload(model.requestParameters()
                .chat(anthropic ? AnthropicPromptCache.apply(upstream, model) : upstream, anthropic));
    }

    private GatewayResponse complete(
            ObjectNode body,
            LlmRegistry.Model model,
            ApacheLlmTransport.Request request,
            RequestAbortSignal abort,
            long deadline,
            boolean anthropic,
            boolean messagesOutput,
            boolean azure,
            LlmUsageAttempt usage)
            throws IOException, InterruptedException {
        boolean streaming = body.path("stream").asBoolean(false);
        boolean includeUsage = body.path("stream_options").path("include_usage").asBoolean(false);
        var tools = OpenAiTools.selection(body);
        var format = body.path("audio").path("format");
        String audioFormat = format.isTextual() ? format.textValue() : null;
        boolean logprobs = !anthropic && !messagesOutput && OpenAiChatLogprobs.requested(body);
        if (usage != null && streaming && !anthropic && audioFormat == null)
            usage.expectChat(body, model.providerModel(), azure);
        if (streaming) {
            tools = streamTools(tools, anthropic, azure);
            return messagesOutput
                    ? streams.openMessagesFromChat(request, model.name(), tools, abort, usage, deadline, azure)
                    : streams.open(
                            request,
                            model.name(),
                            includeUsage,
                            abort,
                            usage,
                            deadline,
                            tools,
                            anthropic,
                            azure,
                            audioFormat != null,
                            logprobs,
                            body.path("n").asInt(1));
        }
        try {
            var result = buffered(
                    request,
                    abort,
                    model.name(),
                    remaining(deadline),
                    tools,
                    anthropic,
                    azure,
                    usage,
                    audioFormat,
                    logprobs,
                    body.path("n").asInt(1));
            var response = OpenAiApi.json(200, messagesOutput ? OpenAiAnthropicBridge.response(result) : result);
            if ((messagesOutput || audioFormat != null) && response.body().length > maxResponseBytes)
                throw Failure.provider();
            if (usage != null) {
                var counts = OpenAiChatJson.reported(result.get("usage"));
                boolean estimate = counts == null && !anthropic && audioFormat == null;
                if (estimate) usage.expectChat(body, model.providerModel(), azure);
                for (var choice : result.path("choices")) {
                    var msg = choice.path("message");
                    if (OpenAiChatJson.hasContent(msg)) usage.content();
                    if (estimate) usage.observedChat(msg);
                }
                usage.finish(SUCCESS, LlmHeadroomEstimates.metered(counts), null);
            }
            return response;
        } catch (IOException | InterruptedException | RuntimeException e) {
            finishFailure(usage, abort, e, deadline);
            throw e;
        }
    }

    private ObjectNode buffered(
            ApacheLlmTransport.Request request,
            RequestAbortSignal abort,
            String alias,
            Duration budget,
            OpenAiTools.Selection tools,
            boolean anthropic,
            boolean azure,
            LlmUsageAttempt usage,
            String audioFormat,
            boolean logprobs,
            int expectedChoices)
            throws IOException, InterruptedException {
        var response = boundedResponse(request, abort, budget, usage);
        checkStatus(response.statusCode(), response.headers(), response.body());
        var types = response.headers().allValues("content-type");
        if (types.size() != 1 || !JsonContentType.matches(types.getFirst())) throw Failure.provider();
        var payload = LlmHeadroomEstimates.complete(
                anthropic ? LlmHeadroomTranscript.Wire.MESSAGES : LlmHeadroomTranscript.Wire.CHAT,
                request.body(),
                response.body(),
                azure);
        return anthropic
                ? OpenAiChatJson.response(AnthropicChat.response(payload, tools.legacy()), alias, tools)
                : OpenAiChatJson.response(
                        OpenAiChatJson.object(payload), alias, tools, audioFormat, logprobs, expectedChoices);
    }

    @Override
    public void close() {
        streams.close();
    }

    static void checkStatus(int status, java.net.http.HttpHeaders headers) throws HttpTimeoutException {
        checkStatus(status, headers, null);
    }

    static void checkStatus(int status, java.net.http.HttpHeaders headers, byte[] body) throws HttpTimeoutException {
        boolean rejected = LlmRetryPolicy.providerRejection(status);
        long retryAfterMs = rejected || status >= 400 && LlmHealthAttempt.current() != null
                ? LlmRetryPolicy.retryAfterMillis(headers, java.time.Instant.now())
                : 0;
        LlmHealthAttempt.status(status, retryAfterMs);
        if (rejected)
            throw Failure.rejectedByProvider(
                    status, retryAfterMs, LlmProviderThrottle.quotaExhausted(status, headers, body));
        if (status == 408 || status == 504) throw new HttpTimeoutException("Provider timed out");
        if (status != 200) throw Failure.provider();
    }
}
