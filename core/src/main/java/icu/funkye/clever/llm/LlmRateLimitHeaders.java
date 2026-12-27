package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestBinding;

import java.util.LinkedHashMap;
import java.util.Locale;

/** Serializes the locally enforced limit without identifying its configured policy or subjects. */
final class LlmRateLimitHeaders {
    private static final RequestBinding<Capture> ATTEMPT = new RequestBinding<>();

    private static final class Capture {
        LlmQuotaStore.RequestWindow requests;
    }

    private LlmRateLimitHeaders() {}

    static GatewayResponse capture(boolean enabled, java.util.concurrent.Callable<GatewayResponse> dispatch)
            throws Exception {
        if (!enabled) return dispatch.call();
        var capture = new Capture();
        var response = ATTEMPT.call(capture, dispatch);
        var window = capture.requests;
        if (window == null || response.status() >= 400) return response;
        var headers = new LinkedHashMap<>(response.headers());
        headers.put("x-ratelimit-limit-requests", Long.toString(window.limit()));
        headers.put("x-ratelimit-remaining-requests", Long.toString(window.remaining()));
        headers.put("x-ratelimit-reset-requests", Long.toString(window.resetSeconds()));
        return response.withHeaders(headers).withNoStore();
    }

    static void admitted(LlmQuotaStore.RequestWindow requests) {
        var capture = ATTEMPT.current();
        if (capture != null) capture.requests = requests;
    }

    static GatewayResponse rejected(GatewayResponse response, LlmQuotaStore.Exceeded quota) {
        var refusal = quota.refusal();
        if (refusal == null && quota.retryAfter() == 0) return response;
        var headers = new LinkedHashMap<>(response.headers());
        long delay = quota.retryAfter();
        if (refusal != null) {
            if (refusal.dimension() == LlmQuotaStore.Dimension.CONCURRENCY) delay = 60;
            headers.put("x-ratelimit-limit", Long.toString(refusal.limit()));
            headers.put("x-ratelimit-remaining", "0");
            headers.put("x-ratelimit-reset", Long.toString(delay));
            headers.put("x-ratelimit-scope", refusal.dimension().name().toLowerCase(Locale.ROOT));
        }
        headers.put("retry-after", Long.toString(delay));
        return response.withHeaders(headers).withNoStore();
    }
}
