package icu.funkye.clever.routing;

import java.util.Objects;
import java.util.concurrent.Callable;

/** Propagates one immutable inbound X-Forwarded-For chain through a request's business scope. */
public final class ForwardedForContext {
    private static final RequestBinding<String> CURRENT_CHAIN = new RequestBinding<>();

    private ForwardedForContext() {}

    public static <T> T call(String forwardedFor, Callable<T> operation) throws Exception {
        Objects.requireNonNull(operation, "operation");
        if (forwardedFor == null) return operation.call();
        return CURRENT_CHAIN.call(forwardedFor, operation);
    }

    public static String current() {
        return CURRENT_CHAIN.current();
    }
}
