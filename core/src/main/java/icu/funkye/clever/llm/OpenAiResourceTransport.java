package icu.funkye.clever.llm;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.apache.hc.core5.http.ContentType;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** Binds a resource-scoped OpenAI or Azure request to its verified alias and provider record. */
final class OpenAiResourceTransport {
    private final LlmCallerAccess callers;
    private final AzureOpenAi azure;

    OpenAiResourceTransport(LlmCallerAccess callers, AzureOpenAi azure) {
        this.callers = callers;
        this.azure = azure;
    }

    static boolean supports(String adapter) {
        return "openai".equals(adapter) || AzureOpenAi.ADAPTER.equals(adapter);
    }

    ApacheLlmTransport.Request prepare(
            AuthService.ApiCaller caller,
            LlmRegistry.Route route,
            String method,
            String path,
            byte[] body,
            ContentType type,
            String accept,
            long deadline,
            RequestAbortSignal abort,
            LlmCallerStore.Recheck ownership)
            throws Exception {
        return callers.dispatch(caller, route, (credential, model, adapter, base, secret) -> {
            if (!route.adapter().equals(adapter) || !route.providerModel().equals(model.providerModel()))
                throw new LlmCallerAccess.Denied();
            if (ownership != null) ownership.run();
            if (abort.isAborted()) throw new IOException("Request aborted");
            var budget = remaining(deadline);
            if ("openai".equals(adapter)) return bearer(base, path, secret, method, body, type, accept);
            if (!AzureOpenAi.ADAPTER.equals(adapter)) throw new LlmCallerAccess.Denied();
            var target = AzureOpenAi.resourceEndpoint(base, path);
            var authorization = azure.authorizeResource(secret, budget, abort);
            if (authorization.exchanged()) {
                callers.dispatch(caller, route, (freshCredential, freshModel, freshAdapter, freshBase, freshSecret) -> {
                    if (!credential.equals(freshCredential)
                            || !model.equals(freshModel)
                            || !adapter.equals(freshAdapter)
                            || !base.equals(freshBase)
                            || !secret.equals(freshSecret)) throw new LlmCallerAccess.Denied();
                    if (ownership != null) ownership.run();
                    return null;
                });
            }
            if (abort.isAborted()) throw new IOException("Request aborted");
            remaining(deadline);
            return outgoing(target, authorization.headers(), method, body, type, accept);
        });
    }

    static Duration remaining(long deadline) throws HttpTimeoutException {
        var remaining = Duration.ofNanos(deadline - System.nanoTime());
        if (!remaining.isPositive()) throw new HttpTimeoutException("Resource request timed out");
        return remaining;
    }

    static ApacheLlmTransport.Request bearer(
            URI base, String path, String secret, String method, byte[] body, ContentType type, String accept) {
        if (secret == null || secret.isEmpty() || !secret.chars().allMatch(c -> c >= 33 && c <= 126))
            throw OpenAiApi.Failure.provider();
        return outgoing(
                OpenAiChatAdapter.endpoint(base, path),
                Map.of("Authorization", "Bearer " + secret),
                method,
                body,
                type,
                accept);
    }

    private static ApacheLlmTransport.Request outgoing(
            URI target, Map<String, String> credentials, String method, byte[] body, ContentType type, String accept) {
        var headers = new HashMap<>(credentials);
        headers.put("Accept", accept);
        if (type != null) headers.put("Content-Type", type.toString());
        return new ApacheLlmTransport.Request(target, headers, body, type, method);
    }
}
