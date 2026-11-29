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
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.codec.http2.Http2MultiplexCodec;
import io.netty.handler.codec.http2.Http2MultiplexCodecBuilder;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;

final class Http2Pipeline {
    private static final Http2StreamFrameToHttpObjectCodec STREAM_CODEC = new Http2StreamFrameToHttpObjectCodec(true);

    private Http2Pipeline() {}

    static Http2MultiplexCodec newMultiplexCodec(
            CleverConfig config,
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            PlatformRuntimeMetrics metrics) {
        var settings = Http2Settings.defaultSettings();
        // Netty defaults this setting to 100; omit it to use the protocol's unlimited default.
        settings.remove(Http2CodecUtil.SETTINGS_MAX_CONCURRENT_STREAMS);
        return Http2MultiplexCodecBuilder.forServer(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline()
                                .addLast("stream-metrics", new NettyChannelMetricsHandler(metrics, "http2_stream"));
                        ch.pipeline().addLast("h2-to-http", STREAM_CODEC);
                        ch.pipeline()
                                .addLast(
                                        "h2-timing",
                                        new HttpTransportMetricsHandler(
                                                metrics, PlatformRuntimeMetrics.Protocol.HTTP2));
                        ch.pipeline().addLast("h2-aggregate", new HttpObjectAggregator(config.maxRequestBytes()));
                        // No fixed scheme: HttpRequestDispatcher consumes Netty's x-http2-scheme extension generated
                        // from
                        // the HTTP/2 :scheme pseudo-header, preserving the effective URI across TLS-terminating
                        // proxies.
                        ch.pipeline()
                                .addLast(
                                        "dispatch",
                                        new HttpRequestDispatcher(
                                                businessExecutor, securityGuard, router, null, metrics));
                    }
                })
                // Netty 4.2.18 keeps RFC 9113 mandatory pseudo-header validation opt-in for compatibility. Clever is an
                // origin gateway, so malformed requests missing :method/:scheme/:path/:authority must never reach
                // routing.
                .initialSettings(settings)
                .validateRequiredPseudoHeaders(true)
                .build();
    }

    static ChannelHandler newServerHandler(
            CleverConfig config,
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            PlatformRuntimeMetrics metrics) {
        return newMultiplexCodec(config, businessExecutor, securityGuard, router, metrics);
    }
}
