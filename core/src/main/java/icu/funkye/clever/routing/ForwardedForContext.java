package icu.funkye.clever.routing;

import java.net.http.HttpRequest;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;

/** Propagates one immutable inbound X-Forwarded-For chain through a request's business scope. */
public final class ForwardedForContext {
    private static final ScopedValue<String> CURRENT_CHAIN = ScopedValue.newInstance();
    private static final AtomicBoolean NULL_CHAIN_WARNING_EMITTED = new AtomicBoolean();
    private static final System.Logger LOGGER = System.getLogger(ForwardedForContext.class.getName());

    private ForwardedForContext() {}

    public static <T> T call(String forwardedFor, Callable<T> operation) throws Exception {
        Objects.requireNonNull(operation, "operation");
        if (forwardedFor == null) return operation.call();
        return ScopedValue.where(CURRENT_CHAIN, forwardedFor).call(operation::call);
    }

    /** Replace any caller-supplied outbound XFF with the chain captured from the inbound request. */
    public static HttpRequest prepare(HttpRequest request) {
        Objects.requireNonNull(request, "request");
        if (!CURRENT_CHAIN.isBound()) return request;
        String chain = CURRENT_CHAIN.get();
        if (chain == null || chain.isBlank()) {
            if (NULL_CHAIN_WARNING_EMITTED.compareAndSet(false, true)) {
                LOGGER.log(
                        System.Logger.Level.WARNING,
                        "Outbound X-Forwarded-For scope was bound without a usable chain; suppressing the caller-supplied header");
            }
            return replaceForwardedFor(request, null);
        }
        return replaceForwardedFor(request, chain);
    }

    static HttpRequest prepare(HttpRequest request, String chain) {
        Objects.requireNonNull(request, "request");
        return replaceForwardedFor(request, chain);
    }

    private static HttpRequest replaceForwardedFor(HttpRequest request, String chain) {
        HttpRequest.Builder builder =
                HttpRequest.newBuilder(request, (name, value) -> !"x-forwarded-for".equalsIgnoreCase(name));
        if (chain != null && !chain.isBlank()) builder.header("X-Forwarded-For", chain);
        return builder.build();
    }
}
