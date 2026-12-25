package icu.funkye.clever.upstream;

import icu.funkye.clever.config.RuntimeSettings;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.async.AsyncExecCallback;
import org.apache.hc.client5.http.async.AsyncExecChain;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.message.BasicHttpRequest;
import org.apache.hc.core5.http.nio.AsyncEntityProducer;
import org.apache.hc.core5.http.nio.entity.AsyncEntityProducers;
import org.apache.hc.core5.http.nio.support.BasicRequestProducer;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.util.Timeout;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/** Pooled HTTP/1.1 and HTTP/2 transport with one application dispatch per request. */
public final class ApacheAsyncHttpTransport implements AutoCloseable {
    private static final String EXCHANGE = "clever.upstream.http-exchange";

    public static Predicate<String> configuredH2cHosts() {
        return configuredH2cHosts("CLEVER_UPSTREAM_H2C_HOSTS");
    }

    private static Predicate<String> configuredH2cHosts(String setting) {
        String configured = RuntimeSettings.getenv(setting);
        if (configured == null || configured.isBlank()) return host -> false;
        var hosts = Arrays.stream(configured.split(","))
                .map(String::strip)
                .filter(host -> !host.isEmpty())
                .map(host -> host.toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        return host -> hosts.contains(host.toLowerCase(Locale.ROOT));
    }

    static Predicate<String> configuredMcpH2cHosts() {
        // Preserve the prior opt-in configuration during rolling upgrades.
        String legacy = RuntimeSettings.getenv("CLEVER_MCP_TOOL_CALL_TRANSPORT");
        return legacy != null && "apache-h2c".equals(legacy.strip()) ? host -> true : configuredH2cHosts();
    }

    @FunctionalInterface
    public interface BeforeDispatch {
        void check() throws Exception;
    }

    public record Response(int statusCode, HttpHeaders headers, byte[] body) {}

    private final ExecutorService workers = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("clever-upstream-http-", 0).factory());
    private final ApacheHttpRuntime runtime;
    private final boolean ownsRuntime;
    private final ApacheHttpRuntime.Profile profile;
    private final Duration connectTimeout;
    private final boolean boundConnectionPhase;
    private final ProxySelector proxySelector;
    private final Predicate<String> h2cHosts;
    private final Lookup lookup;
    // Routes whose lookup is still running, so closing the transport can fail them without waiting for DNS.
    private final Set<CompletableFuture<HttpRoute>> resolving = ConcurrentHashMap.newKeySet();

    @FunctionalInterface
    interface Lookup {
        InetAddress resolve(String host) throws IOException;
    }

    public ApacheAsyncHttpTransport(
            int threads, Duration connectTimeout, SSLContext sslContext, ProxySelector proxySelector, boolean h2c) {
        this(threads, connectTimeout, sslContext, proxySelector, host -> h2c);
    }

    public ApacheAsyncHttpTransport(
            int threads,
            Duration connectTimeout,
            SSLContext sslContext,
            ProxySelector proxySelector,
            Predicate<String> h2cHosts) {
        this(threads, connectTimeout, sslContext, proxySelector, h2cHosts, InetAddress::getByName);
    }

    ApacheAsyncHttpTransport(
            int threads,
            Duration connectTimeout,
            SSLContext sslContext,
            ProxySelector proxySelector,
            Predicate<String> h2cHosts,
            Lookup lookup) {
        this(new ApacheHttpRuntime(threads), true, connectTimeout, sslContext, proxySelector, h2cHosts, lookup, false);
    }

    public ApacheAsyncHttpTransport(
            Duration connectTimeout, SSLContext sslContext, ProxySelector proxySelector, Predicate<String> h2cHosts) {
        this(
                new ApacheHttpRuntime(),
                true,
                connectTimeout,
                sslContext,
                proxySelector,
                h2cHosts,
                InetAddress::getByName,
                false);
    }

    public ApacheAsyncHttpTransport(
            ApacheHttpRuntime runtime,
            Duration connectTimeout,
            SSLContext sslContext,
            ProxySelector proxySelector,
            Predicate<String> h2cHosts) {
        this(runtime, false, connectTimeout, sslContext, proxySelector, h2cHosts, InetAddress::getByName, false);
    }

    ApacheAsyncHttpTransport(
            ApacheHttpRuntime runtime, Duration connectTimeout, SSLContext sslContext, ProxySelector proxySelector) {
        this(
                runtime,
                false,
                connectTimeout,
                sslContext,
                proxySelector,
                configuredH2cHosts("CLEVER_AUXILIARY_H2C_HOSTS"),
                InetAddress::getByName,
                true);
    }

    static ApacheAsyncHttpTransport directPinned(
            ApacheHttpRuntime runtime, Duration connectTimeout, SSLContext sslContext, Lookup lookup) {
        return new ApacheAsyncHttpTransport(
                runtime, false, connectTimeout, sslContext, null, host -> false, lookup, true);
    }

    private ApacheAsyncHttpTransport(
            ApacheHttpRuntime runtime,
            boolean ownsRuntime,
            Duration connectTimeout,
            SSLContext sslContext,
            ProxySelector proxySelector,
            Predicate<String> h2cHosts,
            Lookup lookup,
            boolean boundConnectionPhase) {
        this.runtime = runtime;
        this.ownsRuntime = ownsRuntime;
        this.connectTimeout = connectTimeout;
        this.boundConnectionPhase = boundConnectionPhase;
        this.proxySelector = proxySelector;
        this.h2cHosts = h2cHosts;
        this.lookup = lookup;
        profile = runtime.openProfile(
                connectTimeout,
                sslContext,
                h2cHosts,
                TlsConfig.custom()
                        .setHandshakeTimeout(Timeout.of(connectTimeout))
                        .build(),
                Integer.MAX_VALUE,
                (host, context) -> exchange(context).route(),
                this::beforeWrite);
    }

    public Response send(
            HttpRequest request,
            byte[] body,
            Duration deadline,
            int maxBytes,
            BeforeDispatch check,
            Runnable dispatched)
            throws Exception {
        var future = sendAsync(request, body, deadline, maxBytes, check, dispatched);
        try {
            return future.get();
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof TimeoutException)
                throw new HttpTimeoutException("HTTP response body exceeded request deadline");
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw new IOException("HTTP request failed", cause);
        }
    }

    public CompletableFuture<Response> sendAsync(
            HttpRequest request,
            byte[] body,
            Duration deadline,
            int maxBytes,
            BeforeDispatch check,
            Runnable dispatched) {
        if (deadline.isZero() || deadline.isNegative()) throw new IllegalArgumentException("deadline must be positive");
        if (maxBytes <= 0) throw new IllegalArgumentException("maxBytes must be positive");
        long now = System.nanoTime();
        long expires = now + deadline.toNanos();
        var result = new CompletableFuture<Response>().orTimeout(deadline.toNanos(), TimeUnit.NANOSECONDS);
        var resolved = new CompletableFuture<HttpRoute>();
        ConnectionDeadline connection = boundConnectionPhase
                ? new ConnectionDeadline(now + connectTimeout.toNanos(), new CompletableFuture<>())
                : null;
        if (connection == null) {
            // The MCP and Local Tool profile keeps its existing DNS budget.
            resolved.orTimeout(Math.min(deadline.toNanos(), connectTimeout.toNanos()), TimeUnit.NANOSECONDS);
        } else {
            // Apache detects transport timeouts on selector ticks. Race connection setup against its own deadline.
            connection
                    .ready()
                    .orTimeout(connectTimeout.toNanos(), TimeUnit.NANOSECONDS)
                    .whenComplete((ready, failure) -> {
                        if (failure != null) result.completeExceptionally(connectTimeout());
                    });
        }
        // Track the lookup before it is submitted, so a concurrent close can never miss it.
        resolving.add(resolved);
        resolved.whenComplete((route, failure) -> {
            resolving.remove(resolved);
            if (failure != null) result.completeExceptionally(failure);
        });
        final Future<?> opening;
        try {
            opening = workers.submit(() -> {
                try {
                    var route = route(request.uri());
                    // A close during the lookup must not let a late resolution open a new exchange.
                    if (workers.isShutdown()) throw new InterruptedIOException("HTTP transport closed");
                    resolved.complete(route);
                } catch (Exception | Error failure) {
                    resolved.completeExceptionally(failure);
                }
                if (!result.isDone() && !resolved.isCompletedExceptionally()) {
                    open(request, body, maxBytes, check, dispatched, expires, resolved.join(), result, connection);
                }
            });
        } catch (RejectedExecutionException closed) {
            resolved.completeExceptionally(closed);
            throw closed;
        }
        result.whenComplete((ignored, failure) -> {
            if (connection != null) connection.ready().complete(null);
            if (timedOut(failure) || result.isCancelled()) {
                resolved.cancel(false);
                opening.cancel(true);
            }
        });
        return result;
    }

    private void open(
            HttpRequest request,
            byte[] body,
            int maxBytes,
            BeforeDispatch check,
            Runnable dispatched,
            long expires,
            HttpRoute route,
            CompletableFuture<Response> result,
            ConnectionDeadline connection) {
        try {
            long remaining = expires - System.nanoTime();
            if (result.isDone() || remaining <= 0) {
                result.completeExceptionally(new TimeoutException());
                return;
            }
            var context = HttpClientContext.create();
            context.setAttribute(
                    EXCHANGE, new Exchange(route, result, expires, check, dispatched, new AtomicBoolean(), connection));
            context.setRequestConfig(RequestConfig.custom()
                    .setAuthenticationEnabled(false)
                    .setHardCancellationEnabled(true)
                    .setConnectionRequestTimeout(Timeout.ofNanoseconds(remaining))
                    .setResponseTimeout(Timeout.ofNanoseconds(remaining))
                    .build());
            var outgoing = new BasicHttpRequest(request.method(), request.uri());
            request.headers().map().forEach((name, values) -> values.forEach(value -> outgoing.addHeader(name, value)));
            var producer =
                    new BasicRequestProducer(outgoing, body == null ? null : AsyncEntityProducers.create(body, null));
            var network = profile.execute(
                    producer, new ApacheBufferedResponse<>(maxBytes, Response::new), context, new FutureCallback<>() {
                        @Override
                        public void completed(Response response) {
                            result.complete(response);
                        }

                        @Override
                        public void failed(Exception failure) {
                            if (connection != null && failure instanceof SocketTimeoutException) {
                                result.completeExceptionally(
                                        connection.ready().isDone()
                                                ? new HttpTimeoutException(
                                                        "HTTP response body exceeded request deadline")
                                                : connectTimeout());
                            } else {
                                result.completeExceptionally(failure);
                            }
                        }

                        @Override
                        public void cancelled() {
                            result.cancel(false);
                        }
                    });
            result.whenComplete((ignored, failure) -> {
                if (timedOut(failure) || result.isCancelled()) network.cancel(true);
            });
        } catch (Exception | Error failure) {
            result.completeExceptionally(failure);
        }
    }

    private HttpRoute route(URI uri) throws IOException {
        HttpHost target = HttpHost.create(uri);
        boolean secure = "https".equalsIgnoreCase(target.getSchemeName());
        int port = target.getPort() == -1 ? (secure ? 443 : 80) : target.getPort();
        var proxies = proxySelector == null ? List.<Proxy>of() : proxySelector.select(uri);
        if (proxies != null && !proxies.isEmpty() && proxies.getFirst().type() == Proxy.Type.HTTP) {
            if (!secure && h2cHosts.test(target.getHostName()))
                throw new IOException("Apache h2c prior knowledge requires a direct upstream");
            if (!(proxies.getFirst().address() instanceof InetSocketAddress proxy))
                throw new IOException("Invalid HTTP proxy address");
            InetAddress address = proxy.isUnresolved() ? lookup.resolve(proxy.getHostString()) : proxy.getAddress();
            return new HttpRoute(
                    new HttpHost(target.getSchemeName(), target.getHostName(), port),
                    null,
                    new HttpHost("http", address, proxy.getHostString(), proxy.getPort()),
                    secure);
        }
        // Keep the logical host for Host/SNI and give the connection operator a resolved peer.
        var direct =
                new HttpHost(target.getSchemeName(), lookup.resolve(target.getHostName()), target.getHostName(), port);
        return new HttpRoute(direct, null, secure);
    }

    private void beforeWrite(
            org.apache.hc.core5.http.HttpRequest request,
            AsyncEntityProducer entity,
            AsyncExecChain.Scope scope,
            AsyncExecChain chain,
            AsyncExecCallback callback) {
        Exchange exchange = exchange(scope.clientContext);
        if (exchange.connection() != null && !exchange.connection().established()) {
            scope.execRuntime.markConnectionNonReusable();
            callback.failed(connectTimeout());
            return;
        }
        try {
            var fenceTask = workers.submit(() -> {
                try {
                    exchange.ensureActive();
                    if (!exchange.started().compareAndSet(false, true))
                        throw new IOException("HTTP request replay refused");
                    exchange.check().check();
                    exchange.ensureActive();
                    if (scope.cancellableDependency.isCancelled())
                        throw new InterruptedIOException("HTTP request cancelled");
                    exchange.dispatched().run();
                    chain.proceed(request, entity, scope, callback);
                } catch (Exception failure) {
                    scope.execRuntime.markConnectionNonReusable();
                    callback.failed(failure);
                } catch (Error failure) {
                    scope.execRuntime.markConnectionNonReusable();
                    exchange.result().completeExceptionally(failure);
                    callback.failed(new IOException("HTTP dispatch failed", failure));
                }
            });
            exchange.result().whenComplete((ignored, failure) -> {
                if (timedOut(failure) || exchange.result().isCancelled()) fenceTask.cancel(true);
            });
        } catch (RejectedExecutionException closed) {
            callback.failed(closed);
        }
    }

    private static Exchange exchange(HttpContext context) {
        return (Exchange) context.getAttribute(EXCHANGE);
    }

    private record Exchange(
            HttpRoute route,
            CompletableFuture<Response> result,
            long expires,
            BeforeDispatch check,
            Runnable dispatched,
            AtomicBoolean started,
            ConnectionDeadline connection) {
        void ensureActive() throws IOException {
            if (result.isDone()) throw new InterruptedIOException("HTTP request cancelled");
            if (expires - System.nanoTime() <= 0)
                throw new HttpTimeoutException("HTTP response body exceeded request deadline");
        }
    }

    private static boolean timedOut(Throwable failure) {
        return failure instanceof TimeoutException || failure instanceof HttpTimeoutException;
    }

    private static HttpConnectTimeoutException connectTimeout() {
        return new HttpConnectTimeoutException("HTTP connection timed out");
    }

    private record ConnectionDeadline(long expires, CompletableFuture<Void> ready) {
        boolean established() {
            if (expires - System.nanoTime() <= 0) ready.completeExceptionally(new TimeoutException());
            return ready.complete(null) || !ready.isCompletedExceptionally();
        }
    }

    public static boolean isResponseLimitFailure(Throwable failure) {
        return ApacheBufferedResponse.isLimitFailure(failure);
    }

    @Override
    public void close() {
        workers.shutdownNow();
        // DNS may ignore interruption. Isolate each completion because a caller callback can wait for close().
        for (var pending : resolving)
            Thread.startVirtualThread(
                    () -> pending.completeExceptionally(new InterruptedIOException("HTTP transport closed")));
        try {
            profile.close();
        } finally {
            if (ownsRuntime) runtime.close();
        }
    }
}
