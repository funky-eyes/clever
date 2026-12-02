package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.routing.WebSocketEndpoint;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpMessage;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.codec.http2.CleartextHttp2ServerUpgradeHandler;
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.codec.http2.Http2MultiplexCodec;
import io.netty.handler.codec.http2.Http2ServerUpgradeCodec;
import io.netty.util.AsciiString;
import io.netty.util.ReferenceCountUtil;

/** Supports both h2c Upgrade and HTTP/2 prior knowledge while retaining HTTP/1.1 fallback. */
final class CleartextHttp2Initializer {
    private CleartextHttp2Initializer() {}

    static void configure(
            io.netty.channel.ChannelPipeline pipeline,
            CleverConfig config,
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            PlatformRuntimeMetrics metrics) {
        configure(pipeline, config, businessExecutor, securityGuard, router, metrics, null);
    }

    static void configure(
            io.netty.channel.ChannelPipeline pipeline,
            CleverConfig config,
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            PlatformRuntimeMetrics metrics,
            WebSocketEndpoint websocket) {
        HttpServerCodec sourceCodec = new HttpServerCodec();
        HttpServerUpgradeHandler.UpgradeCodecFactory factory = protocol -> {
            if (!AsciiString.contentEquals(Http2CodecUtil.HTTP_UPGRADE_PROTOCOL_NAME, protocol)) return null;
            Http2MultiplexCodec codec =
                    Http2Pipeline.newMultiplexCodec(config, businessExecutor, securityGuard, router, metrics);
            return new Http2ServerUpgradeCodec(codec);
        };
        HttpServerUpgradeHandler upgradeHandler = new HttpServerUpgradeHandler(sourceCodec, factory);
        Http2MultiplexCodec priorKnowledgeCodec =
                Http2Pipeline.newMultiplexCodec(config, businessExecutor, securityGuard, router, metrics);

        pipeline.addLast(
                "h2c-detect", new CleartextHttp2ServerUpgradeHandler(sourceCodec, upgradeHandler, priorKnowledgeCodec));
        pipeline.addLast("http1-fallback", new ChannelInboundHandlerAdapter() {
            private boolean installed;

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                if (!installed && msg instanceof HttpMessage) {
                    installed = true;
                    ctx.pipeline()
                            .addAfter(
                                    ctx.name(),
                                    "http1-timing",
                                    new HttpTransportMetricsHandler(metrics, PlatformRuntimeMetrics.Protocol.HTTP1));
                    ctx.pipeline().addAfter("http1-timing", "http1-order", new Http1PipelineGate(websocket != null));
                    ctx.pipeline()
                            .addAfter(
                                    "http1-order",
                                    "http1-aggregate",
                                    new Http1RequestAggregator(config.maxRequestBytes()));
                    String last = "http1-aggregate";
                    if (websocket != null) {
                        ctx.pipeline()
                                .addAfter(
                                        last,
                                        "websocket-upgrade",
                                        new Http1WebSocketUpgrade(
                                                businessExecutor, securityGuard, router, "http", metrics, websocket));
                        last = "websocket-upgrade";
                    }
                    ctx.pipeline()
                            .addAfter(
                                    last,
                                    "dispatch",
                                    new HttpRequestDispatcher(
                                            businessExecutor, securityGuard, router, "http", metrics));
                    ctx.pipeline().remove(this);
                }
                ctx.fireChannelRead(ReferenceCountUtil.retain(msg));
                ReferenceCountUtil.release(msg);
            }
        });
    }
}
