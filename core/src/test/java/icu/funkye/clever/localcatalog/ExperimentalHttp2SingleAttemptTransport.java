package icu.funkye.clever.localcatalog;

import icu.funkye.clever.localcatalog.ExperimentalOutboundExchange.NonBlockingPermit;
import icu.funkye.clever.localcatalog.ExperimentalOutboundExchange.Request;
import icu.funkye.clever.localcatalog.ExperimentalOutboundExchange.Response;
import icu.funkye.clever.logging.CaughtExceptionLogger;
import icu.funkye.clever.server.TransportSelection;
import icu.funkye.clever.server.TransportSelector;
import icu.funkye.clever.upstream.McpUpstreamClient;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http2.*;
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
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Isolated H2/TLS experiment. No production wiring, h2c, proxy, reconnect or replay. */
final class ExperimentalHttp2SingleAttemptTransport implements AutoCloseable {
    private final Request origin;
    private final SSLContext context;
    private final TransportSelection transport = TransportSelector.select();
    private final MultiThreadIoEventLoopGroup loops = new MultiThreadIoEventLoopGroup(1, transport.ioHandlerFactory());
    private final EventLoop loop = loops.next();
    private final ThreadPoolExecutor tlsTasks = executor("clever-experimental-h2-tls", 2, 64);
    private final ThreadPoolExecutor fences = executor("clever-experimental-h2-fence", 2, 64);
    private final CompletableFuture<Void> ready;
    private final ExperimentalCompletionBoundary completions;
    private final ExperimentalCompletionBoundary.Ticket<Void> readyTicket;
    private final Map<CompletableFuture<Response>, Http2StreamChannel> streams = new ConcurrentHashMap<>();
    private final Set<CompletableFuture<Response>> inflight = ConcurrentHashMap.newKeySet();
    private final AtomicInteger admitted = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final int maxConcurrent;
    private final long maxPendingBytes;
    private final AtomicLong pendingBytes = new AtomicLong();
    private final AtomicInteger pendingFrames = new AtomicInteger();
    private final AtomicInteger maxObservedPendingFrames = new AtomicInteger();
    private volatile Channel connection;

    ExperimentalHttp2SingleAttemptTransport(Request origin, int maxConcurrent) {
        this(origin, defaultContext(), maxConcurrent);
    }

    ExperimentalHttp2SingleAttemptTransport(Request origin, SSLContext context, int maxConcurrent) {
        this(origin, context, maxConcurrent, 4L * 1024 * 1024);
    }

    ExperimentalHttp2SingleAttemptTransport(
            Request origin, SSLContext context, int maxConcurrent, long maxPendingBytes) {
        this.origin = Objects.requireNonNull(origin);
        this.context = Objects.requireNonNull(context);
        if (!origin.tls() || maxConcurrent < 1 || maxPendingBytes < 1)
            throw new IllegalArgumentException("TLS and positive stream and byte limits are required");
        this.maxConcurrent = maxConcurrent;
        this.maxPendingBytes = maxPendingBytes;
        this.completions = new ExperimentalCompletionBoundary(Math.addExact(maxConcurrent, 1));
        this.readyTicket = Objects.requireNonNull(completions.<Void>acquire());
        this.ready = readyTicket.internal();
        connect();
    }

    CompletableFuture<Void> ready() {
        return readyTicket.operation().result().toCompletableFuture();
    }

    int admittedCount() {
        return admitted.get();
    }

    long pendingBytes() {
        return pendingBytes.get();
    }

    int maxObservedPendingFrames() {
        return maxObservedPendingFrames.get();
    }

    boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        return loops.terminationFuture().await(timeout, unit);
    }

    private static SSLContext defaultContext() {
        try {
            return SSLContext.getDefault();
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("Default TLS context unavailable", error);
        }
    }

    private static ThreadPoolExecutor executor(String name, int threads, int capacity) {
        return new ThreadPoolExecutor(
                threads,
                threads,
                0,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                task -> {
                    Thread thread = new Thread(task, name);
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    private void connect() {
        try {
            long nanos = origin.deadline().toNanos();
            var connecting = new Bootstrap()
                    .group(loop)
                    .channelFactory(transport.clientChannelFactory())
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) Math.min(
                            Integer.MAX_VALUE, Math.max(1, origin.deadline().toMillis())))
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            channel.pipeline().addLast(createSslHandler());
                            channel.pipeline().addLast(new TlsFailureHandler());
                        }
                    })
                    .connect(origin.peer());
            connection = connecting.channel();
            var timer = loop.schedule(
                    () -> ready.completeExceptionally(new HttpTimeoutException("H2 connection deadline exceeded")),
                    nanos,
                    TimeUnit.NANOSECONDS);
            ready.whenComplete((value, error) -> {
                timer.cancel(false);
                if (error != null) close();
            });
            connecting.addListener(done -> {
                if (!done.isSuccess()) {
                    ready.completeExceptionally(new IOException("H2 connect failed"));
                    return;
                }
                SslHandler ssl = connection.pipeline().get(SslHandler.class);
                if (ssl == null) {
                    ready.completeExceptionally(new IOException("H2 TLS handler unavailable"));
                    return;
                }
                ssl.handshakeFuture().addListener(handshake -> {
                    if (!handshake.isSuccess()) {
                        failTlsHandshake(handshake.cause());
                        return;
                    }
                    if (!"h2".equals(ssl.engine().getApplicationProtocol())) {
                        ready.completeExceptionally(new IOException("H2 ALPN did not negotiate h2"));
                        return;
                    }
                    if (ready.isDone() || closed.get()) return;
                    connection.pipeline().remove(TlsFailureHandler.class);
                    connection
                            .pipeline()
                            .addLast(Http2FrameCodecBuilder.forClient()
                                    .initialSettings(new Http2Settings().pushEnabled(false))
                                    .build());
                    connection.pipeline().addLast(new ParentHandler());
                    connection.pipeline().addLast(new Http2MultiplexHandler(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelActive(ChannelHandlerContext ctx) {
                            ctx.close();
                        }
                    }));
                    ready.complete(null);
                });
            });
        } catch (RuntimeException error) {
            ready.completeExceptionally(new IOException("H2 initialization failed"));
            close();
        }
    }

    private void failTlsHandshake(Throwable failure) {
        if (ready.completeExceptionally(new IOException("H2 TLS handshake failed"))) {
            CaughtExceptionLogger.error("ExperimentalHttp2SingleAttemptTransport#tlsHandshake", failure);
        }
    }

    private final class TlsFailureHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable error) {
            failTlsHandshake(error);
        }
    }

    private SslHandler createSslHandler() {
        String host = origin.tlsHost();
        SSLEngine engine = context.createSSLEngine(host, origin.peer().getPort());
        engine.setUseClientMode(true);
        SSLParameters params = engine.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        params.setApplicationProtocols(new String[] {"h2"});
        boolean literal;
        try {
            InetAddress.ofLiteral(host);
            literal = true;
        } catch (IllegalArgumentException ignored) {
            literal = false;
        }
        if (!literal)
            params.setServerNames(
                    List.of(new SNIHostName(host.endsWith(".") ? host.substring(0, host.length() - 1) : host)));
        engine.setSSLParameters(params);
        SslHandler ssl = new SslHandler(engine, command -> {
            FutureTask<Void> task = new FutureTask<>(command, null);
            ready.whenComplete((value, error) -> {
                if (error != null) {
                    task.cancel(true);
                    tlsTasks.remove(task);
                }
            });
            if (ready.isCompletedExceptionally() || closed.get()) return;
            tlsTasks.execute(task);
            if (ready.isCompletedExceptionally() || closed.get()) {
                task.cancel(true);
                tlsTasks.remove(task);
            }
        });
        ssl.setHandshakeTimeoutMillis(0);
        return ssl;
    }

    ExperimentalCompletionBoundary.Operation<Response> send(
            Request request, McpUpstreamClient.PreDispatchAuthorizationCheck fence, NonBlockingPermit permit) {
        Objects.requireNonNull(request);
        Objects.requireNonNull(fence);
        Objects.requireNonNull(permit);
        ExperimentalCompletionBoundary.Ticket<Response> ticket;
        try {
            ticket = completions.acquire();
        } catch (RejectedExecutionException unavailable) {
            return ExperimentalCompletionBoundary.Operation.failed(unavailable);
        }
        if (ticket == null)
            return ExperimentalCompletionBoundary.Operation.failed(
                    new RejectedExecutionException("H2 completion capacity reached"));
        CompletableFuture<Response> result = ticket.internal();
        if (!ready.isDone() || ready.isCompletedExceptionally() || closed.get() || draining.get()) {
            result.completeExceptionally(new IOException("H2 connection unavailable"));
            return ticket.operation();
        }
        if (!request.tls()
                || !request.peer().equals(origin.peer())
                || !request.authority().equalsIgnoreCase(origin.authority())) {
            result.completeExceptionally(new IllegalArgumentException("H2 authority or peer mismatch"));
            return ticket.operation();
        }
        while (true) {
            int count = admitted.get();
            if (count >= maxConcurrent) {
                result.completeExceptionally(new RejectedExecutionException("H2 stream capacity reached"));
                return ticket.operation();
            }
            if (admitted.compareAndSet(count, count + 1)) break;
        }
        long bodyBytes = request.bodySize();
        while (true) {
            long current = pendingBytes.get();
            if (bodyBytes > maxPendingBytes - current) {
                admitted.decrementAndGet();
                result.completeExceptionally(new RejectedExecutionException("H2 request byte capacity reached"));
                return ticket.operation();
            }
            if (pendingBytes.compareAndSet(current, current + bodyBytes)) break;
        }
        inflight.add(result);
        result.whenComplete((value, error) -> inflight.remove(result));
        if (closed.get() || draining.get()) {
            admitted.decrementAndGet();
            pendingBytes.addAndGet(-bodyBytes);
            result.completeExceptionally(new IOException("H2 connection unavailable"));
            return ticket.operation();
        }
        long nanos;
        try {
            nanos = request.deadline().toNanos();
        } catch (ArithmeticException invalid) {
            admitted.decrementAndGet();
            pendingBytes.addAndGet(-bodyBytes);
            result.completeExceptionally(new IOException("Invalid H2 deadline"));
            return ticket.operation();
        }
        long started = System.nanoTime();
        CompletableFuture<Http2StreamChannel> streamReady = new CompletableFuture<>();
        result.whenComplete((value, error) -> streamReady.whenComplete((stream, openError) -> {
            if (stream == null) {
                admitted.decrementAndGet();
                pendingBytes.addAndGet(-bodyBytes);
            } else {
                streams.remove(result);
                stream.closeFuture().addListener(done -> {
                    admitted.decrementAndGet();
                    pendingBytes.addAndGet(-bodyBytes);
                });
                stream.close();
            }
        }));
        try {
            var timer = loop.schedule(
                    () -> result.completeExceptionally(new HttpTimeoutException("H2 request deadline exceeded")),
                    nanos,
                    TimeUnit.NANOSECONDS);
            result.whenComplete((value, error) -> timer.cancel(false));
            new Http2StreamChannelBootstrap(connection)
                    .handler(new ChannelInitializer<Http2StreamChannel>() {
                        @Override
                        protected void initChannel(Http2StreamChannel stream) {
                            stream.pipeline()
                                    .addLast(new StreamHandler(result, request.maxResponseBytes(), request.method()));
                        }
                    })
                    .open()
                    .addListener(opened -> {
                        if (!opened.isSuccess()) {
                            streamReady.complete(null);
                            result.completeExceptionally(new IOException("H2 stream open failed"));
                            return;
                        }
                        Http2StreamChannel stream = (Http2StreamChannel) opened.getNow();
                        streamReady.complete(stream);
                        streams.put(result, stream);
                        if (result.isDone() || draining.get() || closed.get()) {
                            streams.remove(result);
                            result.completeExceptionally(new IOException("H2 connection unavailable"));
                            return;
                        }
                        FutureTask<Void> task = new FutureTask<>(
                                () -> {
                                    try {
                                        if (result.isDone()) return;
                                        fence.check();
                                        byte[] body = request.body();
                                        loop.execute(() -> {
                                            if (result.isDone()) return;
                                            try {
                                                var headers = new DefaultHttp2Headers()
                                                        .method(request.method())
                                                        .scheme("https")
                                                        .authority(request.authority())
                                                        .path(request.path());
                                                request.headers()
                                                        .forEach((name, values) -> values.forEach(value ->
                                                                headers.add(name.toLowerCase(Locale.ROOT), value)));
                                                permit.check();
                                                if (result.isDone()) return;
                                                if (draining.get() || closed.get())
                                                    throw new IOException("H2 connection unavailable");
                                                if (System.nanoTime() - started >= nanos)
                                                    throw new HttpTimeoutException("H2 request deadline exceeded");
                                                ChannelFuture headersSent = stream.writeAndFlush(
                                                        new DefaultHttp2HeadersFrame(headers, body.length == 0));
                                                headersSent.addListener(sent -> {
                                                    if (!sent.isSuccess())
                                                        result.completeExceptionally(
                                                                new IOException("H2 write failed"));
                                                    else if (body.length > 0) writeChunk(stream, body, 0, result);
                                                });
                                            } catch (Exception error) {
                                                result.completeExceptionally(error);
                                            }
                                        });
                                    } catch (Exception error) {
                                        result.completeExceptionally(error);
                                    }
                                },
                                null);
                        result.whenComplete((value, error) -> {
                            task.cancel(true);
                            fences.remove(task);
                        });
                        try {
                            if (!result.isDone()) fences.execute(task);
                            if (result.isDone()) {
                                task.cancel(true);
                                fences.remove(task);
                            }
                        } catch (RejectedExecutionException error) {
                            result.completeExceptionally(error);
                        }
                    });
        } catch (RuntimeException error) {
            streamReady.complete(null);
            result.completeExceptionally(error);
        }
        return ticket.operation();
    }

    private void writeChunk(Http2StreamChannel stream, byte[] body, int offset, CompletableFuture<Response> result) {
        if (result.isDone()) return;
        int count = Math.min(16 * 1024, body.length - offset);
        var frame =
                new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(body, offset, count), offset + count == body.length);
        int pending = pendingFrames.incrementAndGet();
        maxObservedPendingFrames.accumulateAndGet(pending, Math::max);
        try {
            stream.writeAndFlush(frame).addListener(done -> {
                pendingFrames.decrementAndGet();
                if (!done.isSuccess()) result.completeExceptionally(new IOException("H2 DATA write failed"));
                else if (offset + count < body.length && !result.isDone()) {
                    try {
                        loop.execute(() -> writeChunk(stream, body, offset + count, result));
                    } catch (RejectedExecutionException failure) {
                        result.completeExceptionally(new IOException("H2 event loop closed"));
                    }
                }
            });
        } catch (RuntimeException failure) {
            pendingFrames.decrementAndGet();
            ReferenceCountUtil.release(frame);
            result.completeExceptionally(new IOException("H2 DATA write failed"));
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        completions.close();
        ready.completeExceptionally(new IOException("H2 transport closed"));
        inflight.forEach(f -> f.completeExceptionally(new IOException("H2 transport closed")));
        fences.shutdownNow();
        tlsTasks.shutdownNow();
        Channel channel = connection;
        if (channel != null) {
            Runnable close = () -> {
                SslHandler ssl = channel.pipeline().get(SslHandler.class);
                if (ssl != null && !ssl.handshakeFuture().isDone())
                    channel.pipeline().remove(ssl);
                channel.close();
            };
            if (loop.inEventLoop()) close.run();
            else loop.execute(close);
        }
        loops.shutdownGracefully(0, 2, TimeUnit.SECONDS);
    }

    private final class ParentHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object message) {
            if (message instanceof Http2GoAwayFrame goAway) {
                draining.set(true);
                int last = goAway.lastStreamId();
                streams.forEach((future, stream) -> {
                    int id = stream.stream().id();
                    if (id < 0 || id > last)
                        future.completeExceptionally(new IOException("H2 stream rejected by GOAWAY"));
                });
            }
            ctx.fireChannelRead(message);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            draining.set(true);
            inflight.forEach(f -> f.completeExceptionally(new IOException("H2 connection closed")));
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable error) {
            draining.set(true);
            inflight.forEach(f -> f.completeExceptionally(new IOException("H2 connection failed")));
            ctx.close();
        }
    }

    private static final class StreamHandler extends ChannelInboundHandlerAdapter {
        private final CompletableFuture<Response> result;
        private final int maxBytes;
        private final String method;
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private Map<String, List<String>> headers;
        private int status;

        StreamHandler(CompletableFuture<Response> result, int maxBytes, String method) {
            this.result = result;
            this.maxBytes = maxBytes;
            this.method = method;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object message) {
            try {
                if (message instanceof Http2ResetFrame) {
                    result.completeExceptionally(new IOException("H2 stream reset"));
                    return;
                }
                if (message instanceof Http2HeadersFrame frame) {
                    CharSequence value = frame.headers().status();
                    if (value != null) {
                        int code = Integer.parseInt(value.toString());
                        if (code >= 200) {
                            if (headers != null) throw new IOException("Duplicate H2 response headers");
                            status = code;
                            headers = new LinkedHashMap<>();
                            frame.headers().forEach(entry -> {
                                String name = entry.getKey().toString();
                                if (!name.startsWith(":"))
                                    headers.computeIfAbsent(name, ignored -> new ArrayList<>())
                                            .add(entry.getValue().toString());
                            });
                        }
                    }
                    if (frame.isEndStream()) finish();
                } else if (message instanceof Http2DataFrame data) {
                    if (headers == null) throw new IOException("Missing H2 response headers");
                    int n = data.content().readableBytes();
                    if (n != 0 && ("HEAD".equals(method) || status == 204 || status == 304))
                        throw new IOException("H2 response forbids a body");
                    if (n > maxBytes - body.size()) throw new IOException("H2 response exceeds limit");
                    byte[] bytes = new byte[n];
                    data.content().readBytes(bytes);
                    body.writeBytes(bytes);
                    if (data.isEndStream()) finish();
                }
            } catch (Exception error) {
                result.completeExceptionally(error);
            } finally {
                ReferenceCountUtil.release(message);
            }
        }

        private void finish() throws IOException {
            if (headers == null) throw new IOException("Missing H2 response headers");
            List<String> lengths = headers.get("content-length");
            if (lengths != null && !"HEAD".equals(method) && status != 204 && status != 304) {
                if (lengths.size() != 1) throw new IOException("Ambiguous H2 response length");
                long length;
                try {
                    length = Long.parseLong(lengths.get(0));
                } catch (NumberFormatException error) {
                    throw new IOException("Invalid H2 response length");
                }
                if (length != body.size()) throw new IOException("Incomplete H2 response");
            }
            result.complete(new Response(status, headers, body.toByteArray()));
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
            if (event instanceof Http2ResetFrame || event instanceof Http2GoAwayFrame)
                result.completeExceptionally(new IOException("H2 stream interrupted"));
            ReferenceCountUtil.release(event);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            result.completeExceptionally(new IOException("H2 stream closed before response"));
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable error) {
            result.completeExceptionally(new IOException("H2 stream failed"));
        }
    }
}
