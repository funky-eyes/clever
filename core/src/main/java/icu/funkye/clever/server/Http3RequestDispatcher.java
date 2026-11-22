package icu.funkye.clever.server;

import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.RouteMatch;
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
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
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private final Map<String, List<String>> headers = new LinkedHashMap<>();
    private String method;
    private String uri;
    private String requestScheme;
    private boolean initialHeadersReceived;
    private boolean tooLarge;

    Http3RequestDispatcher(
            int maxRequestBytes, BusinessExecutor businessExecutor, HttpSecurityGuard securityGuard, Router router) {
        this.maxRequestBytes = maxRequestBytes;
        this.businessExecutor = businessExecutor;
        this.securityGuard = securityGuard;
        this.router = router;
    }

    @Override
    protected void channelRead(ChannelHandlerContext ctx, Http3HeadersFrame frame) {
        Http3Headers source = frame.headers();
        if (mergeInitialRequestHeaders(headers, source, initialHeadersReceived)) {
            initialHeadersReceived = true;
            if (source.method() != null) method = source.method().toString();
            if (source.path() != null) uri = source.path().toString();
            if (source.scheme() != null) requestScheme = source.scheme().toString();
        }
        ReferenceCountUtil.release(frame);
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
        int readable = frame.content().readableBytes();
        if (body.size() + readable > maxRequestBytes) {
            tooLarge = true;
        } else {
            byte[] bytes = new byte[readable];
            frame.content().getBytes(frame.content().readerIndex(), bytes);
            body.writeBytes(bytes);
        }
        ReferenceCountUtil.release(frame);
    }

    @Override
    protected void channelInputClosed(ChannelHandlerContext ctx) {
        if (tooLarge) {
            write(ctx, GatewayResponse.text(413, "request too large"));
            return;
        }
        if (method == null) {
            write(ctx, GatewayResponse.text(400, "missing method"));
            return;
        }
        // RFC 9114 regular CONNECT intentionally omits :scheme and :path. Clever does not implement tunneling, so
        // classify it as a supported HTTP method with an unavailable feature (405), not as malformed pseudo-headers.
        if (RequestMethodPolicy.unsupportedConnect(method)) {
            write(ctx, GatewayResponse.text(405, "method not allowed"));
            return;
        }
        if (uri == null) {
            write(ctx, GatewayResponse.text(400, "missing path"));
            return;
        }
        String effectiveScheme = RequestSchemePolicy.normalize(requestScheme);
        if (effectiveScheme == null) {
            write(ctx, GatewayResponse.text(400, "invalid request scheme"));
            return;
        }
        byte[] requestBody = body.toByteArray();
        businessExecutor
                .submit(() -> {
                    RequestTargetParser.Parsed target;
                    try {
                        target = RequestTargetParser.parse(uri);
                    } catch (IllegalArgumentException invalidTarget) {
                        return GatewayResponse.text(400, "invalid request target");
                    }
                    GatewayRequest request = new GatewayRequest(
                            method,
                            target.path(),
                            target.query(),
                            headers,
                            requestBody,
                            ctx.channel().remoteAddress());
                    return dispatch(request, effectiveScheme);
                })
                .whenComplete((response, error) -> {
                    GatewayResponse ready =
                            error == null ? response : GatewayResponse.text(500, "internal server error");
                    if (!executeOnEventLoop(ctx, () -> write(ctx, ready))) {
                        StreamAbort.submit(businessExecutor, ready);
                    }
                });
    }

    private GatewayResponse dispatch(GatewayRequest original, String effectiveScheme) throws Exception {
        // Match HTTP/1.1 and HTTP/2: reject wire-level routing/origin/credential ambiguity before any HTTP plugin
        // observes the request, then validate the allowed transformed request again before route dispatch. :scheme is
        // captured from the initial HTTP/3 HEADERS frame and cannot be rewritten by application-header plugins.
        GatewayResponse rawRejected = securityGuard.validate(original, effectiveScheme);
        if (rawRejected != null) return router.afterHttp(original, rawRejected);

        GatewayRequest request = router.beforeHttp(original);
        GatewayResponse transformedRejected = securityGuard.validate(request, effectiveScheme);
        if (transformedRejected != null) return router.afterHttp(request, transformedRejected);
        RouteMatch route = router.lookup(request.method(), request.path());
        if (route == null) return router.afterHttp(request, GatewayResponse.text(404, "not found"));
        GatewayResponse response = route.handler().handle(request.withPathParams(route.pathParams()));
        if (response == null) response = GatewayResponse.text(500, "internal server error");
        return router.afterHttp(request, response);
    }

    private void write(ChannelHandlerContext ctx, GatewayResponse response) {
        if (!ctx.channel().isActive()) {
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
        ctx.write(headersFrame);
        ctx.writeAndFlush(new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(response.body())))
                .addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
    }

    private void writeStream(ChannelHandlerContext ctx, GatewayResponse response) {
        var aborted = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable abort = () -> {
            if (aborted.compareAndSet(false, true)) StreamAbort.submit(businessExecutor, response);
        };
        io.netty.channel.ChannelFutureListener onClose = ignored -> abort.run();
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
                abort.run();
                ctx.close();
                return;
            }
            businessExecutor
                    .submit(() -> {
                        response.stream().produce(new Http3StreamSink(ctx));
                        return null;
                    })
                    .whenComplete((ignored, error) -> {
                        if (!executeOnEventLoop(ctx, () -> {
                            if (error != null) abort.run();
                            if (!ctx.channel().isActive()) return;
                            if (error != null) {
                                ctx.close();
                                return;
                            }
                            var end = ctx.writeAndFlush(new DefaultHttp3DataFrame(Unpooled.EMPTY_BUFFER));
                            end.addListener(written -> {
                                if (!written.isSuccess()) abort.run();
                                else ctx.channel().closeFuture().removeListener(onClose);
                            });
                            end.addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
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
            // Event-loop shutdown raced the business completion.
            return false;
        }
    }

    private static final class Http3StreamSink implements GatewayStreamSink {
        private final ChannelHandlerContext ctx;

        private Http3StreamSink(ChannelHandlerContext ctx) {
            this.ctx = ctx;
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
                throw new IOException("HTTP/3 stream write failed", cause);
            }
        }
    }
}
