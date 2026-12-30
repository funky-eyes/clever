package icu.funkye.clever.server;

import icu.funkye.clever.routing.RequestAbortSignal;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.locks.ReentrantLock;

/** Owned by the transport for the lifetime of application work on one request. */
final class TransportRequestAbort implements RequestAbortSignal {
    private final ReentrantLock lock = new ReentrantLock();

    private volatile boolean aborted;
    private boolean finished;
    private CompletableFuture<Void> notification;

    @Override
    public boolean isAborted() {
        return aborted;
    }

    @Override
    public CompletionStage<Void> whenAborted() {
        lock.lock();
        try {
            if (aborted) return CompletableFuture.completedStage(null);
            if (finished) return RequestAbortSignal.NONE.whenAborted();
            if (notification == null) notification = new CompletableFuture<>();
            return notification.minimalCompletionStage();
        } finally {
            lock.unlock();
        }
    }

    void finish() {
        lock.lock();
        try {
            finished = true;
            notification = null;
        } finally {
            lock.unlock();
        }
    }

    void abort() {
        CompletableFuture<Void> pending;
        lock.lock();
        try {
            if (finished || aborted) return;
            aborted = true;
            pending = notification;
            notification = null;
        } finally {
            lock.unlock();
        }
        // Application callbacks can block and must not run on a transport event loop.
        if (pending != null) Thread.startVirtualThread(() -> pending.complete(null));
    }
}
