package icu.funkye.clever.routing;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Cooperative notification that an active request's transport was closed. */
public interface RequestAbortSignal {
    RequestAbortSignal NONE = new RequestAbortSignal() {
        @Override
        public boolean isAborted() {
            return false;
        }

        @Override
        public CompletionStage<Void> whenAborted() {
            return new CompletableFuture<Void>().minimalCompletionStage();
        }
    };

    boolean isAborted();

    /** Completes on abort. A normally completed request leaves this stage incomplete. */
    CompletionStage<Void> whenAborted();
}
