package icu.funkye.clever.execution;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

public final class BusinessExecutor implements AutoCloseable {
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final PlatformRuntimeMetrics metrics;

    public BusinessExecutor() {
        this(PlatformRuntimeMetrics.disabled());
    }

    public BusinessExecutor(PlatformRuntimeMetrics metrics) {
        this.metrics = Objects.requireNonNull(metrics, "metrics");
    }

    public <T> CompletableFuture<T> submit(Callable<T> task) {
        CompletableFuture<T> future = new CompletableFuture<>();
        metrics.executorSubmitted();
        try {
            executor.execute(() -> {
                metrics.executorStarted();
                try {
                    future.complete(task.call());
                    metrics.executorCompleted();
                } catch (Throwable t) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/execution/BusinessExecutor.java:33", t);
                    future.completeExceptionally(t);
                    metrics.executorFailed();
                }
            });
        } catch (RejectedExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/execution/BusinessExecutor.java:40", e);
            metrics.executorRejected();
            future.completeExceptionally(new SubmissionRejectedException(e));
        }
        return future;
    }

    /** The executor declined the submission before starting the task. */
    public static final class SubmissionRejectedException extends RejectedExecutionException {
        private SubmissionRejectedException(RejectedExecutionException cause) {
            super("Business executor is not accepting requests", cause);
        }
    }

    @Override
    public void close() {
        executor.close();
    }
}
