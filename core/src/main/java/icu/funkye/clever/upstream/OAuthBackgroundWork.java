package icu.funkye.clever.upstream;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/** Runs an individual OAuth operation off the request thread without a concurrency limit. */
final class OAuthBackgroundWork {
    private OAuthBackgroundWork() {}

    static <T> T call(Callable<T> operation) throws Exception {
        var result = new CompletableFuture<T>();
        Thread worker = Thread.ofVirtual().name("clever-oauth-background").start(() -> {
            try {
                result.complete(operation.call());
            } catch (Throwable failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/OAuthBackgroundWork.java:16", failure);
                result.completeExceptionally(failure);
            }
        });
        try {
            return result.get();
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/OAuthBackgroundWork.java:24", interrupted);
            worker.interrupt();
            // A JDBC driver can ignore interruption. Do not return while a conditional mutation may still
            // commit: callers must invalidate caches and release leases after the operation actually settles.
            for (; ; ) {
                try {
                    result.get();
                    break;
                } catch (InterruptedException again) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/upstream/OAuthBackgroundWork.java:34", again);
                    worker.interrupt();
                } catch (ExecutionException settled) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/upstream/OAuthBackgroundWork.java:38", settled);
                    break;
                }
            }
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (ExecutionException failed) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/OAuthBackgroundWork.java:46", failed);
            Throwable cause = failed.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("OAuth storage operation failed");
        }
    }
}
