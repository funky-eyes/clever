package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.routing.WebSocketEndpoint;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;

final class HttpProtocolNegotiationHandler extends ApplicationProtocolNegotiationHandler {
    private final CleverConfig config;
    private final BusinessExecutor businessExecutor;
    private final HttpSecurityGuard securityGuard;
    private final Router router;
    private final PlatformRuntimeMetrics metrics;
    private final WebSocketEndpoint websocket;

    HttpProtocolNegotiationHandler(
            CleverConfig config,
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            PlatformRuntimeMetrics metrics,
            WebSocketEndpoint websocket) {
        super(ApplicationProtocolNames.HTTP_1_1);
        this.config = config;
        this.businessExecutor = businessExecutor;
        this.securityGuard = securityGuard;
        this.router = router;
        this.metrics = metrics;
        this.websocket = websocket;
    }

    @Override
    protected void configurePipeline(ChannelHandlerContext ctx, String protocol) {
        if (ApplicationProtocolNames.HTTP_2.equals(protocol)) {
            ctx.pipeline()
                    .addLast(
                            "h2",
                            Http2Pipeline.newServerHandler(config, businessExecutor, securityGuard, router, metrics));
            return;
        }
        if (ApplicationProtocolNames.HTTP_1_1.equals(protocol)) {
            ctx.pipeline().addLast("http1-codec", new HttpServerCodec());
            ctx.pipeline()
                    .addLast(
                            "http1-timing",
                            new HttpTransportMetricsHandler(metrics, PlatformRuntimeMetrics.Protocol.HTTP1));
            ctx.pipeline().addLast("http1-order", new Http1PipelineGate(websocket != null));
            ctx.pipeline().addLast("http1-aggregate", new Http1RequestAggregator(config.maxRequestBytes()));
            if (websocket != null)
                ctx.pipeline()
                        .addLast(
                                "websocket-upgrade",
                                new Http1WebSocketUpgrade(
                                        businessExecutor, securityGuard, router, "https", metrics, websocket));
            ctx.pipeline()
                    .addLast(
                            "dispatch",
                            new HttpRequestDispatcher(businessExecutor, securityGuard, router, "https", metrics));
            return;
        }
        throw new IllegalStateException("Unsupported ALPN protocol: " + protocol);
    }
}
