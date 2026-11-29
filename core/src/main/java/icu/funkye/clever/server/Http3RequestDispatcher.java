package icu.funkye.clever.server;

import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.Protocol;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.TransportPhase;
import icu.funkye.clever.routing.ForwardedFor;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http3.DefaultHttp3DataFrame;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import io.netty.handler.codec.http3.Http3DataFrame;
import io.netty.handler.codec.http3.Http3Headers;
import io.netty.handler.codec.http3.Http3HeadersFrame;
import io.netty.handler.codec.http3.Http3RequestStreamInboundHandler;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.util.ReferenceCountUtil;

import java.io.IOException;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;

final class Http3RequestDispatcher extends Http3RequestStreamInboundHandler {
    private final int maxRequestBytes;
    private final BusinessExecutor businessExecutor;
    private final HttpSecurityGuard securityGuard;
    private final Router router;
    private final PlatformRuntimeMetrics metrics;
    private long started;
    private long ioNanos;
    private long writeStarted;
    private volatile long upstreamNanos;
    private int responseStatus;
    private final java.util.concurrent.atomic.AtomicBoolean writeObserved =
            new java.util.concurrent.atomic.AtomicBoolean();
    private byte[] body;
    private int bodyBytes;
    private TransportRequestAbort requestAbort;
    private final Map<String, List<String>> headers = new LinkedHashMap<>();
    private String method;
    private String uri;
    private String requestScheme;
    private boolean initialHeadersReceived;
    private boolean tooLarge;

    Http3RequestDispatcher(
            int maxRequestBytes, BusinessExecutor businessExecutor, HttpSecurityGuard securityGuard, Router router) {
        this(maxRequestBytes, businessExecutor, securityGuard, router, PlatformRuntimeMetrics.disabled());
    }

    Http3RequestDispatcher(
            int maxRequestBytes,
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            PlatformRuntimeMetrics metrics) {
        this.maxRequestBytes = maxRequestBytes;
        this.businessExecutor = businessExecutor;
        this.securityGuard = securityGuard;
        this.router = router;
        this.metrics = metrics;
    }

    @Override
    protected void channelRead(ChannelHandlerContext ctx, Http3HeadersFrame frame) {
        long began = metrics.startTimer();
        if (started == 0) {
            started = began == 0 ? System.nanoTime() : began;
            if (started != 0) metrics.transportRequestStarted(Protocol.HTTP3);
        }
        try {
            Http3Headers source = frame.headers();
            if (mergeInitialRequestHeaders(headers, source, initialHeadersReceived)) {
                initialHeadersReceived = true;
                if (source.method() != null) method = source.method().toString();
                if (source.path() != null) uri = source.path().toString();
                if (source.scheme() != null) requestScheme = source.scheme().toString();
            }
        } finally {
            ReferenceCountUtil.release(frame);
        }
        if (began != 0) ioNanos += Math.max(0, System.nanoTime() - began);
    }

    /**
     * Only the first HEADERS frame defines the request head. Later HEADERS frames are request trailers and must not
     * become authentication, routing, representation, or MCP metadata. HTTP/1.1 and HTTP/2 adapters likewise expose
     * only the initial request headers through GatewayRequest, so ignoring trailers here keeps the transports aligned.
     */
    static boolean mergeInitialRequestHeaders(
            Map<String, List<String>> target, Http3Headers source, boolean initialHeadersReceived) {
        if (initialHeadersReceived) return false;
        mergeRequestHeaders(target, source);
        return true;
    }

    /**
     * Normalize HTTP/3 control data into the same application-header view used by the other transports.
     * A single regular Host that agrees with :authority is redundant and is collapsed. Conflicting Host values or
     * duplicate regular Host fields remain as multiple values so HttpSecurityGuard can reject them before routing.
     */
    static void mergeRequestHeaders(Map<String, List<String>> target, Http3Headers source) {
        String authority =
                source.authority() == null ? null : source.authority().toString();
        if (authority != null) {
            target.computeIfAbsent("host", ignored -> new ArrayList<>()).add(authority);
        }
        boolean regularHostSeen = false;
        for (var entry : source) {
            String name = entry.getKey().toString().toLowerCase(Locale.ROOT);
            // Pseudo-headers and Netty's x-http2-* conversion namespace are transport control data, never application
            // headers. Reserve the same namespace on HTTP/3 so clients cannot create protocol-dependent metadata.
            if (name.startsWith(":") || !TransportHeaderPolicy.exposeToApplication(name)) continue;
            String value = entry.getValue().toString();
            if ("host".equals(name) && authority != null) {
                if (!regularHostSeen && sameAuthority(authority, value)) {
                    // RFC 9114 permits both fields when they contain the same value. Keep one canonical Host view.
                    regularHostSeen = true;
                    continue;
                }
                regularHostSeen = true;
            }
            target.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
        }
    }

    private static boolean sameAuthority(String authority, String host) {
        return authority != null && host != null && authority.trim().equalsIgnoreCase(host.trim());
    }

    @Override
    protected void channelRead(ChannelHandlerContext ctx, Http3DataFrame frame) {
        long began = metrics.startTimer();
        try {
            var content = frame.content();
            int readable = content.readableBytes();
            metrics.transportBytesRead(Protocol.HTTP3, readable);
            if (!tooLarge && readable > 0) {
                if (readable > maxRequestBytes - bodyBytes) {
                    tooLarge = true;
                    body = null;
                    bodyBytes = 0;
                } else {
                    int required = bodyBytes + readable;
                    if (body == null) {
                        body = new byte[required];
                    } else if (required > body.length) {
                        int capacity = (int) Math.min(maxRequestBytes, Math.max(required, 2L * body.length));
                        body = Arrays.copyOf(body, capacity);
                    }
                    content.getBytes(content.readerIndex(), body, bodyBytes, readable);
                    bodyBytes = required;
                }
            }
        } finally {
            ReferenceCountUtil.release(frame);
        }
        if (began != 0) ioNanos += Math.max(0, System.nanoTime() - began);
    }

    @Override
    protected void channelInputClosed(ChannelHandlerContext ctx) {
        byte[] buffered = body;
        int receivedBytes = bodyBytes;
        body = null;
        bodyBytes = 0;
        if (started != 0) {
            metrics.observeTransport(Protocol.HTTP3, TransportPhase.READ, System.nanoTime() - started);
            metrics.observeTransport(Protocol.HTTP3, TransportPhase.IO, ioNanos);
        }
        if (tooLarge) {
            write(
                    ctx,
                    GatewayResponse.problem(
                            413, "request_too_large", "Content Too Large", "Request body is too large"));
            return;
        }
        if (method == null) {
            write(ctx, GatewayResponse.problem(400, "missing_method", "Bad Request", "Request method is required"));
            return;
        }
        // RFC 9114 regular CONNECT intentionally omits :scheme and :path. Clever does not implement tunneling, so
        // classify it as a supported HTTP method with an unavailable feature (405), not as malformed pseudo-headers.
        if (RequestMethodPolicy.unsupportedConnect(method)) {
            write(
                    ctx,
                    GatewayResponse.problem(405, "method_not_allowed", "Method Not Allowed", "CONNECT is unsupported"));
            return;
        }
        if (uri == null) {
            write(ctx, GatewayResponse.problem(400, "missing_path", "Bad Request", "Request path is required"));
            return;
        }
        String effectiveScheme = RequestSchemePolicy.normalize(requestScheme);
        if (effectiveScheme == null) {
            write(ctx, GatewayResponse.problem(400, "invalid_request_scheme", "Bad Request", "Invalid request scheme"));
            return;
        }
        var abort = new TransportRequestAbort();
        requestAbort = abort;
        SocketAddress remoteAddress = ctx.channel() instanceof QuicStreamChannel stream
                ? stream.parent().remoteSocketAddress()
                : ctx.channel().remoteAddress();
        String forwardedFor = ForwardedFor.appendImmediatePeerAddress(
                headers.getOrDefault("x-forwarded-for", List.of()), remoteAddress);
        HttpRequestDispatch.submit(
                        businessExecutor,
                        metrics,
                        Protocol.HTTP3,
                        router,
                        securityGuard,
                        () -> {
                            RequestTargetParser.Parsed target = RequestTargetParser.parse(uri);
                            byte[] requestBody = buffered == null ? new byte[0] : buffered;
                            if (receivedBytes != requestBody.length) {
                                requestBody = Arrays.copyOf(requestBody, receivedBytes);
                            }
                            return new GatewayRequest(
                                    method,
                                    target.path(),
                                    target.query(),
                                    headers,
                                    requestBody,
                                    remoteAddress,
                                    Map.of(),
                                    null,
                                    abort);
                        },
                        effectiveScheme,
                        value -> upstreamNanos = value,
                        forwardedFor)
                .whenComplete((response, error) -> {
                    GatewayResponse ready = error == null
                            ? response
                            : GatewayResponse.problem(
                                    500, "internal_server_error", "Internal Server Error", "Request failed");
                    if (!executeOnEventLoop(ctx, () -> write(ctx, ready))) {
                        recordWrite(false);
                        StreamAbort.submit(businessExecutor, ready);
                    }
                });
    }

    private void write(ChannelHandlerContext ctx, GatewayResponse response) {
        writeStarted = metrics.startTimer();
        if (writeStarted == 0) writeStarted = System.nanoTime();
        responseStatus = response.status();
        if (!ctx.channel().isActive()) {
            recordWrite(false);
            StreamAbort.submit(businessExecutor, response);
            return;
        }
        if (response.streaming()) {
            writeStream(ctx, response);
            return;
        }
        DefaultHttp3HeadersFrame headersFrame = new DefaultHttp3HeadersFrame();
        headersFrame.headers().status(Integer.toString(response.status()));
        response.headers().forEach((k, v) -> headersFrame.headers().add(k.toLowerCase(Locale.ROOT), v));
        headersFrame.headers().setInt("content-length", response.body().length);
        var head = ctx.write(headersFrame);
        ctx.writeAndFlush(new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(response.body())))
                .addListener(written -> {
                    if (written.isSuccess()) metrics.transportBytesWritten(Protocol.HTTP3, response.body().length);
                    recordWrite(head.isSuccess() && written.isSuccess());
                })
                .addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
    }

    private void recordWrite(boolean success) {
        if (!writeObserved.compareAndSet(false, true)) return;
        if (requestAbort != null) {
            if (success) requestAbort.finish();
            else requestAbort.abort();
        }
        if (!success && started != 0) {
            metrics.transportWriteFailed(Protocol.HTTP3);
            long now = System.nanoTime();
            metrics.observeTransport(Protocol.HTTP3, TransportPhase.REQUEST_FAILED, now - started);
            AccessLog.record(metrics, Protocol.HTTP3, method, uri, responseStatus, false, now - started);
            if (writeStarted != 0)
                metrics.observeTransport(Protocol.HTTP3, TransportPhase.WRITE_FAILED, now - writeStarted);
        } else if (started != 0 && writeStarted != 0) {
            metrics.transportResponseCompleted(Protocol.HTTP3, responseStatus);
            long now = System.nanoTime();
            long elapsed = Math.max(0, now - started);
            metrics.observeTransport(Protocol.HTTP3, TransportPhase.REQUEST, elapsed);
            metrics.observeTransport(
                    Protocol.HTTP3, TransportPhase.REQUEST_LOCAL, elapsed - Math.min(elapsed, upstreamNanos));
            metrics.observeTransport(Protocol.HTTP3, TransportPhase.WRITE, now - writeStarted);
            AccessLog.record(metrics, Protocol.HTTP3, method, uri, responseStatus, true, now - started);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        body = null;
        bodyBytes = 0;
        if (started != 0) recordWrite(false);
        super.channelInactive(ctx);
    }

    private void writeStream(ChannelHandlerContext ctx, GatewayResponse response) {
        var aborted = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable abort = () -> {
            if (aborted.compareAndSet(false, true)) StreamAbort.submit(businessExecutor, response);
        };
        io.netty.channel.ChannelFutureListener onClose = ignored -> {
            recordWrite(false);
            abort.run();
        };
        ctx.channel().closeFuture().addListener(onClose);
        DefaultHttp3HeadersFrame headersFrame = new DefaultHttp3HeadersFrame();
        headersFrame.headers().status(Integer.toString(response.status()));
        response.headers().forEach((k, v) -> {
            String name = k.toLowerCase(Locale.ROOT);
            if (!"content-length".equals(name) && !"transfer-encoding".equals(name)) {
                headersFrame.headers().add(name, v);
            }
        });
        ctx.writeAndFlush(headersFrame).addListener(headerFuture -> {
            if (!headerFuture.isSuccess()) {
                recordWrite(false);
                abort.run();
                ctx.close();
                return;
            }
            businessExecutor
                    .submit(() -> {
                        response.stream().produce(new Http3StreamSink(ctx, metrics));
                        return null;
                    })
                    .whenComplete((ignored, error) -> {
                        if (!executeOnEventLoop(ctx, () -> {
                            if (error != null) {
                                recordWrite(false);
                                abort.run();
                            }
                            if (!ctx.channel().isActive()) return;
                            if (error != null) {
                                ctx.close();
                                return;
                            }
                            var end = ctx.writeAndFlush(new DefaultHttp3DataFrame(Unpooled.EMPTY_BUFFER));
                            end.addListener(written -> {
                                recordWrite(written.isSuccess());
                                if (!written.isSuccess()) abort.run();
                                else ctx.channel().closeFuture().removeListener(onClose);
                            });
                            end.addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
                        })) {
                            recordWrite(false);
                            abort.run();
                        }
                    });
        });
    }

    private static boolean executeOnEventLoop(ChannelHandlerContext ctx, Runnable action) {
        try {
            if (ctx.executor().inEventLoop()) action.run();
            else ctx.executor().execute(action);
            return true;
        } catch (RejectedExecutionException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/server/Http3RequestDispatcher.java:325", ignored);
            // Event-loop shutdown raced the business completion.
            return false;
        }
    }

    private static final class Http3StreamSink implements GatewayStreamSink {
        private final ChannelHandlerContext ctx;
        private final PlatformRuntimeMetrics metrics;

        private Http3StreamSink(ChannelHandlerContext ctx, PlatformRuntimeMetrics metrics) {
            this.ctx = ctx;
            this.metrics = metrics;
        }

        @Override
        public void write(byte[] chunk) throws Exception {
            if (chunk == null || chunk.length == 0) return;
            if (!isOpen()) throw new IOException("HTTP/3 stream is closed");
            if (ctx.executor().inEventLoop()) {
                throw new IllegalStateException("stream producer must not block the Netty event loop");
            }
            byte[] copy = chunk.clone();
            CompletableFuture<Void> completion = new CompletableFuture<>();
            try {
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        completion.completeExceptionally(new IOException("HTTP/3 stream is closed"));
                        return;
                    }
                    ctx.writeAndFlush(new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(copy)))
                            .addListener(future -> {
                                if (future.isSuccess()) {
                                    metrics.transportBytesWritten(Protocol.HTTP3, copy.length);
                                    completion.complete(null);
                                } else completion.completeExceptionally(future.cause());
                            });
                });
            } catch (RejectedExecutionException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/server/Http3RequestDispatcher.java:365", e);
                completion.completeExceptionally(e);
            }
            await(completion);
        }

        @Override
        public boolean isOpen() {
            return ctx.channel().isActive();
        }

        private static void await(CompletableFuture<Void> future) throws Exception {
            try {
                future.get();
            } catch (InterruptedException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/server/Http3RequestDispatcher.java:381", e);
                Thread.currentThread().interrupt();
                throw e;
            } catch (ExecutionException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/server/Http3RequestDispatcher.java:386", e);
                Throwable cause = e.getCause();
                if (cause instanceof Exception exception) throw exception;
                if (cause instanceof Error error) throw error;
                throw new IOException("HTTP/3 stream write failed", cause);
            }
        }
    }
}
