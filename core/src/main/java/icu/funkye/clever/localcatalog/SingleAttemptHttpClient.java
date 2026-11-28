package icu.funkye.clever.localcatalog;

import icu.funkye.clever.routing.ForwardedForContext;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpMethod;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** Sends each prepared outbound HTTP request at most once. */
public final class SingleAttemptHttpClient implements AutoCloseable {
    public record Response(int statusCode, HttpHeaders headers, byte[] body) {}

    @FunctionalInterface
    public interface BeforeDispatch {
        void check() throws Exception;
    }

    private static final class FenceDenied extends RuntimeException {
        FenceDenied() {
            super("pre-dispatch authorization failed");
        }
    }

    private static final class LimitExceeded extends IOException {
        LimitExceeded() {
            super("HTTP response exceeded configured maximum");
        }
    }

    private static final class OffloadedJdkSslContext extends io.netty.handler.ssl.JdkSslContext {
        private final java.util.concurrent.Executor executor;

        OffloadedJdkSslContext(
                javax.net.ssl.SSLContext sslContext,
                io.netty.handler.ssl.ApplicationProtocolConfig alpn,
                java.util.concurrent.Executor executor) {
            super(
                    sslContext,
                    true,
                    null,
                    io.netty.handler.ssl.IdentityCipherSuiteFilter.INSTANCE,
                    alpn,
                    io.netty.handler.ssl.ClientAuth.NONE);
            this.executor = executor;
        }

        @Override
        protected io.netty.handler.ssl.SslHandler newHandler(
                io.netty.buffer.ByteBufAllocator allocator, boolean startTls) {
            return super.newHandler(allocator, startTls, executor);
        }

        @Override
        protected io.netty.handler.ssl.SslHandler newHandler(
                io.netty.buffer.ByteBufAllocator allocator, String host, int port, boolean startTls) {
            return super.newHandler(allocator, host, port, startTls, executor);
        }
    }

    private static final class TlsInactiveGuard extends io.netty.channel.ChannelInboundHandlerAdapter {
        @Override
        public void channelInactive(io.netty.channel.ChannelHandlerContext context) {
            var ssl = context.pipeline().get(io.netty.handler.ssl.SslHandler.class);
            if (ssl != null && !ssl.handshakeFuture().isSuccess())
                context.pipeline().remove(ssl);
            context.fireChannelInactive();
        }
    }

    private static final class TlsCloseGuard extends io.netty.channel.ChannelOutboundHandlerAdapter {
        @Override
        public void close(io.netty.channel.ChannelHandlerContext context, io.netty.channel.ChannelPromise promise) {
            var ssl = context.pipeline().get(io.netty.handler.ssl.SslHandler.class);
            if (ssl != null && !ssl.handshakeFuture().isDone())
                context.pipeline().remove(ssl);
            context.close(promise);
        }
    }

    public static boolean isResponseLimitFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof LimitExceeded) return true;
        }
        return false;
    }

    private final SelectedClientLoops loops;
    private final ConnectionProvider pool;
    private final AsyncJdkAddressResolverGroup resolver;
    private final java.util.concurrent.ExecutorService fenceExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final java.util.concurrent.ExecutorService tlsExecutor = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("clever-tls-task-", 0).factory());
    private final Scheduler fenceScheduler = Schedulers.fromExecutorService(fenceExecutor);
    private final HttpClient http;
    private final HttpClient https;
    private final HttpClient forwardProxy;
    private final java.net.ProxySelector proxySelector;

    public SingleAttemptHttpClient(int threads, Duration connectTimeout, javax.net.ssl.SSLContext sslContext) {
        this(threads, connectTimeout, sslContext, java.net.ProxySelector.getDefault());
    }

    public SingleAttemptHttpClient(
            int threads,
            Duration connectTimeout,
            javax.net.ssl.SSLContext sslContext,
            java.net.ProxySelector proxySelector) {
        this(threads, connectTimeout, sslContext, proxySelector, HttpProtocol.HTTP11, HttpProtocol.H2C);
    }

    public SingleAttemptHttpClient(
            int threads,
            Duration connectTimeout,
            javax.net.ssl.SSLContext sslContext,
            java.net.ProxySelector proxySelector,
            HttpProtocol... cleartextProtocols) {
        this.proxySelector = proxySelector;
        resolver = new AsyncJdkAddressResolverGroup(connectTimeout);
        loops = new SelectedClientLoops(threads);
        pool = ConnectionProvider.builder("clever-local-tool")
                .maxConnections(Integer.MAX_VALUE)
                .pendingAcquireMaxCount(-1)
                .build();
        HttpClient base = HttpClient.create(pool)
                .disableRetry(true)
                .followRedirect(false)
                .runOn(loops, true)
                .doOnChannelInit((observer, channel, remote) -> {
                    if (channel.pipeline().get("reactor.left.sslHandler") != null) {
                        channel.pipeline()
                                .addBefore("reactor.left.sslHandler", "clever-tls-inactive", new TlsInactiveGuard());
                    }
                    channel.pipeline().addLast("clever-tls-abort", new TlsCloseGuard());
                })
                .resolver(resolver)
                .option(
                        io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS,
                        Math.toIntExact(Math.min(Integer.MAX_VALUE, connectTimeout.toMillis())));
        http = base.protocol(cleartextProtocols);
        var handler = new ForwardProxyRequestHandler();
        forwardProxy = base.protocol(HttpProtocol.HTTP11)
                .doOnConnected(connection -> connection.addHandlerLast("forward-proxy-target", handler));
        var alpn = new io.netty.handler.ssl.ApplicationProtocolConfig(
                io.netty.handler.ssl.ApplicationProtocolConfig.Protocol.ALPN,
                io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                "h2",
                "http/1.1");
        var nettySsl = new OffloadedJdkSslContext(sslContext, alpn, tlsExecutor);
        https = base.protocol(HttpProtocol.HTTP11, HttpProtocol.H2).secure(spec -> spec.sslContext(nettySsl));
    }

    public Response send(HttpRequest request, Duration deadline, int maxBytes, BeforeDispatch check) throws Exception {
        if (maxBytes <= 0 || deadline.isNegative() || deadline.isZero()) throw new IllegalArgumentException();
        HttpRequest outboundRequest = ForwardedForContext.prepare(request);
        var failure = new AtomicReference<Throwable>();
        boolean secure = "https".equalsIgnoreCase(outboundRequest.uri().getScheme());
        java.net.Proxy proxy = null;
        if (proxySelector != null) {
            var choices = proxySelector.select(outboundRequest.uri());
            if (choices != null && !choices.isEmpty() && choices.getFirst().type() == java.net.Proxy.Type.HTTP) {
                proxy = choices.getFirst();
            }
        }
        boolean forwarding = proxy != null && !secure;
        HttpClient selected = secure ? https : (forwarding ? forwardProxy : http);
        String requestUri = outboundRequest.uri().toASCIIString();
        if (proxy != null) {
            if (!(proxy.address() instanceof java.net.InetSocketAddress address)) {
                throw new IllegalArgumentException("invalid HTTP proxy address");
            }
            if (secure) {
                selected = selected.proxy(spec -> spec.type(reactor.netty.transport.ProxyProvider.Proxy.HTTP)
                        .address(address));
            } else {
                requestUri = new java.net.URI("http", null, address.getHostString(), address.getPort(), "/", null, null)
                        .toASCIIString();
            }
        }
        var outbound = selected.headers(headers -> {
                    outboundRequest
                            .headers()
                            .map()
                            .forEach((name, values) -> values.forEach(value -> headers.add(name, value)));
                    if (forwarding) headers.set("Host", outboundRequest.uri().getRawAuthority());
                    outboundRequest.bodyPublisher().ifPresent(body -> {
                        if (body.contentLength() >= 0) headers.set("Content-Length", body.contentLength());
                    });
                })
                .request(HttpMethod.valueOf(outboundRequest.method()))
                .uri(requestUri)
                .send((ignored, out) -> {
                    var channel = new AtomicReference<io.netty.channel.Channel>();
                    out.withConnection(connection -> channel.set(connection.channel()));
                    Mono<Void> fence = Mono.fromRunnable(() -> {
                        try {
                            if (check != null) check.check();
                        } catch (Throwable denied) {
                            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                    "core/src/main/java/icu/funkye/clever/localcatalog/SingleAttemptHttpClient.java:206",
                                    denied);
                            failure.set(denied);
                            throw new FenceDenied();
                        }
                    });
                    return fence.subscribeOn(fenceScheduler)
                            .publishOn(Schedulers.fromExecutor(channel.get().eventLoop()))
                            .doFinally(signal -> {
                                if (signal == reactor.core.publisher.SignalType.ON_ERROR)
                                    channel.get().close();
                            })
                            .then(Mono.defer(() -> {
                                if (forwarding) {
                                    ForwardProxyRequestHandler.setTarget(
                                            channel.get(), outboundRequest.uri().toASCIIString());
                                }
                                Mono<Void> sendBody = outboundRequest
                                        .bodyPublisher()
                                        .<Mono<Void>>map(body -> out.send(JdkFlowAdapter.flowPublisherToFlux(body)
                                                        .map(Unpooled::wrappedBuffer))
                                                .then())
                                        .orElseGet(() -> out.send(Mono.just(Unpooled.EMPTY_BUFFER))
                                                .then());
                                return sendBody.doFinally(signal -> {
                                    if (forwarding
                                            && channel.get()
                                                            .attr(ForwardProxyRequestHandler.TARGET)
                                                            .getAndSet(null)
                                                    != null) {
                                        channel.get().close();
                                    }
                                });
                            }));
                });
        var future = outbound.response((response, body) -> {
                    Map<String, List<String>> headers = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                    response.responseHeaders()
                            .forEach(entry -> headers.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>())
                                    .add(entry.getValue()));
                    var bytes = new ByteArrayOutputStream();
                    return body.handle((buffer, sink) -> {
                                int available = buffer.readableBytes();
                                if (available > maxBytes - bytes.size()) {
                                    sink.error(new LimitExceeded());
                                    return;
                                }
                                byte[] part = new byte[available];
                                buffer.readBytes(part);
                                bytes.writeBytes(part);
                                sink.next(Boolean.TRUE);
                            })
                            .then(Mono.fromSupplier(() -> new Response(
                                    response.status().code(),
                                    HttpHeaders.of(headers, (name, value) -> true),
                                    bytes.toByteArray())));
                })
                .single()
                .toFuture();
        try {
            return future.get(deadline.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException timeout) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/SingleAttemptHttpClient.java:268", timeout);
            future.cancel(true);
            throw new HttpTimeoutException("HTTP response body exceeded request deadline");
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/SingleAttemptHttpClient.java:273", interrupted);
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (ExecutionException failed) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/SingleAttemptHttpClient.java:279", failed);
            Throwable cause = failure.get() == null ? failed.getCause() : failure.get();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw new IOException("HTTP request failed", cause);
        }
    }

    @Override
    public void close() {
        try {
            pool.disposeLater().block(Duration.ofSeconds(5));
        } finally {
            fenceScheduler.dispose();
            fenceExecutor.shutdownNow();
            tlsExecutor.shutdownNow();
            resolver.close();
            loops.close();
        }
    }
}
