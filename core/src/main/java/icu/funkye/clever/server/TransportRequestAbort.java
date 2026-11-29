package icu.funkye.clever.server;

import icu.funkye.clever.routing.RequestAbortSignal;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Owned by the transport for the lifetime of application work on one request. */
final class TransportRequestAbort implements RequestAbortSignal {
    private volatile boolean aborted;
    private boolean finished;
    private CompletableFuture<Void> notification;

    @Override
    public boolean isAborted() {
        return aborted;
    }

    @Override
    public synchronized CompletionStage<Void> whenAborted() {
        if (aborted) return CompletableFuture.completedStage(null);
        if (finished) return RequestAbortSignal.NONE.whenAborted();
        if (notification == null) notification = new CompletableFuture<>();
        return notification.minimalCompletionStage();
    }

    synchronized void finish() {
        finished = true;
        notification = null;
    }

    void abort() {
        CompletableFuture<Void> pending;
        synchronized (this) {
            if (finished || aborted) return;
            aborted = true;
            pending = notification;
            notification = null;
        }
        // Application callbacks can block and must not run on a transport event loop.
        if (pending != null) Thread.startVirtualThread(() -> pending.complete(null));
    }
}
