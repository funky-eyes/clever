package icu.funkye.clever.localcatalog;

import icu.funkye.clever.localcatalog.ExperimentalOutboundExchange.NonBlockingPermit;
import icu.funkye.clever.localcatalog.ExperimentalOutboundExchange.Request;
import icu.funkye.clever.localcatalog.ExperimentalOutboundExchange.Response;
import icu.funkye.clever.logging.CaughtExceptionLogger;
import icu.funkye.clever.server.TransportSelection;
import icu.funkye.clever.server.TransportSelector;
import icu.funkye.clever.upstream.McpUpstreamClient;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.ReferenceCountUtil;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.http.HttpTimeoutException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Experimental HTTP/1.x single-attempt primitive. Not wired into production.
 * Callers must supply an already policy-validated resolved peer. This prototype
 * intentionally has no HTTP/2, proxy, DNS lookup, pooling, or retry.
 */
final class ExperimentalHttp1SingleAttemptTransport implements AutoCloseable {
    private final TransportSelection transport = TransportSelector.select();
    private final MultiThreadIoEventLoopGroup loops = new MultiThreadIoEventLoopGroup(1, transport.ioHandlerFactory());
    private final ThreadPoolExecutor fences;
    private final ThreadPoolExecutor tlsTasks;
    private final Set<CompletableFuture<Response>> inflight = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger admitted = new AtomicInteger();
    private final int admissionLimit;
    private final ExperimentalCompletionBoundary completions;
    private final SSLContext sslContext;

    ExperimentalHttp1SingleAttemptTransport() {
        this(2, 64);
    }

    ExperimentalHttp1SingleAttemptTransport(int fenceThreads, int fenceQueueCapacity) {
        this(fenceThreads, fenceQueueCapacity, Math.addExact(fenceThreads, fenceQueueCapacity));
    }

    ExperimentalHttp1SingleAttemptTransport(int fenceThreads, int fenceQueueCapacity, int admissionLimit) {
        this(fenceThreads, fenceQueueCapacity, admissionLimit, defaultSslContext());
    }

    ExperimentalHttp1SingleAttemptTransport(
            int fenceThreads, int fenceQueueCapacity, int admissionLimit, SSLContext sslContext) {
        this(fenceThreads, fenceQueueCapacity, admissionLimit, sslContext, 2, 64);
    }

    ExperimentalHttp1SingleAttemptTransport(
            int fenceThreads,
            int fenceQueueCapacity,
            int admissionLimit,
            SSLContext sslContext,
            int tlsThreads,
            int tlsQueueCapacity) {
        if (fenceThreads < 1 || fenceQueueCapacity < 1 || admissionLimit < 1 || tlsThreads < 1 || tlsQueueCapacity < 1)
            throw new IllegalArgumentException("Invalid fence executor size");
        this.admissionLimit = admissionLimit;
        this.completions = new ExperimentalCompletionBoundary(admissionLimit);
        this.sslContext = Objects.requireNonNull(sslContext);
        fences = new ThreadPoolExecutor(
                fenceThreads,
                fenceThreads,
                0,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(fenceQueueCapacity),
                runnable -> {
                    Thread thread = new Thread(runnable, "clever-experimental-http1-fence");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        tlsTasks = new ThreadPoolExecutor(
                tlsThreads,
                tlsThreads,
                0,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(tlsQueueCapacity),
                runnable -> {
                    Thread thread = new Thread(runnable, "clever-experimental-http1-tls");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static SSLContext defaultSslContext() {
        try {
            return SSLContext.getDefault();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Default TLS context is unavailable", unavailable);
        }
    }

    SslHandler tlsHandler(Request request, CompletableFuture<Response> result) {
        String host = request.tlsHost();
        SSLEngine engine = sslContext.createSSLEngine(host, request.peer().getPort());
        engine.setUseClientMode(true);
        SSLParameters parameters = engine.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        parameters.setApplicationProtocols(new String[] {"http/1.1"});
        if (!isIpLiteral(host)) {
            String sniHost = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
            parameters.setServerNames(List.of(new SNIHostName(sniHost)));
        }
        engine.setSSLParameters(parameters);
        SslHandler handler = new SslHandler(engine, runnable -> {
            FutureTask<Void> task = new FutureTask<>(runnable, null);
            result.whenComplete((ignored, error) -> {
                task.cancel(true);
                tlsTasks.remove(task);
            });
            if (result.isDone()) return;
            tlsTasks.execute(task);
            if (result.isDone()) {
                task.cancel(true);
                tlsTasks.remove(task);
            }
        });
        // The single full-request timer also covers connect and TLS. Netty's
        // separate 10-second default would otherwise reject longer deadlines.
        handler.setHandshakeTimeoutMillis(0);
        return handler;
    }

    private static boolean isIpLiteral(String host) {
        try {
            InetAddress.ofLiteral(host);
            return true;
        } catch (IllegalArgumentException invalidLiteral) {
            return false;
        }
    }

    int pendingFenceCount() {
        return fences.getQueue().size();
    }

    int admittedCount() {
        return admitted.get();
    }

    int pendingTlsTaskCount() {
        return tlsTasks.getQueue().size();
    }

    ExperimentalCompletionBoundary.Operation<Response> send(
            Request request, McpUpstreamClient.PreDispatchAuthorizationCheck fence, NonBlockingPermit permit) {
        Objects.requireNonNull(request);
        Objects.requireNonNull(fence);
        Objects.requireNonNull(permit);
        if (closed.get())
            return ExperimentalCompletionBoundary.Operation.failed(
                    new IllegalStateException("Experimental transport is closed"));
        ExperimentalCompletionBoundary.Ticket<Response> ticket;
        try {
            ticket = completions.acquire();
        } catch (RejectedExecutionException unavailable) {
            return ExperimentalCompletionBoundary.Operation.failed(unavailable);
        }
        if (ticket == null)
            return ExperimentalCompletionBoundary.Operation.failed(
                    new RejectedExecutionException("Experimental completion capacity reached"));
        CompletableFuture<Response> result = ticket.internal();
        while (true) {
            int current = admitted.get();
            if (current >= admissionLimit) {
                result.completeExceptionally(new RejectedExecutionException("Experimental transport is at capacity"));
                return ticket.operation();
            }
            if (admitted.compareAndSet(current, current + 1)) break;
        }
        CompletableFuture<Channel> channelReady = new CompletableFuture<>();
        result.whenComplete((ignored, error) -> channelReady.whenComplete((channel, failure) -> {
            if (channel == null) admitted.decrementAndGet();
            else {
                channel.closeFuture().addListener(closed -> admitted.decrementAndGet());
                Runnable close = () -> {
                    SslHandler ssl = channel.pipeline().get(SslHandler.class);
                    if (ssl != null && !ssl.handshakeFuture().isDone())
                        channel.pipeline().remove(ssl);
                    channel.close();
                };
                if (channel.eventLoop().inEventLoop()) close.run();
                else channel.eventLoop().execute(close);
            }
        }));
        inflight.add(result);
        result.whenComplete((ignored, error) -> inflight.remove(result));
        if (closed.get()) {
            result.completeExceptionally(new IllegalStateException("Experimental transport is closed"));
            channelReady.complete(null);
            return ticket.operation();
        }
        EventLoop loop;
        try {
            loop = loops.next();
        } catch (RuntimeException error) {
            result.completeExceptionally(error);
            channelReady.complete(null);
            return ticket.operation();
        }
        long timeoutNanos;
        try {
            timeoutNanos = request.deadline().toNanos();
        } catch (ArithmeticException error) {
            result.completeExceptionally(new IllegalArgumentException("Experimental deadline is too large"));
            channelReady.complete(null);
            return ticket.operation();
        }
        long started = System.nanoTime();
        try {
            var timer = loop.schedule(
                    () -> result.completeExceptionally(
                            new HttpTimeoutException("Experimental HTTP response deadline exceeded")),
                    timeoutNanos,
                    TimeUnit.NANOSECONDS);
            result.whenComplete((ignored, error) -> timer.cancel(false));
            ChannelFuture connect = new Bootstrap()
                    .group(loop)
                    .channelFactory(transport.clientChannelFactory())
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) Math.min(
                            Integer.MAX_VALUE, Math.max(1L, request.deadline().toMillis())))
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            if (request.tls()) channel.pipeline().addLast(tlsHandler(request, result));
                            channel.pipeline().addLast(new HttpClientCodec());
                            channel.pipeline()
                                    .addLast(new ResponseHandler(result, request.maxResponseBytes(), request.method()));
                        }
                    })
                    .connect(request.peer());
            Channel channel = connect.channel();
            channelReady.complete(channel);
            Runnable startFence = () -> {
                if (result.isDone()) return;
                FutureTask<Void> task = new FutureTask<>(
                        () -> {
                            try {
                                if (result.isDone()) return;
                                fence.check();
                                loop.execute(() -> {
                                    if (result.isDone()) return;
                                    if (System.nanoTime() - started >= timeoutNanos) {
                                        result.completeExceptionally(new HttpTimeoutException(
                                                "Experimental HTTP response deadline exceeded"));
                                        return;
                                    }
                                    try {
                                        byte[] outboundBody = request.body();
                                        var outbound = new DefaultFullHttpRequest(
                                                HttpVersion.HTTP_1_1,
                                                HttpMethod.valueOf(request.method()),
                                                request.path(),
                                                Unpooled.wrappedBuffer(outboundBody));
                                        try {
                                            request.headers().forEach((name, values) -> outbound.headers()
                                                    .add(name, values));
                                            outbound.headers().set(HttpHeaderNames.HOST, request.authority());
                                            outbound.headers().set(HttpHeaderNames.CONNECTION, "close");
                                            outbound.headers()
                                                    .setInt(HttpHeaderNames.CONTENT_LENGTH, outboundBody.length);
                                            if (result.isDone()) {
                                                ReferenceCountUtil.release(outbound);
                                                return;
                                            }
                                            permit.check();
                                            if (result.isDone()) {
                                                ReferenceCountUtil.release(outbound);
                                                return;
                                            }
                                            if (System.nanoTime() - started >= timeoutNanos) {
                                                ReferenceCountUtil.release(outbound);
                                                result.completeExceptionally(new HttpTimeoutException(
                                                        "Experimental HTTP response deadline exceeded"));
                                                return;
                                            }
                                        } catch (Exception error) {
                                            ReferenceCountUtil.release(outbound);
                                            throw error;
                                        }
                                        try {
                                            channel.writeAndFlush(outbound).addListener(sent -> {
                                                if (!sent.isSuccess())
                                                    result.completeExceptionally(new IOException(
                                                            "Experimental HTTP request write failed", sent.cause()));
                                            });
                                        } catch (RuntimeException error) {
                                            ReferenceCountUtil.release(outbound);
                                            throw error;
                                        }
                                    } catch (Exception error) {
                                        result.completeExceptionally(error);
                                    }
                                });
                            } catch (Exception error) {
                                result.completeExceptionally(error);
                            }
                        },
                        null);
                result.whenComplete((ignored, error) -> {
                    task.cancel(true);
                    fences.remove(task);
                });
                try {
                    if (result.isDone()) return;
                    fences.execute(task);
                    if (result.isDone()) {
                        task.cancel(true);
                        fences.remove(task);
                    }
                } catch (RejectedExecutionException error) {
                    result.completeExceptionally(error);
                }
            };
            connect.addListener(completed -> {
                if (!completed.isSuccess()) {
                    result.completeExceptionally(
                            new IOException("Experimental HTTP connection failed", completed.cause()));
                    return;
                }
                if (result.isDone()) return;
                if (!request.tls()) {
                    startFence.run();
                    return;
                }
                SslHandler handler = channel.pipeline().get(SslHandler.class);
                if (handler == null) {
                    result.completeExceptionally(new IOException("Experimental TLS handler unavailable"));
                    return;
                }
                handler.handshakeFuture().addListener(handshake -> {
                    if (!handshake.isSuccess()) {
                        failTlsHandshake(result, handshake.cause());
                    } else {
                        startFence.run();
                    }
                });
            });
        } catch (RuntimeException error) {
            result.completeExceptionally(error);
            channelReady.complete(null);
        }
        return ticket.operation();
    }

    private static void failTlsHandshake(CompletableFuture<Response> result, Throwable failure) {
        if (result.completeExceptionally(new IOException("Experimental TLS handshake failed"))) {
            CaughtExceptionLogger.error("ExperimentalHttp1SingleAttemptTransport#tlsHandshake", failure);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        completions.close();
        inflight.forEach(future -> future.completeExceptionally(new IOException("Experimental transport closed")));
        fences.shutdownNow();
        tlsTasks.shutdownNow();
        loops.shutdownGracefully(0, 2, TimeUnit.SECONDS);
    }

    private static final class ResponseHandler extends ChannelInboundHandlerAdapter {
        private final CompletableFuture<Response> result;
        private final int maxBytes;
        private final String method;
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private int status;
        private long expectedLength = -1;
        private Map<String, List<String>> headers;
        private boolean informational;

        ResponseHandler(CompletableFuture<Response> result, int maxBytes, String method) {
            this.result = result;
            this.maxBytes = maxBytes;
            this.method = method;
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object message) {
            try {
                if (!(message instanceof HttpObject http)
                        || !http.decoderResult().isSuccess()) {
                    result.completeExceptionally(new IOException("Malformed experimental HTTP response"));
                    return;
                }
                if (message instanceof HttpResponse response) {
                    int code = response.status().code();
                    if (headers != null || informational || code == 101) {
                        result.completeExceptionally(new IOException("Unsupported experimental HTTP response"));
                        return;
                    }
                    if (code < 200) {
                        informational = true;
                    } else {
                        status = code;
                        headers = new LinkedHashMap<>();
                        response.headers().forEach(entry -> headers.computeIfAbsent(
                                        entry.getKey().toLowerCase(Locale.ROOT), ignored -> new ArrayList<>())
                                .add(entry.getValue()));
                        String length = response.headers().get(HttpHeaderNames.CONTENT_LENGTH);
                        if (length != null && !"HEAD".equals(method) && status != 204 && status != 304) {
                            try {
                                expectedLength = Long.parseLong(length);
                            } catch (NumberFormatException error) {
                                throw new IOException("Invalid experimental response length");
                            }
                            if (expectedLength < 0 || expectedLength > maxBytes)
                                throw new IOException("Experimental response exceeds limit");
                        }
                    }
                }
                if (message instanceof HttpContent content) {
                    if (informational) {
                        if (content.content().isReadable() || !(content instanceof LastHttpContent)) {
                            throw new IOException("Malformed informational HTTP response");
                        }
                        informational = false;
                        return;
                    }
                    if (headers == null) throw new IOException("Missing experimental response headers");
                    ByteBuf bytes = content.content();
                    int count = bytes.readableBytes();
                    if (count > maxBytes - body.size()) throw new IOException("Experimental response exceeds limit");
                    byte[] part = new byte[count];
                    bytes.readBytes(part);
                    body.writeBytes(part);
                    if (message instanceof LastHttpContent) {
                        if (expectedLength >= 0 && expectedLength != body.size())
                            throw new IOException("Incomplete experimental response");
                        Map<String, List<String>> immutable = new LinkedHashMap<>();
                        headers.forEach((name, values) -> immutable.put(name, List.copyOf(values)));
                        result.complete(new Response(status, immutable, body.toByteArray()));
                    }
                }
            } catch (Exception error) {
                result.completeExceptionally(error);
            } finally {
                ReferenceCountUtil.release(message);
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) {
            result.completeExceptionally(new IOException("Experimental HTTP connection closed before response"));
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable error) {
            SslHandler ssl = context.pipeline().get(SslHandler.class);
            if (ssl != null && !ssl.handshakeFuture().isSuccess()) {
                failTlsHandshake(result, error);
            } else {
                result.completeExceptionally(new IOException("Experimental HTTP transport failed", error));
            }
        }
    }
}
