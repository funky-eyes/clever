package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3ServerConnectionHandler;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicStreamChannel;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

final class Http3Server {
    private Http3Server() {}

    static Channel bind(
            CleverConfig config,
            TransportSelection transport,
            EventLoopGroup workerGroup,
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            PlatformRuntimeMetrics metrics)
            throws Exception {
        QuicSslContext sslContext = TlsContexts.quic(config);
        HmacQuicTokenHandler tokenHandler =
                HmacQuicTokenHandler.create(config.quicTokenSecret().orElse(null), config.quicTokenTtl());
        ChannelHandler codec = Http3.newQuicServerCodecBuilder()
                .sslContext(sslContext)
                .maxIdleTimeout(30, TimeUnit.SECONDS)
                .initialMaxData(16 * 1024 * 1024)
                .initialMaxStreamDataBidirectionalLocal(config.maxRequestBytes())
                .initialMaxStreamDataBidirectionalRemote(config.maxRequestBytes())
                // QUIC requires finite stream credit. The RFC 9000 maximum does not impose an
                // operational default concurrency limit on HTTP/3 requests.
                .initialMaxStreamsBidirectional(1L << 60)
                .tokenHandler(tokenHandler)
                .handler(new ChannelInitializer<QuicChannel>() {
                    @Override
                    protected void initChannel(QuicChannel ch) {
                        ch.pipeline().addLast("channel-metrics", new NettyChannelMetricsHandler(metrics, "quic"));
                        ch.pipeline()
                                .addLast(new Http3ServerConnectionHandler(new ChannelInitializer<QuicStreamChannel>() {
                                    @Override
                                    protected void initChannel(QuicStreamChannel stream) {
                                        stream.pipeline()
                                                .addLast(
                                                        "stream-metrics",
                                                        new NettyChannelMetricsHandler(metrics, "http3_stream"));
                                        stream.pipeline()
                                                .addLast(new Http3RequestDispatcher(
                                                        config.maxRequestBytes(),
                                                        businessExecutor,
                                                        securityGuard,
                                                        router,
                                                        metrics));
                                    }
                                }));
                    }
                })
                .build();

        return new Bootstrap()
                .group(workerGroup)
                .channel(transport.datagramChannel())
                .handler(codec)
                .bind(new InetSocketAddress(config.host(), config.http3Port()))
                .sync()
                .channel();
    }
}
