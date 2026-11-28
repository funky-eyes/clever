package icu.funkye.clever.routing;

import java.util.Objects;
import java.util.concurrent.Callable;

/** Propagates one immutable inbound X-Forwarded-For chain through a request's business scope. */
public final class ForwardedForContext {
    private static final ScopedValue<String> CURRENT_CHAIN = ScopedValue.newInstance();

    private ForwardedForContext() {}

    public static <T> T call(String forwardedFor, Callable<T> operation) throws Exception {
        Objects.requireNonNull(operation, "operation");
        if (forwardedFor == null) return operation.call();
        return ScopedValue.where(CURRENT_CHAIN, forwardedFor).call(operation::call);
    }

    public static String current() {
        return CURRENT_CHAIN.isBound() ? CURRENT_CHAIN.get() : null;
    }
}
