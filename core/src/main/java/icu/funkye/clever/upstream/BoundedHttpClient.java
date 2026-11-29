package icu.funkye.clever.upstream;

import icu.funkye.clever.routing.RequestAbortSignal;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Shared bounded full-body transport for JDK HttpClient streaming-response call sites. */
public final class BoundedHttpClient {
    private BoundedHttpClient() {}

    public static HttpResponse<byte[]> send(HttpClient client, HttpRequest request, Duration deadline, int maxBytes)
            throws IOException, InterruptedException {
        return send(client, request, deadline, maxBytes, RequestAbortSignal.NONE);
    }

    public static HttpResponse<byte[]> send(
            HttpClient client, HttpRequest request, Duration deadline, int maxBytes, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        if (abort.isAborted()) throw new IOException("Request was aborted");
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(deadline, "deadline");
        if (deadline.isZero() || deadline.isNegative()) throw new IllegalArgumentException("deadline must be positive");
        if (maxBytes <= 0) throw new IllegalArgumentException("maxBytes must be positive");

        CompletableFuture<HttpResponse<byte[]>> future =
                client.sendAsync(request, ignored -> new LimitingSubscriber(maxBytes));
        if (abort != RequestAbortSignal.NONE) abort.whenAborted().thenRun(() -> future.cancel(true));
        try {
            return future.get(deadline.toNanos(), TimeUnit.NANOSECONDS);
        } catch (CancellationException cancelled) {
            if (abort.isAborted()) throw new IOException("Request was cancelled", cancelled);
            throw cancelled;
        } catch (TimeoutException timeout) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/BoundedHttpClient.java:35", timeout);
            future.cancel(true);
            throw new HttpTimeoutException("HTTP response body exceeded request deadline");
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/BoundedHttpClient.java:40", interrupted);
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (ExecutionException failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/BoundedHttpClient.java:46", failure);
            Throwable cause = failure.getCause();
            if (cause instanceof CancellationException && abort.isAborted())
                throw new IOException("Request was cancelled", cause);
            if (cause instanceof IOException io) throw io;
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IOException("HTTP response failed", cause);
        }
    }

    public static boolean isResponseLimitFailure(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof ResponseLimitException) return true;
        }
        return false;
    }

    private static final class LimitingSubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> downstream = HttpResponse.BodySubscribers.ofByteArray();
        private final long maxBytes;
        private Flow.Subscription subscription;
        private long received;
        private boolean terminal;

        private LimitingSubscriber(long maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return downstream.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            downstream.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> item) {
            if (terminal) return;
            long next = received;
            for (ByteBuffer buffer : item) {
                int bytes = buffer.remaining();
                if (next > maxBytes - bytes) {
                    terminal = true;
                    subscription.cancel();
                    downstream.onError(new ResponseLimitException());
                    return;
                }
                next += bytes;
            }
            received = next;
            downstream.onNext(item);
        }

        @Override
        public void onError(Throwable throwable) {
            if (terminal) return;
            terminal = true;
            downstream.onError(throwable);
        }

        @Override
        public void onComplete() {
            if (terminal) return;
            terminal = true;
            downstream.onComplete();
        }
    }

    private static final class ResponseLimitException extends IOException {
        private ResponseLimitException() {
            super("HTTP response exceeded configured maximum");
        }
    }
}
