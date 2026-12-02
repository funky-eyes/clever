package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;

import java.io.IOException;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;

import static icu.funkye.clever.llm.LlmHealthStore.Outcome.*;

/** Binds one authorized dispatch to its transport observations. A stream retains it past the dispatch scope. */
final class LlmHealthAttempt {
    private static final ScopedValue<LlmHealthAttempt> CURRENT = ScopedValue.newInstance();
    private static final System.Logger LOG = System.getLogger(LlmHealthAttempt.class.getName());
    private final LlmHealthStore store;
    private final LlmHealthStore.Permit permit;
    private final RequestAbortSignal abort;
    private final boolean accountScopedRateLimit;
    private final AtomicBoolean completed = new AtomicBoolean();
    private volatile boolean dispatched;
    private int status;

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
        return CURRENT.isBound() ? CURRENT.get() : null;
    }

    static void dispatched() {
        var attempt = current();
        if (attempt != null) attempt.dispatched = true;
    }

    static void status(int status) {
        var attempt = current();
        if (attempt != null) attempt.status = status;
    }

    GatewayResponse execute(ScopedValue.CallableOp<GatewayResponse, Exception> dispatch) throws Exception {
        try {
            var response = ScopedValue.where(CURRENT, this).call(dispatch);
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
        if (status == 408 || status == 429 || status >= 500 && status <= 599) return FAILURE;
        return status < 400 && error instanceof IOException ? FAILURE : NEUTRAL;
    }

    void finish(LlmHealthStore.Outcome outcome) {
        if (!completed.compareAndSet(false, true)) return;
        try {
            store.observe(permit, outcome);
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.WARNING, "LLM health observation could not be persisted");
        }
    }
}
