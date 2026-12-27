package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.RequestBinding;

import java.io.IOException;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;

import static icu.funkye.clever.llm.LlmHealthStore.Outcome.*;

/** Binds one authorized dispatch to its transport observations. A stream retains it past the dispatch scope. */
final class LlmHealthAttempt {
    private static final RequestBinding<LlmHealthAttempt> CURRENT = new RequestBinding<>();
    private static final System.Logger LOG = System.getLogger(LlmHealthAttempt.class.getName());
    private final LlmHealthStore store;
    private final LlmHealthStore.Permit permit;
    private final RequestAbortSignal abort;
    private final boolean accountScopedRateLimit;
    private final AtomicBoolean completed = new AtomicBoolean();
    private volatile boolean dispatched;
    private int status;
    private long retryAfterMs;

    LlmHealthAttempt(LlmHealthStore store, LlmHealthStore.Permit permit, RequestAbortSignal abort) {
        this(store, permit, abort, false);
    }

    LlmHealthAttempt(
            LlmHealthStore store,
            LlmHealthStore.Permit permit,
            RequestAbortSignal abort,
            boolean accountScopedRateLimit) {
        this.store = store;
        this.permit = permit;
        this.abort = abort;
        this.accountScopedRateLimit = accountScopedRateLimit;
    }

    static LlmHealthAttempt current() {
        return CURRENT.current();
    }

    static void dispatched() {
        var attempt = current();
        if (attempt != null) attempt.dispatched = true;
    }

    static void status(int status) {
        status(status, 0);
    }

    static void status(int status, long retryAfterMs) {
        var attempt = current();
        if (attempt == null) return;
        attempt.status = status;
        attempt.retryAfterMs = retryAfterMs;
    }

    GatewayResponse execute(java.util.concurrent.Callable<GatewayResponse> dispatch) throws Exception {
        try {
            var response = CURRENT.call(this, dispatch);
            if (!response.streaming()) finish(SUCCESS);
            return response;
        } catch (Exception e) {
            finish(dispatchOutcome(e));
            throw e;
        }
    }

    private LlmHealthStore.Outcome dispatchOutcome(Exception error) {
        if (!dispatched || abort.isAborted() || error instanceof InterruptedException) return NEUTRAL;
        if (status == 429 && accountScopedRateLimit) return NEUTRAL;
        // HTTP 408/504 have an explicit status even though the adapter raises a timeout.
        if (status >= 400) return permit.target().policy().cooldown().counts(status) ? FAILURE : NEUTRAL;
        if (!(error instanceof IOException)) return NEUTRAL;
        return transportFailure(error instanceof java.net.http.HttpTimeoutException
                || error instanceof java.net.SocketTimeoutException);
    }

    LlmHealthStore.Outcome transportFailure(boolean timeout) {
        var rules = permit.target().policy().cooldown();
        boolean enabled = timeout ? rules.triggerOnTimeout() : rules.triggerOnTransport();
        return enabled ? FAILURE : NEUTRAL;
    }

    void finish(LlmHealthStore.Outcome outcome) {
        if (!completed.compareAndSet(false, true)) return;
        try {
            store.observe(permit, outcome, retryAfterMs);
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.WARNING, "LLM health observation could not be persisted");
        }
    }
}
