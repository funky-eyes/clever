package icu.funkye.clever.localcatalog;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/** Bounded, pre-reserved notification workers for already accepted operations. */
final class ExperimentalCompletionBoundary implements AutoCloseable {
    private static final long CLOSED = Long.MIN_VALUE;
    private static final int MAX_CAPACITY = 128;
    private static final AtomicInteger GLOBAL_WORKERS = new AtomicInteger();
    private static final Runnable STOP = () -> {};
    private final AtomicLong state = new AtomicLong();
    private final ConcurrentLinkedQueue<Worker> idle = new ConcurrentLinkedQueue<>();
    private final int capacity;
    private final ThreadFactory factory;
    private final long idleNanos;

    ExperimentalCompletionBoundary(int capacity) {
        this(capacity, task -> {
            Thread thread = new Thread(task, "clever-experimental-completion");
            thread.setDaemon(true);
            return thread;
        });
    }

    ExperimentalCompletionBoundary(int capacity, ThreadFactory factory) {
        this(capacity, factory, TimeUnit.SECONDS.toNanos(5));
    }

    ExperimentalCompletionBoundary(int capacity, ThreadFactory factory, long idleNanos) {
        if (capacity < 1 || capacity > MAX_CAPACITY) throw new IllegalArgumentException("Invalid completion capacity");
        if (idleNanos <= 0) throw new IllegalArgumentException("Invalid idle timeout");
        this.capacity = capacity;
        this.factory = java.util.Objects.requireNonNull(factory);
        this.idleNanos = idleNanos;
    }

    <T> Ticket<T> acquire() {
        while (true) {
            long current = state.get();
            if (current < 0 || current >= capacity) return null;
            if (state.compareAndSet(current, current + 1)) break;
        }
        Worker worker = idle.poll();
        try {
            if (worker == null) worker = createWorker();
            return new Ticket<>(this, worker);
        } catch (OutOfMemoryError | RuntimeException failure) {
            if (worker != null) returnWorker(worker);
            release();
            throw new RejectedExecutionException("Completion worker unavailable");
        }
    }

    int idleWorkerCount() {
        return idle.size();
    }

    private Worker createWorker() {
        while (true) {
            int count = GLOBAL_WORKERS.get();
            if (count >= MAX_CAPACITY) throw new RejectedExecutionException("Global completion capacity reached");
            if (GLOBAL_WORKERS.compareAndSet(count, count + 1)) break;
        }
        try {
            Worker worker = new Worker();
            worker.thread = java.util.Objects.requireNonNull(factory.newThread(worker::run));
            worker.thread.start();
            return worker;
        } catch (OutOfMemoryError | RuntimeException failure) {
            GLOBAL_WORKERS.decrementAndGet();
            throw failure;
        }
    }

    private void returnWorker(Worker worker) {
        if (state.get() < 0) {
            worker.submit(STOP);
            return;
        }
        try {
            idle.offer(worker);
        } catch (OutOfMemoryError unavailable) {
            worker.submit(STOP);
            return;
        }
        if (state.get() < 0 && idle.remove(worker)) worker.submit(STOP);
    }

    private void release() {
        state.decrementAndGet();
    }

    @Override
    public void close() {
        while (true) {
            long current = state.get();
            if (current < 0) return;
            if (state.compareAndSet(current, current | CLOSED)) break;
        }
        Worker worker;
        while ((worker = idle.poll()) != null) worker.submit(STOP);
    }

    private final class Worker {
        private final AtomicReference<Runnable> slot = new AtomicReference<>();
        private Thread thread;

        void submit(Runnable task) {
            if (!slot.compareAndSet(null, task)) throw new IllegalStateException("Completion worker slot unavailable");
            LockSupport.unpark(thread);
        }

        void run() {
            try {
                long idleSince = 0;
                while (true) {
                    Runnable task = slot.getAndSet(null);
                    if (task == null) {
                        if (idleSince == 0) idleSince = System.nanoTime();
                        LockSupport.parkNanos(idleNanos);
                        if (slot.get() == null && System.nanoTime() - idleSince >= idleNanos) {
                            if (idle.remove(this)) return;
                            idleSince = 0;
                        }
                        continue;
                    }
                    idleSince = 0;
                    if (task == STOP) return;
                    task.run();
                }
            } finally {
                GLOBAL_WORKERS.decrementAndGet();
            }
        }
    }

    static final class Ticket<T> {
        private final CompletableFuture<T> internal = new CompletableFuture<>();
        private final CompletableFuture<T> external = new CompletableFuture<>();
        private final Operation<T> operation = new Operation<>(internal, external.minimalCompletionStage());
        private volatile T value;
        private volatile Throwable failure;

        Ticket(ExperimentalCompletionBoundary boundary, Worker worker) {
            Runnable notification = () -> {
                try {
                    if (failure == null) external.complete(value);
                    else external.completeExceptionally(failure);
                } finally {
                    boundary.returnWorker(worker);
                    boundary.release();
                }
            };
            internal.whenComplete((outcome, error) -> {
                value = outcome;
                failure = error;
                worker.submit(notification);
            });
        }

        CompletableFuture<T> internal() {
            return internal;
        }

        Operation<T> operation() {
            return operation;
        }
    }

    /** Result views may time out independently; only cancel() targets the operation. */
    static final class Operation<T> {
        private final CompletableFuture<T> internal;
        private final CompletionStage<T> result;

        Operation(CompletableFuture<T> internal, CompletionStage<T> result) {
            this.internal = internal;
            this.result = result;
        }

        static <T> Operation<T> failed(Throwable error) {
            CompletableFuture<T> failed = CompletableFuture.failedFuture(error);
            return new Operation<>(failed, failed.minimalCompletionStage());
        }

        CompletionStage<T> result() {
            return result;
        }

        boolean cancel(boolean interrupt) {
            return internal.cancel(interrupt);
        }

        T get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            return result.toCompletableFuture().get(timeout, unit);
        }

        CompletionStage<Void> thenRun(Runnable action) {
            return result.thenRun(action);
        }
    }
}
