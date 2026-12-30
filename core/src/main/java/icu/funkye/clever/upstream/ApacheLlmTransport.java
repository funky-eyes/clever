package icu.funkye.clever.upstream;

import icu.funkye.clever.routing.RequestAbortSignal;
import org.apache.hc.client5.http.async.AsyncExecChain;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.DefaultSchemePortResolver;
import org.apache.hc.client5.http.impl.routing.SystemDefaultRoutePlanner;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.concurrent.ComplexCancellable;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.EntityDetails;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.message.BasicHttpRequest;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.http.nio.CapacityChannel;
import org.apache.hc.core5.http.nio.entity.AsyncEntityProducers;
import org.apache.hc.core5.http.nio.support.BasicRequestProducer;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.ssl.SSLContexts;
import org.apache.hc.core5.util.Timeout;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ProxySelector;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Buffered inference and bounded streaming deliveries over the Apache HTTP runtime. */
public final class ApacheLlmTransport implements AutoCloseable {
    public static final int MAX_BATCH_BYTES = 64 * 1024;
    private static final int CREDIT = 8192;
    private final ApacheHttpRuntime runtime;
    private final ApacheHttpRuntime.Profile profile;
    private final boolean ownsRuntime;

    public record Request(
            URI target, Map<String, String> headers, byte[] body, ContentType contentType, String method) {
        public Request {
            switch (method) {
                case "POST", "PUT", "PATCH" -> java.util.Objects.requireNonNull(contentType);
                case "GET", "DELETE" -> {
                    if (contentType != null || body.length != 0)
                        throw new IllegalArgumentException("Unexpected file request entity");
                }
                default -> throw new IllegalArgumentException("Unsupported provider request method");
            }
        }

        public Request(URI target, Map<String, String> headers, byte[] body, ContentType contentType) {
            this(target, headers, body, contentType, "POST");
        }

        public Request(URI target, Map<String, String> headers, byte[] body) {
            this(target, headers, body, ContentType.APPLICATION_JSON);
        }
    }

    public record Response(int statusCode, HttpHeaders headers, byte[] body) {}

    public record StreamHeaders(int statusCode, HttpHeaders headers) {}

    public ApacheLlmTransport(int threads, Duration connectTimeout) {
        this(new ApacheHttpRuntime(threads), true, connectTimeout);
    }

    public ApacheLlmTransport(ApacheHttpRuntime runtime, Duration connectTimeout) {
        this(runtime, false, connectTimeout);
    }

    private ApacheLlmTransport(ApacheHttpRuntime runtime, boolean ownsRuntime, Duration connectTimeout) {
        this.runtime = runtime;
        this.ownsRuntime = ownsRuntime;
        profile = runtime.openProfile(
                connectTimeout,
                SSLContexts.createSystemDefault(),
                host -> false,
                TlsConfig.DEFAULT,
                2048,
                new SystemDefaultRoutePlanner(DefaultSchemePortResolver.INSTANCE, ProxySelector.getDefault()),
                (request, entity, scope, chain, callback) -> {
                    var context = (RequestContext) scope.clientContext;
                    if (context.exchange.isCancelled()) {
                        callback.failed(new InterruptedIOException("Provider request cancelled"));
                        return;
                    }
                    context.dispatchStarted = true;
                    // A synchronous pooled lease can overwrite the active exchange in the outer cancellation slot.
                    // Keep connection acquisition and the HTTP exchange on separate cancellation dependencies.
                    var dispatch = new AsyncExecChain.Scope(
                            scope.exchangeId,
                            scope.route,
                            scope.originalRequest,
                            context.exchange,
                            context,
                            scope.execRuntime,
                            scope.scheduler,
                            scope.execCount);
                    chain.proceed(request, entity, dispatch, callback);
                });
    }

    public CompletableFuture<Response> sendAsync(
            Request request, Duration budget, int limit, RequestAbortSignal abort) {
        var result = new CompletableFuture<Response>().orTimeout(budget.toNanos(), TimeUnit.NANOSECONDS);
        if (abort.isAborted()) {
            result.cancel(false);
            return result;
        }
        if (abort != RequestAbortSignal.NONE) abort.whenAborted().thenRun(() -> result.cancel(false));
        if (result.isDone()) return result;
        Future<Response> operation;
        try {
            operation = execute(request, budget, new ApacheBufferedResponse<>(limit, Response::new), result);
        } catch (RuntimeException failure) {
            result.completeExceptionally(failure);
            return result;
        }
        result.whenComplete((response, failure) -> {
            if (failure instanceof TimeoutException || result.isCancelled()) operation.cancel(true);
        });
        return result;
    }

    public Response send(Request request, Duration budget, int limit, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        var result = sendAsync(request, budget, limit, abort);
        try {
            return await(result, budget.toNanos());
        } catch (InterruptedException | HttpTimeoutException e) {
            result.cancel(true);
            throw e;
        }
    }

    public void open(Request request, Duration budget, Stream stream) {
        if (stream.closed()) return;
        var operation = execute(request, budget, stream, stream.completed);
        stream.attach(operation);
    }

    private <T> Future<T> execute(
            Request request, Duration budget, AsyncResponseConsumer<T> consumer, CompletableFuture<T> result) {
        var timeout = Timeout.of(budget);
        var context = new RequestContext();
        result.whenComplete((response, failure) -> {
            if (failure instanceof TimeoutException || result.isCancelled()) context.exchange.cancel();
        });
        context.setRequestConfig(RequestConfig.custom()
                .setAuthenticationEnabled(false)
                .setHardCancellationEnabled(true)
                .setConnectionRequestTimeout(timeout)
                .setResponseTimeout(timeout)
                .build());
        var outgoing = new BasicHttpRequest(request.method(), request.target());
        if (request.contentType() != null)
            outgoing.setHeader("Content-Type", request.contentType().getMimeType());
        request.headers().forEach(outgoing::setHeader);
        var entity = request.contentType() == null
                ? null
                : AsyncEntityProducers.create(request.body(), request.contentType());
        var producer = new BasicRequestProducer(outgoing, entity);
        return profile.execute(producer, consumer, context, new FutureCallback<>() {
            @Override
            public void completed(T value) {
                result.complete(value);
            }

            @Override
            public void failed(Exception error) {
                // TLS can report SocketTimeoutException before the inference request reaches the wire.
                if (error instanceof SocketTimeoutException && !context.dispatchStarted)
                    result.completeExceptionally(new HttpConnectTimeoutException("Provider connection timed out"));
                else result.completeExceptionally(error);
            }

            @Override
            public void cancelled() {
                result.cancel(false);
            }
        });
    }

    public static boolean isResponseLimitFailure(Throwable failure) {
        return ApacheBufferedResponse.isLimitFailure(failure);
    }

    private static <T> T await(CompletableFuture<T> future, long nanos) throws IOException, InterruptedException {
        try {
            return future.get(nanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            throw new HttpTimeoutException("Provider deadline expired");
        } catch (CancellationException e) {
            throw new IOException("Provider request cancelled");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof TimeoutException || cause instanceof SocketTimeoutException)
                throw new HttpTimeoutException("Provider deadline expired");
            if (cause instanceof IOException io) throw io;
            throw new IOException("Provider request failed");
        }
    }

    private static final class RequestContext extends HttpClientContext {
        private final ComplexCancellable exchange = new ComplexCancellable();
        private volatile boolean dispatchStarted;
    }

    public static final class Stream implements AsyncResponseConsumer<Void> {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition streamChanged = lock.newCondition();

        private final CompletableFuture<StreamHeaders> headers = new CompletableFuture<>();
        private final CompletableFuture<Void> completed = new CompletableFuture<>();
        private final int batchLimit;
        private final int credit;
        private FutureCallback<Void> callback;
        private Future<?> operation;
        private CapacityChannel capacity;
        private byte[] pending;
        private int size;
        private boolean ended;
        private boolean cancelled;

        public Stream() {
            this(MAX_BATCH_BYTES, CREDIT);
        }

        public static Stream forByteRelay() {
            // HTTP/1 can deliver one complete decoder read before it checks the exhausted receive window.
            int readSize = Http1Config.DEFAULT.getBufferSize();
            return new Stream(Http1Config.DEFAULT.getInitialWindowSize() + readSize, readSize);
        }

        private Stream(int batchLimit, int credit) {
            this.batchLimit = batchLimit;
            this.credit = credit;
            completed.whenComplete((value, failure) -> {
                lock.lock();
                try {
                    ended = true;
                    operation = null;
                    capacity = null;
                    if (failure != null) headers.completeExceptionally(failure);
                    streamChanged.signalAll();
                } finally {
                    lock.unlock();
                }
            });
        }

        private boolean closed() {
            lock.lock();
            try {
                return cancelled;
            } finally {
                lock.unlock();
            }
        }

        private void attach(Future<?> value) {
            lock.lock();
            try {
                if (!ended) {
                    operation = value;
                    return;
                }
            } finally {
                lock.unlock();
            }
            value.cancel(true);
        }

        public StreamHeaders headers(long deadline) throws IOException, InterruptedException {
            return await(headers, deadline - System.nanoTime());
        }

        @Override
        public void consumeResponse(
                HttpResponse response, EntityDetails entity, HttpContext context, FutureCallback<Void> callback) {
            lock.lock();
            try {
                this.callback = callback;
                headers.complete(new StreamHeaders(response.getCode(), ApacheAsyncSupport.headers(response)));
                if (entity == null) callback.completed(null);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void informationResponse(HttpResponse response, HttpContext context) {}

        @Override
        public void updateCapacity(CapacityChannel channel) throws IOException {
            lock.lock();
            try {
                if (ended) return;
                if (size == 0) channel.update(credit);
                else capacity = channel;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void consume(ByteBuffer data) throws IOException {
            lock.lock();
            try {
                int length = data.remaining();
                if (cancelled) {
                    data.position(data.limit());
                    return;
                }
                if (length > batchLimit - size) throw new IOException("Provider stream delivery exceeded limit");
                if (pending == null) pending = new byte[length];
                else if (length > pending.length - size)
                    pending = Arrays.copyOf(pending, Math.min(batchLimit, Math.max(size + length, pending.length * 2)));
                data.get(pending, size, length);
                size += length;
                streamChanged.signalAll();
            } finally {
                lock.unlock();
            }
        }

        public ByteBuffer read(long deadline) throws IOException, InterruptedException {
            return read(deadline, false);
        }

        /** Return null only once a normally completed body has been drained. */
        public ByteBuffer readOrEnd(long deadline) throws IOException, InterruptedException {
            return read(deadline, true);
        }

        private ByteBuffer read(long deadline, boolean allowEof) throws IOException, InterruptedException {
            lock.lock();
            try {
                while (size == 0 && !ended) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) throw new HttpTimeoutException("Provider stream deadline expired");
                    streamChanged.awaitNanos(remaining);
                }
                if (size == 0) {
                    if (!allowEof || cancelled)
                        throw new IOException("Provider stream closed before its terminal event");
                    await(completed, deadline - System.nanoTime());
                    return null;
                }
                var batch = ByteBuffer.wrap(pending, 0, size);
                pending = null;
                size = 0;
                var window = capacity;
                capacity = null;
                if (window != null && !ended) window.update(credit);
                return batch;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void streamEnd(List<? extends Header> trailers) {
            lock.lock();
            try {
                callback.completed(null);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void failed(Exception failure) {
            lock.lock();
            try {
                if (callback != null) callback.failed(failure);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void releaseResources() {
            lock.lock();
            try {
                callback = null;
                capacity = null;
            } finally {
                lock.unlock();
            }
        }

        public void cancel() {
            Future<?> active;
            lock.lock();
            try {
                cancelled = ended = true;
                pending = null;
                size = 0;
                active = operation;
                operation = null;
                capacity = null;
                streamChanged.signalAll();
            } finally {
                lock.unlock();
            }
            headers.cancel(false);
            completed.cancel(false);
            if (active != null) active.cancel(true);
        }
    }

    @Override
    public void close() {
        try {
            profile.close();
        } finally {
            if (ownsRuntime) runtime.close();
        }
    }
}
