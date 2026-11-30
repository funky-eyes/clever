package icu.funkye.clever.upstream;

import icu.funkye.clever.config.RuntimeSettings;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.async.AsyncExecCallback;
import org.apache.hc.client5.http.async.AsyncExecChain;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.ChainElement;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.EntityDetails;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.message.BasicHttpRequest;
import org.apache.hc.core5.http.nio.AsyncEntityProducer;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.http.nio.CapacityChannel;
import org.apache.hc.core5.http.nio.entity.AsyncEntityProducers;
import org.apache.hc.core5.http.nio.support.BasicRequestProducer;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.reactor.IOReactorConfig;
import org.apache.hc.core5.util.Timeout;

import javax.net.ssl.SSLContext;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Apache NIO transport for a single federated Tool dispatch. */
final class ApacheMcpToolTransport implements AutoCloseable {
    static final String SETTING = "CLEVER_MCP_TOOL_CALL_TRANSPORT";
    private static final String EXCHANGE = "clever.mcp.tool-exchange";
    private static final int MAX_CONNECTIONS = 2048;

    enum Mode {
        REACTOR,
        APACHE,
        APACHE_H2C;

        static Mode fromSettings() {
            return parse(RuntimeSettings.getenv(SETTING));
        }

        static Mode parse(String value) {
            if (value == null || value.isBlank()) return REACTOR;
            return switch (value.strip()) {
                case "reactor" -> REACTOR;
                case "apache" -> APACHE;
                case "apache-h2c" -> APACHE_H2C;
                default -> throw new IllegalArgumentException(SETTING + " must be reactor, apache, or apache-h2c");
            };
        }
    }

    @FunctionalInterface
    interface BeforeDispatch {
        void check() throws Exception;
    }

    record Response(int statusCode, HttpHeaders headers, byte[] body) {}

    private final ExecutorService workers = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("clever-apache-mcp-", 0).factory());
    private final CloseableHttpAsyncClient client;
    private final ProxySelector proxySelector;
    private final boolean h2c;

    ApacheMcpToolTransport(
            int threads, Duration connectTimeout, SSLContext sslContext, ProxySelector proxySelector, boolean h2c) {
        this.proxySelector = proxySelector;
        this.h2c = h2c;
        Timeout timeout = Timeout.of(connectTimeout);
        TlsConfig priorKnowledge = TlsConfig.custom()
                .setVersionPolicy(HttpVersionPolicy.FORCE_HTTP_2)
                .build();
        var pool = PoolingAsyncClientConnectionManagerBuilder.create()
                .setMaxConnTotal(MAX_CONNECTIONS)
                .setMaxConnPerRoute(MAX_CONNECTIONS)
                .setDefaultConnectionConfig(
                        ConnectionConfig.custom().setConnectTimeout(timeout).build())
                .setTlsConfigResolver(host ->
                        h2c && "http".equalsIgnoreCase(host.getSchemeName()) ? priorKnowledge : TlsConfig.DEFAULT)
                .setTlsStrategy(ClientTlsStrategyBuilder.create()
                        .setSslContext(sslContext)
                        .buildAsync())
                .build();
        client = HttpAsyncClients.custom()
                .setConnectionManager(pool)
                .setIOReactorConfig(
                        IOReactorConfig.custom().setIoThreadCount(threads).build())
                .setRoutePlanner((host, context) -> exchange(context).route())
                .addExecInterceptorBefore(ChainElement.MAIN_TRANSPORT.name(), "clever-tool-fence", this::beforeWrite)
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .disableCookieManagement()
                .disableContentCompression()
                .build();
        client.start();
    }

    Response send(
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

    CompletableFuture<Response> sendAsync(
            HttpRequest request,
            byte[] body,
            Duration deadline,
            int maxBytes,
            BeforeDispatch check,
            Runnable dispatched) {
        if (deadline.isZero() || deadline.isNegative()) throw new IllegalArgumentException("deadline must be positive");
        if (maxBytes <= 0) throw new IllegalArgumentException("maxBytes must be positive");
        long expires = System.nanoTime() + deadline.toNanos();
        var result = new CompletableFuture<Response>().orTimeout(deadline.toNanos(), TimeUnit.NANOSECONDS);
        // Resolve the target or proxy before giving the request to Apache's I/O threads.
        var opening = workers.submit(() -> open(request, body, maxBytes, check, dispatched, expires, result));
        result.whenComplete((ignored, failure) -> {
            if (failure instanceof TimeoutException || result.isCancelled()) opening.cancel(true);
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
            CompletableFuture<Response> result) {
        try {
            var route = route(request.uri());
            long remaining = expires - System.nanoTime();
            if (result.isDone() || remaining <= 0) {
                result.completeExceptionally(new TimeoutException());
                return;
            }
            var context = HttpClientContext.create();
            context.setAttribute(
                    EXCHANGE, new Exchange(route, result, expires, check, dispatched, new AtomicBoolean()));
            context.setRequestConfig(RequestConfig.custom()
                    .setAuthenticationEnabled(false)
                    .setHardCancellationEnabled(true)
                    .setConnectionRequestTimeout(Timeout.ofNanoseconds(remaining))
                    .setResponseTimeout(Timeout.ofNanoseconds(remaining))
                    .build());
            var outgoing = new BasicHttpRequest(request.method(), request.uri());
            request.headers().map().forEach((name, values) -> values.forEach(value -> outgoing.addHeader(name, value)));
            var producer =
                    new BasicRequestProducer(outgoing, AsyncEntityProducers.create(body, ContentType.APPLICATION_JSON));
            var network = client.execute(producer, new BoundedResponse(maxBytes), context, new FutureCallback<>() {
                @Override
                public void completed(Response response) {
                    result.complete(response);
                }

                @Override
                public void failed(Exception failure) {
                    result.completeExceptionally(failure);
                }

                @Override
                public void cancelled() {
                    result.cancel(false);
                }
            });
            result.whenComplete((ignored, failure) -> {
                if (failure instanceof TimeoutException || result.isCancelled()) network.cancel(true);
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
            if (h2c && !secure) throw new IOException("Apache h2c prior knowledge requires a direct upstream");
            if (!(proxies.getFirst().address() instanceof InetSocketAddress proxy))
                throw new IOException("Invalid HTTP proxy address");
            InetAddress address =
                    proxy.isUnresolved() ? InetAddress.getByName(proxy.getHostString()) : proxy.getAddress();
            return new HttpRoute(
                    new HttpHost(target.getSchemeName(), target.getHostName(), port),
                    null,
                    new HttpHost("http", address, proxy.getHostString(), proxy.getPort()),
                    secure);
        }
        // Keep the logical host for Host/SNI and give the connection operator a resolved peer.
        var direct = new HttpHost(
                target.getSchemeName(), InetAddress.getByName(target.getHostName()), target.getHostName(), port);
        return new HttpRoute(direct, null, secure);
    }

    private void beforeWrite(
            org.apache.hc.core5.http.HttpRequest request,
            AsyncEntityProducer entity,
            AsyncExecChain.Scope scope,
            AsyncExecChain chain,
            AsyncExecCallback callback) {
        Exchange exchange = exchange(scope.clientContext);
        try {
            workers.execute(() -> {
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
            AtomicBoolean started) {
        void ensureActive() throws IOException {
            if (result.isDone()) throw new InterruptedIOException("HTTP request cancelled");
            if (expires - System.nanoTime() <= 0)
                throw new HttpTimeoutException("HTTP response body exceeded request deadline");
        }
    }

    static boolean isResponseLimitFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof LimitExceeded) return true;
        }
        return false;
    }

    private static final class LimitExceeded extends IOException {
        LimitExceeded() {
            super("HTTP response exceeded configured maximum");
        }
    }

    private static final class BoundedResponse implements AsyncResponseConsumer<Response> {
        private final int limit;
        private int status;
        private HttpHeaders headers;
        private ByteArrayOutputStream body;
        private FutureCallback<Response> callback;

        BoundedResponse(int limit) {
            this.limit = limit;
        }

        @Override
        public void consumeResponse(
                HttpResponse response, EntityDetails entity, HttpContext context, FutureCallback<Response> callback)
                throws IOException {
            this.callback = callback;
            status = response.getCode();
            var values = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
            for (Header header : response.getHeaders())
                values.computeIfAbsent(header.getName(), ignored -> new ArrayList<>())
                        .add(header.getValue());
            headers = HttpHeaders.of(values, (name, value) -> true);
            if (entity == null) {
                callback.completed(new Response(status, headers, new byte[0]));
                return;
            }
            long length = entity.getContentLength();
            if (length > limit) throw new LimitExceeded();
            body = new ByteArrayOutputStream((int) (length < 0 ? Math.min(256, limit) : Math.min(8192, length)));
        }

        @Override
        public void informationResponse(HttpResponse response, HttpContext context) {}

        @Override
        public void updateCapacity(CapacityChannel channel) throws IOException {
            // Allow one extra byte at the limit so an oversized chunk fails instead of stalling.
            channel.update((int) Math.min(8192L, (long) limit - body.size() + 1));
        }

        @Override
        public void consume(ByteBuffer data) throws IOException {
            int size = data.remaining();
            if (size > limit - body.size()) throw new LimitExceeded();
            if (data.hasArray()) {
                body.write(data.array(), data.arrayOffset() + data.position(), size);
                data.position(data.limit());
            } else {
                byte[] chunk = new byte[size];
                data.get(chunk);
                body.writeBytes(chunk);
            }
        }

        @Override
        public void streamEnd(List<? extends Header> trailers) {
            callback.completed(new Response(status, headers, body.toByteArray()));
        }

        @Override
        public void failed(Exception failure) {
            if (callback != null) callback.failed(failure);
        }

        @Override
        public void releaseResources() {
            body = null;
        }
    }

    @Override
    public void close() {
        try {
            client.close(CloseMode.IMMEDIATE);
        } finally {
            workers.shutdownNow();
        }
    }
}
