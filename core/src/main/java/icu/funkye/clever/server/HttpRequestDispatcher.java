package icu.funkye.clever.server;

import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.ForwardedFor;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.Http2ResetFrame;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.codec.http2.HttpConversionUtil;

import java.io.IOException;
import java.net.SocketAddress;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;

final class HttpRequestDispatcher extends SimpleChannelInboundHandler<FullHttpRequest> {
    private final BusinessExecutor businessExecutor;
    private final HttpSecurityGuard securityGuard;
    private final Router router;
    private final String requestScheme;
    private final PlatformRuntimeMetrics metrics;
    private ArrayDeque<PendingResponse> pendingResponses;
    private TransportRequestAbort http2RequestAbort;
    private boolean responseInProgress;
    private boolean readsPaused;
    private boolean closingAfterRequest;

    private static final class PendingResponse {
        final boolean keepAlive;
        final TransportRequestAbort requestAbort = new TransportRequestAbort();
        GatewayResponse response;
        RetainedRequest request;
        Runnable start;
        boolean started;
        final java.util.concurrent.atomic.AtomicBoolean aborted = new java.util.concurrent.atomic.AtomicBoolean();

        PendingResponse(boolean keepAlive) {
            this.keepAlive = keepAlive;
        }
    }

    private static final class RetainedRequest implements Callable<GatewayRequest> {
        private FullHttpRequest request;
        private final SocketAddress remoteAddress;
        private final TransportRequestAbort requestAbort;

        RetainedRequest(FullHttpRequest request, SocketAddress remoteAddress, TransportRequestAbort requestAbort) {
            this.request = request.retain();
            this.remoteAddress = remoteAddress;
            this.requestAbort = requestAbort;
        }

        @Override
        public GatewayRequest call() {
            try {
                return NettyRequestAdapter.copy(request, remoteAddress, requestAbort);
            } finally {
                release();
            }
        }

        void release() {
            if (request != null) {
                request.release();
                request = null;
            }
        }
    }

    HttpRequestDispatcher(BusinessExecutor businessExecutor, HttpSecurityGuard securityGuard, Router router) {
        this(businessExecutor, securityGuard, router, null);
    }

    HttpRequestDispatcher(
            BusinessExecutor businessExecutor, HttpSecurityGuard securityGuard, Router router, String requestScheme) {
        this(businessExecutor, securityGuard, router, requestScheme, PlatformRuntimeMetrics.disabled());
    }

    HttpRequestDispatcher(
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            String requestScheme,
            PlatformRuntimeMetrics metrics) {
        this.businessExecutor = businessExecutor;
        this.securityGuard = securityGuard;
        this.router = router;
        this.requestScheme = requestScheme;
        this.metrics = metrics;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest nettyRequest) {
        boolean keepAlive = HttpUtil.isKeepAlive(nettyRequest);
        boolean http2Stream = ctx.pipeline().get(Http2StreamFrameToHttpObjectCodec.class) != null;
        if (!http2Stream && closingAfterRequest) return;
        PendingResponse pending = http2Stream ? null : enqueue(ctx, keepAlive);
        TransportRequestAbort requestAbort;
        if (http2Stream) {
            requestAbort = new TransportRequestAbort();
            http2RequestAbort = requestAbort;
        } else {
            requestAbort = pending.requestAbort;
        }
        if (!http2Stream && !keepAlive) {
            closingAfterRequest = true;
            ctx.channel().config().setAutoRead(false);
        }
        // Regular CONNECT deliberately omits :scheme/:path in HTTP/2 and uses authority-form in HTTP/1. Decide from
        // the wire-level method before request-target adaptation so a syntactically valid CONNECT cannot become a 400
        // merely because its transport intentionally has no application path. HTTP/3 follows the same ordering.
        if (RequestMethodPolicy.unsupportedConnect(nettyRequest.method().name())) {
            respond(
                    ctx,
                    pending,
                    GatewayResponse.problem(405, "method_not_allowed", "Method Not Allowed", "CONNECT is unsupported"),
                    keepAlive);
            return;
        }
        String effectiveScheme = effectiveRequestScheme(nettyRequest, requestScheme, http2Stream);
        // H2 carries the effective URI scheme in a mandatory pseudo-header for non-CONNECT requests. Missing,
        // duplicated
        // through a colliding regular extension header, or unsupported values are transport ambiguity and must not
        // degrade
        // into scheme-less application requests. HTTP/1 has a fixed adapter-owned scheme and cannot reach this branch.
        if (http2Stream && effectiveScheme == null) {
            respond(
                    ctx,
                    pending,
                    GatewayResponse.problem(400, "invalid_request_scheme", "Bad Request", "Invalid request scheme"),
                    keepAlive);
            return;
        }
        SocketAddress remoteAddress = ctx.channel().remoteAddress();
        String forwardedFor = ForwardedFor.appendImmediatePeerAddress(
                nettyRequest.headers().getAll("x-forwarded-for"), remoteAddress);
        var upstreamRecorder = HttpTransportMetricsHandler.currentUpstreamRecorder(ctx);
        // SimpleChannelInboundHandler releases its own reference after this method.
        // The worker only needs the retained reference through request adaptation.
        var retained = new RetainedRequest(nettyRequest, remoteAddress, requestAbort);
        if (pending != null) pending.request = retained;
        Runnable start = () -> HttpRequestDispatch.submit(
                        businessExecutor,
                        metrics,
                        http2Stream ? PlatformRuntimeMetrics.Protocol.HTTP2 : PlatformRuntimeMetrics.Protocol.HTTP1,
                        router,
                        securityGuard,
                        retained,
                        effectiveScheme,
                        upstreamRecorder,
                        forwardedFor)
                .whenComplete((response, error) -> {
                    // Also covers executor rejection, when adaptation never ran. On a
                    // disconnect, channelInactive releases only requests not yet submitted.
                    retained.release();
                    GatewayResponse ready = error == null ? response : HttpRequestDispatch.failureResponse(error);
                    if (!executeOnEventLoop(ctx, () -> respond(ctx, pending, ready, keepAlive))) {
                        StreamAbort.submit(businessExecutor, ready);
                    }
                });
        if (pending == null) {
            start.run();
        } else {
            pending.start = start;
            flushPending(ctx);
        }
    }

    static String effectiveRequestScheme(FullHttpRequest nettyRequest, String fixedRequestScheme, boolean http2Stream) {
        if (fixedRequestScheme != null) return RequestSchemePolicy.normalize(fixedRequestScheme);
        // Http2StreamFrameToHttpObjectCodec translates :scheme to x-http2-scheme. Read it only when this is actually an
        // HTTP/2 stream; an HTTP/1 client-controlled header with the same name must never influence origin identity.
        if (!http2Stream) return null;
        List<String> values = nettyRequest.headers().getAll(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text());
        if (values.size() != 1) return null;
        return RequestSchemePolicy.normalize(values.getFirst());
    }

    private PendingResponse enqueue(ChannelHandlerContext ctx, boolean keepAlive) {
        if (pendingResponses == null) pendingResponses = new ArrayDeque<>();
        var pending = new PendingResponse(keepAlive);
        pendingResponses.addLast(pending);
        if (pendingResponses.size() >= 64 && ctx.channel().config().isAutoRead()) {
            readsPaused = true;
            ctx.channel().config().setAutoRead(false);
        }
        return pending;
    }

    private void respond(
            ChannelHandlerContext ctx, PendingResponse pending, GatewayResponse response, boolean keepAlive) {
        if (!ctx.channel().isActive()) {
            StreamAbort.submit(businessExecutor, response);
            return;
        }
        if (pending == null) {
            var aborted = new java.util.concurrent.atomic.AtomicBoolean();
            write(ctx, response, keepAlive, http2RequestAbort, () -> {}, () -> {
                if (aborted.compareAndSet(false, true)) StreamAbort.submit(businessExecutor, response);
            });
            return;
        }
        pending.response = response;
        flushPending(ctx);
    }

    private void flushPending(ChannelHandlerContext ctx) {
        if (responseInProgress || pendingResponses.isEmpty()) return;
        PendingResponse pending = pendingResponses.peekFirst();
        if (pending.response == null) {
            if (!pending.started && pending.start != null) {
                pending.started = true;
                Runnable start = pending.start;
                pending.start = null;
                pending.request = null;
                start.run();
            }
            return;
        }
        responseInProgress = true;
        write(
                ctx,
                pending.response,
                pending.keepAlive,
                pending.requestAbort,
                () -> {
                    pendingResponses.remove(pending);
                    responseInProgress = false;
                    Http1PipelineGate gate = ctx.pipeline().get(Http1PipelineGate.class);
                    if (gate != null && ctx.channel().isActive()) gate.responseComplete();
                    if (readsPaused
                            && !closingAfterRequest
                            && pendingResponses.size() < 32
                            && ctx.channel().isActive()) {
                        readsPaused = false;
                        ctx.channel().config().setAutoRead(true);
                    }
                    if (ctx.channel().isActive() && !pendingResponses.isEmpty()) {
                        try {
                            ctx.executor().execute(() -> flushPending(ctx));
                        } catch (RejectedExecutionException ignored) {
                            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                    "core/src/main/java/icu/funkye/clever/server/HttpRequestDispatcher.java:204",
                                    ignored);
                            ctx.close();
                        }
                    }
                },
                () -> abortPending(pending));
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (http2RequestAbort != null) http2RequestAbort.abort();
        if (pendingResponses != null) {
            for (PendingResponse pending : pendingResponses) {
                pending.requestAbort.abort();
                abortPending(pending);
                if (!pending.started && pending.request != null) pending.request.release();
            }
            pendingResponses.clear();
        }
        super.channelInactive(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
        if (event instanceof Http2ResetFrame && http2RequestAbort != null) http2RequestAbort.abort();
        super.userEventTriggered(ctx, event);
    }

    private void abortPending(PendingResponse pending) {
        if (pending.response != null && pending.aborted.compareAndSet(false, true)) {
            StreamAbort.submit(businessExecutor, pending.response);
        }
    }

    private void write(
            ChannelHandlerContext ctx,
            GatewayResponse response,
            boolean keepAlive,
            TransportRequestAbort requestAbort,
            Runnable completed,
            Runnable abort) {
        if (response.streaming()) {
            writeStream(ctx, response, keepAlive, requestAbort, completed, abort);
            return;
        }
        requestAbort.finish();
        FullHttpResponse nettyResponse = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(response.status()),
                Unpooled.wrappedBuffer(response.body()));
        response.headers().forEach(nettyResponse.headers()::set);
        nettyResponse.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, response.body().length);
        HttpUtil.setKeepAlive(nettyResponse, keepAlive);
        var future = ctx.writeAndFlush(nettyResponse);
        future.addListener(written -> {
            if (!written.isSuccess() || !keepAlive) ctx.close();
            completed.run();
        });
    }

    private void writeStream(
            ChannelHandlerContext ctx,
            GatewayResponse response,
            boolean keepAlive,
            TransportRequestAbort requestAbort,
            Runnable completed,
            Runnable releaseStream) {
        Runnable abort = () -> {
            requestAbort.abort();
            releaseStream.run();
        };
        ChannelFutureListener onClose = ignored -> abort.run();
        ctx.channel().closeFuture().addListener(onClose);
        DefaultHttpResponse head =
                new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(response.status()));
        response.headers().forEach(head.headers()::set);
        head.headers().remove(HttpHeaderNames.CONTENT_LENGTH);
        head.headers().remove(HttpHeaderNames.TRANSFER_ENCODING);
        boolean http2Stream = ctx.pipeline().get(Http2StreamFrameToHttpObjectCodec.class) != null;
        if (!http2Stream) HttpUtil.setTransferEncodingChunked(head, true);
        HttpUtil.setKeepAlive(head, keepAlive);

        ctx.writeAndFlush(head).addListener(headerFuture -> {
            if (!headerFuture.isSuccess()) {
                abort.run();
                ctx.close();
                completed.run();
                return;
            }
            businessExecutor
                    .submit(() -> {
                        response.stream().produce(new HttpStreamSink(ctx));
                        return null;
                    })
                    .whenComplete((ignored, error) -> {
                        if (!executeOnEventLoop(ctx, () -> {
                            if (error != null) {
                                abort.run();
                                ctx.close();
                                completed.run();
                                return;
                            }
                            if (!ctx.channel().isActive()) {
                                completed.run();
                                return;
                            }
                            requestAbort.finish();
                            var end = ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
                            end.addListener(written -> {
                                if (!written.isSuccess()) abort.run();
                                else ctx.channel().closeFuture().removeListener(onClose);
                                if (!keepAlive || !written.isSuccess()) ctx.close();
                                completed.run();
                            });
                        })) abort.run();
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
                    "core/src/main/java/icu/funkye/clever/server/HttpRequestDispatcher.java:309", ignored);
            // Channel/event-loop shutdown raced the business completion. There is nothing left to write.
            return false;
        }
    }

    /** Each write waits for Netty's write future on a virtual thread, providing bounded producer backpressure. */
    private static final class HttpStreamSink implements GatewayStreamSink {
        private final ChannelHandlerContext ctx;

        private HttpStreamSink(ChannelHandlerContext ctx) {
            this.ctx = ctx;
        }

        @Override
        public void write(byte[] chunk) throws Exception {
            writeFrame(chunk, false);
        }

        @Override
        public void writeOwned(byte[] chunk) throws Exception {
            writeFrame(chunk, true);
        }

        private void writeFrame(byte[] chunk, boolean owned) throws Exception {
            if (chunk == null || chunk.length == 0) return;
            if (!isOpen()) throw new IOException("HTTP stream is closed");
            if (ctx.executor().inEventLoop()) {
                throw new IllegalStateException("stream producer must not block the Netty event loop");
            }
            byte[] frame = owned ? chunk : chunk.clone();
            // Await Netty's own write result on the producer. A stream deadline must still be
            // able to interrupt this wait while the event loop or downstream socket is stalled.
            var completion = ctx.newPromise();
            try {
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        completion.setFailure(new IOException("HTTP stream is closed"));
                        return;
                    }
                    try {
                        ctx.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(frame)), completion);
                    } catch (RuntimeException | Error failure) {
                        if (!completion.tryFailure(failure)) throw failure;
                    }
                });
            } catch (RejectedExecutionException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/server/HttpRequestDispatcher.java:346", e);
                throw e;
            }
            await(completion);
        }

        @Override
        public boolean isOpen() {
            return ctx.channel().isActive();
        }

        private static void await(ChannelFuture future) throws Exception {
            try {
                future.get();
            } catch (InterruptedException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/server/HttpRequestDispatcher.java:362", e);
                Thread.currentThread().interrupt();
                throw e;
            } catch (ExecutionException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/server/HttpRequestDispatcher.java:367", e);
                Throwable cause = e.getCause();
                if (cause instanceof Exception exception) throw exception;
                if (cause instanceof Error error) throw error;
                throw new IOException("stream write failed", cause);
            }
        }
    }
}
