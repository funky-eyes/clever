package icu.funkye.clever.server;

import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.RouteMatch;
import icu.funkye.clever.routing.Router;
import io.netty.buffer.Unpooled;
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
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.codec.http2.HttpConversionUtil;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;

final class HttpRequestDispatcher extends SimpleChannelInboundHandler<FullHttpRequest> {
    private final BusinessExecutor businessExecutor;
    private final HttpSecurityGuard securityGuard;
    private final Router router;
    private final String requestScheme;

    HttpRequestDispatcher(BusinessExecutor businessExecutor, HttpSecurityGuard securityGuard, Router router) {
        this(businessExecutor, securityGuard, router, null);
    }

    HttpRequestDispatcher(
            BusinessExecutor businessExecutor, HttpSecurityGuard securityGuard, Router router, String requestScheme) {
        this.businessExecutor = businessExecutor;
        this.securityGuard = securityGuard;
        this.router = router;
        this.requestScheme = requestScheme;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest nettyRequest) {
        boolean keepAlive = HttpUtil.isKeepAlive(nettyRequest);
        // Regular CONNECT deliberately omits :scheme/:path in HTTP/2 and uses authority-form in HTTP/1. Decide from
        // the wire-level method before request-target adaptation so a syntactically valid CONNECT cannot become a 400
        // merely because its transport intentionally has no application path. HTTP/3 follows the same ordering.
        if (RequestMethodPolicy.unsupportedConnect(nettyRequest.method().name())) {
            write(ctx, GatewayResponse.text(405, "method not allowed"), keepAlive);
            return;
        }
        GatewayRequest request;
        try {
            request = NettyRequestAdapter.copy(nettyRequest, ctx.channel().remoteAddress());
        } catch (IllegalArgumentException invalidTarget) {
            write(ctx, GatewayResponse.text(400, "invalid request target"), keepAlive);
            return;
        }
        boolean http2Stream = ctx.pipeline().get(Http2StreamFrameToHttpObjectCodec.class) != null;
        String effectiveScheme = effectiveRequestScheme(nettyRequest, requestScheme, http2Stream);
        // H2 carries the effective URI scheme in a mandatory pseudo-header for non-CONNECT requests. Missing,
        // duplicated
        // through a colliding regular extension header, or unsupported values are transport ambiguity and must not
        // degrade
        // into scheme-less application requests. HTTP/1 has a fixed adapter-owned scheme and cannot reach this branch.
        if (http2Stream && effectiveScheme == null) {
            write(ctx, GatewayResponse.text(400, "invalid request scheme"), keepAlive);
            return;
        }
        businessExecutor
                .submit(() -> dispatch(request, effectiveScheme))
                .whenComplete((response, error) -> executeOnEventLoop(
                        ctx,
                        () -> write(
                                ctx,
                                error == null ? response : GatewayResponse.text(500, "internal server error"),
                                keepAlive)));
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

    private GatewayResponse dispatch(GatewayRequest original, String effectiveScheme) throws Exception {
        // Wire-level Host/Origin/singleton security invariants are evaluated before any HTTP plugin sees the request.
        // This prevents a pre-request transform from deleting an Origin or normalizing an ambiguous credential field
        // into a request that would otherwise pass the core transport guard. The effective request scheme is resolved
        // before plugins and reused after them, so request transforms cannot rewrite same-origin identity.
        GatewayResponse rawRejected = securityGuard.validate(original, effectiveScheme);
        if (rawRejected != null) return router.afterHttp(original, rawRejected);

        GatewayRequest request = router.beforeHttp(original);
        // Validate once more after allowed plugin transforms so plugins cannot create a malformed transport state.
        GatewayResponse transformedRejected = securityGuard.validate(request, effectiveScheme);
        if (transformedRejected != null) return router.afterHttp(request, transformedRejected);
        RouteMatch route = router.lookup(request.method(), request.path());
        if (route == null) return router.afterHttp(request, GatewayResponse.text(404, "not found"));
        GatewayResponse response = route.handler().handle(request.withPathParams(route.pathParams()));
        if (response == null) response = GatewayResponse.text(500, "internal server error");
        return router.afterHttp(request, response);
    }

    private void write(ChannelHandlerContext ctx, GatewayResponse response, boolean keepAlive) {
        if (response.streaming()) {
            writeStream(ctx, response, keepAlive);
            return;
        }
        FullHttpResponse nettyResponse = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(response.status()),
                Unpooled.wrappedBuffer(response.body()));
        response.headers().forEach(nettyResponse.headers()::set);
        nettyResponse.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, response.body().length);
        HttpUtil.setKeepAlive(nettyResponse, keepAlive);
        var future = ctx.writeAndFlush(nettyResponse);
        if (!keepAlive) future.addListener(ChannelFutureListener.CLOSE);
    }

    private void writeStream(ChannelHandlerContext ctx, GatewayResponse response, boolean keepAlive) {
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
                response.abortStream();
                ctx.close();
                return;
            }
            businessExecutor
                    .submit(() -> {
                        response.stream().produce(new HttpStreamSink(ctx));
                        return null;
                    })
                    .whenComplete((ignored, error) -> executeOnEventLoop(ctx, () -> {
                        if (error != null) response.abortStream();
                        if (!ctx.channel().isActive()) return;
                        var end = ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
                        if (error != null || !keepAlive) end.addListener(ChannelFutureListener.CLOSE);
                    }));
        });
    }

    private static void executeOnEventLoop(ChannelHandlerContext ctx, Runnable action) {
        try {
            if (ctx.executor().inEventLoop()) action.run();
            else ctx.executor().execute(action);
        } catch (RejectedExecutionException ignored) {
            // Channel/event-loop shutdown raced the business completion. There is nothing left to write.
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
            if (chunk == null || chunk.length == 0) return;
            if (!isOpen()) throw new IOException("HTTP stream is closed");
            if (ctx.executor().inEventLoop()) {
                throw new IllegalStateException("stream producer must not block the Netty event loop");
            }
            byte[] copy = chunk.clone();
            CompletableFuture<Void> completion = new CompletableFuture<>();
            try {
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        completion.completeExceptionally(new IOException("HTTP stream is closed"));
                        return;
                    }
                    ctx.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(copy)))
                            .addListener(future -> {
                                if (future.isSuccess()) completion.complete(null);
                                else completion.completeExceptionally(future.cause());
                            });
                });
            } catch (RejectedExecutionException e) {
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
                Thread.currentThread().interrupt();
                throw e;
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof Exception exception) throw exception;
                if (cause instanceof Error error) throw error;
                throw new IOException("stream write failed", cause);
            }
        }
    }
}
