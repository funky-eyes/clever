package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http2.Http2MultiplexCodec;
import io.netty.handler.codec.http2.Http2MultiplexCodecBuilder;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;

final class Http2Pipeline {
    private Http2Pipeline() {}

    static Http2MultiplexCodec newMultiplexCodec(
            CleverConfig config,
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            PlatformRuntimeMetrics metrics) {
        return newMultiplexCodec(config, businessExecutor, securityGuard, router, metrics, null);
    }

    static Http2MultiplexCodec newMultiplexCodec(
            CleverConfig config,
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            PlatformRuntimeMetrics metrics,
            String requestScheme) {
        return Http2MultiplexCodecBuilder.forServer(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel ch) {
                ch.pipeline().addLast("stream-metrics", new NettyChannelMetricsHandler(metrics, "http2_stream"));
                ch.pipeline().addLast("h2-to-http", new Http2StreamFrameToHttpObjectCodec(true));
                ch.pipeline().addLast("h2-aggregate", new HttpObjectAggregator(config.maxRequestBytes()));
                ch.pipeline().addLast("dispatch", new HttpRequestDispatcher(
                        businessExecutor, securityGuard, router, requestScheme));
            }
        }).build();
    }

    static ChannelHandler newServerHandler(
            CleverConfig config,
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            PlatformRuntimeMetrics metrics) {
        return newServerHandler(config, businessExecutor, securityGuard, router, metrics, null);
    }

    static ChannelHandler newServerHandler(
            CleverConfig config,
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            PlatformRuntimeMetrics metrics,
            String requestScheme) {
        return newMultiplexCodec(config, businessExecutor, securityGuard, router, metrics, requestScheme);
    }
}
