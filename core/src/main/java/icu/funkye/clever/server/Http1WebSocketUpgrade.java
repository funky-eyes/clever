package icu.funkye.clever.server;

import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.ForwardedFor;
import icu.funkye.clever.routing.ForwardedForContext;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.routing.WebSocketEndpoint;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.Utf8FrameValidator;
import io.netty.handler.codec.http.websocketx.WebSocketDecoderConfig;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.util.AsciiString;

import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

/** Commits an HTTP/1.1 Upgrade only after the application has admitted and opened the session. */
final class Http1WebSocketUpgrade extends SimpleChannelInboundHandler<FullHttpRequest> {
    private static final String PATH = "/v1/realtime";
    private static final WebSocketDecoderConfig DECODER = WebSocketDecoderConfig.newBuilder()
            .maxFramePayloadLength(WebSocketEndpoint.MAX_MESSAGE_BYTES)
            .expectMaskedFrames(true)
            .allowMaskMismatch(false)
            .allowExtensions(false)
            .closeOnProtocolViolation(false)
            .withUTF8Validator(true)
            .build();

    private final BusinessExecutor executor;
    private final HttpSecurityGuard guard;
    private final Router router;
    private final String scheme;
    private final PlatformRuntimeMetrics metrics;
    private final WebSocketEndpoint endpoint;

    Http1WebSocketUpgrade(
            BusinessExecutor executor,
            HttpSecurityGuard guard,
            Router router,
            String scheme,
            PlatformRuntimeMetrics metrics,
            WebSocketEndpoint endpoint) {
        super(FullHttpRequest.class);
        this.executor = executor;
        this.guard = guard;
        this.router = router;
        this.scheme = scheme;
        this.metrics = metrics;
        this.endpoint = endpoint;
    }

    static boolean matches(HttpRequest request) {
        return PATH.equals(request.uri()) || request.uri().startsWith(PATH + "?");
    }

    /** Validate framing before aggregation can remove Transfer-Encoding or consume trailers. */
    static boolean invalidFraming(HttpRequest request) {
        var headers = request.headers();
        var lengths = headers.getAll(HttpHeaderNames.CONTENT_LENGTH);
        return !request.decoderResult().isSuccess()
                || headers.contains(HttpHeaderNames.TRANSFER_ENCODING)
                || headers.contains(HttpHeaderNames.EXPECT)
                || !(lengths.isEmpty() || lengths.equals(List.of("0")));
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (!matches(request)) {
            ctx.fireChannelRead(request.retain());
            return;
        }

        var gate = ctx.pipeline().get(Http1PipelineGate.class);
        if (gate == null || !gate.startUpgrade()) {
            ctx.close();
            return;
        }
        GatewayResponse rejection = validateHandshake(request);
        if (rejection != null) {
            reject(ctx, rejection);
            return;
        }

        var abort = new TransportRequestAbort();
        ctx.channel().closeFuture().addListener(ignored -> abort.abort());
        var bridge = new WebSocketBridge(ctx.channel());
        var retained = request.retain();
        var upstreamRecorder = HttpTransportMetricsHandler.currentUpstreamRecorder(ctx);
        var remote = ctx.channel().remoteAddress();
        String forwardedFor =
                ForwardedFor.appendImmediatePeerAddress(request.headers().getAll("x-forwarded-for"), remote);

        executor.submit(() -> {
                    var scope = metrics.beginBusiness(PlatformRuntimeMetrics.Protocol.HTTP1);
                    try (scope) {
                        if (abort.isAborted()) return null;
                        GatewayRequest adapted;
                        try {
                            adapted = NettyRequestAdapter.copy(retained, remote, abort);
                        } catch (IllegalArgumentException invalidTarget) {
                            return WebSocketEndpoint.OpenResult.reject(badHandshake());
                        }
                        return ForwardedForContext.call(forwardedFor, () -> {
                            try {
                                return open(adapted, bridge);
                            } catch (Exception failure) {
                                if (failure instanceof InterruptedException)
                                    Thread.currentThread().interrupt();
                                return WebSocketEndpoint.OpenResult.reject(setupFailed());
                            }
                        });
                    } finally {
                        if (scope != null && upstreamRecorder != null) upstreamRecorder.accept(scope.upstreamNanos());
                    }
                })
                .whenComplete((result, error) -> {
                    Runnable complete = () -> {
                        try {
                            finishUpgrade(ctx, retained, result, error, bridge);
                        } catch (RuntimeException failure) {
                            ctx.close();
                        } finally {
                            retained.release();
                        }
                    };
                    try {
                        ctx.executor().execute(complete);
                    } catch (RejectedExecutionException ignored) {
                        retained.release();
                        abandon(result);
                    }
                });
    }

    private WebSocketEndpoint.OpenResult open(GatewayRequest original, WebSocketBridge bridge) throws Exception {
        GatewayResponse rejection = guard.validate(original, scheme);
        if (rejection != null) return WebSocketEndpoint.OpenResult.reject(rejection);
        GatewayRequest request = router.beforeHttp(original);
        if (request != original) {
            rejection = guard.validate(request, scheme);
            if (rejection != null) return WebSocketEndpoint.OpenResult.reject(rejection);
            // The validated wire target, framing and method define the transport session.
            if (!PATH.equals(request.path())
                    || !"GET".equals(request.method())
                    || !java.util.Objects.equals(original.query(), request.query())
                    || request.body().length != 0) return WebSocketEndpoint.OpenResult.reject(badHandshake());
        }
        return original.requestAborted().isAborted() ? null : endpoint.open(request, bridge);
    }

    private void finishUpgrade(
            ChannelHandlerContext ctx,
            FullHttpRequest request,
            WebSocketEndpoint.OpenResult result,
            Throwable error,
            WebSocketBridge bridge) {
        if (!bridge.isOpen()) {
            abandon(result);
            return;
        }
        if (error != null || result == null) {
            reject(
                    ctx,
                    error instanceof BusinessExecutor.SubmissionRejectedException
                            ? HttpRequestDispatch.failureResponse(error)
                            : setupFailed());
            return;
        }
        if (result.rejection() != null) {
            reject(ctx, result.rejection());
            return;
        }

        bridge.attach(result.session());
        ctx.channel().config().setAutoRead(false);
        ctx.pipeline().addAfter(ctx.name(), "websocket-utf8", new Utf8FrameValidator(false));
        ctx.pipeline()
                .addAfter(
                        "websocket-utf8",
                        "websocket-aggregate",
                        new WebSocketFrameAggregator(WebSocketEndpoint.MAX_MESSAGE_BYTES));
        ctx.pipeline().addAfter("websocket-aggregate", "websocket-bridge", bridge);
        String location = ("https".equals(scheme) ? "wss://" : "ws://")
                + request.headers().get(HttpHeaderNames.HOST)
                + PATH;
        var handshaker = new WebSocketServerHandshakerFactory(location, null, DECODER).newHandshaker(request);
        if (handshaker == null) {
            ctx.close();
            return;
        }
        handshaker.handshake(ctx.channel(), request).addListener(done -> {
            if (!done.isSuccess() || !ctx.channel().isActive()) {
                ctx.close();
                return;
            }
            ctx.pipeline().remove(Http1PipelineGate.class);
            ctx.pipeline().remove(HttpTransportMetricsHandler.class);
            ctx.pipeline().remove(HttpRequestDispatcher.class);
            ctx.pipeline().remove(this);
            bridge.connected();
        });
    }

    private static void abandon(WebSocketEndpoint.OpenResult result) {
        if (result != null && result.session() != null) WebSocketBridge.closeSession(result.session(), 1006, "");
    }

    private static GatewayResponse validateHandshake(FullHttpRequest request) {
        if (!HttpMethod.GET.equals(request.method()))
            return GatewayResponse.problem(
                    405, "method_not_allowed", "Method Not Allowed", "WebSocket Upgrade requires GET");
        var headers = request.headers();
        if (!HttpVersion.HTTP_1_1.equals(request.protocolVersion())
                || invalidFraming(request)
                || request.content().isReadable()
                || !request.trailingHeaders().isEmpty()
                || headers.contains(HttpHeaderNames.SEC_WEBSOCKET_PROTOCOL)
                || headers.getAll(HttpHeaderNames.ORIGIN).stream().anyMatch(String::isBlank)) return badHandshake();
        if (!headers.getAll(HttpHeaderNames.SEC_WEBSOCKET_VERSION).equals(List.of("13"))) {
            var upgradeRequired = GatewayResponse.problem(
                    426, "websocket_upgrade_required", "Upgrade Required", "WebSocket version 13 is required");
            var upgradeHeaders = new HashMap<>(upgradeRequired.headers());
            upgradeHeaders.put("sec-websocket-version", "13");
            upgradeHeaders.put("upgrade", "websocket");
            return upgradeRequired.withHeaders(upgradeHeaders);
        }
        var upgrades = headers.getAll(HttpHeaderNames.UPGRADE);
        var keys = headers.getAll(HttpHeaderNames.SEC_WEBSOCKET_KEY);
        if (upgrades.size() != 1
                || !AsciiString.contentEqualsIgnoreCase(HttpHeaderValues.WEBSOCKET, upgrades.getFirst())
                || !validConnection(headers.getAll(HttpHeaderNames.CONNECTION))
                || keys.size() != 1
                || !validKey(keys.getFirst())) return badHandshake();
        return null;
    }

    private static boolean validConnection(List<String> values) {
        boolean upgraded = false;
        for (var value : values) {
            for (var token : value.split(",", -1)) {
                String option = stripOws(token);
                if (AsciiString.contentEqualsIgnoreCase(HttpHeaderValues.UPGRADE, option) && !upgraded) upgraded = true;
                else if (!AsciiString.contentEqualsIgnoreCase(HttpHeaderValues.KEEP_ALIVE, option)) return false;
            }
        }
        return upgraded;
    }

    private static String stripOws(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && (value.charAt(start) == ' ' || value.charAt(start) == '\t')) start++;
        while (end > start && (value.charAt(end - 1) == ' ' || value.charAt(end - 1) == '\t')) end--;
        return value.substring(start, end);
    }

    private static boolean validKey(String key) {
        if (key.length() != 24) return false;
        try {
            byte[] decoded = Base64.getDecoder().decode(key);
            return decoded.length == 16
                    && Base64.getEncoder().encodeToString(decoded).equals(key);
        } catch (IllegalArgumentException invalidKey) {
            return false;
        }
    }

    private static GatewayResponse setupFailed() {
        return GatewayResponse.problem(502, "websocket_upgrade_failed", "Bad Gateway", "WebSocket setup failed");
    }

    static GatewayResponse badHandshake() {
        return GatewayResponse.problem(
                400, "invalid_websocket_upgrade", "Bad Request", "Invalid WebSocket Upgrade request");
    }

    static void reject(ChannelHandlerContext ctx, GatewayResponse rejection) {
        var response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(rejection.status()),
                Unpooled.wrappedBuffer(rejection.body()));
        rejection.withNoStore().headers().forEach(response.headers()::set);
        response.headers().remove(HttpHeaderNames.TRANSFER_ENCODING);
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        response.headers()
                .setInt(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes());
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }
}
