package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.routing.WebSocketEndpoint;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.ssl.SslContext;

import java.net.InetSocketAddress;

final class HttpTcpServer {
    private HttpTcpServer() {}

    static Channel bind(
            CleverConfig config,
            TransportSelection transport,
            EventLoopGroup bossGroup,
            EventLoopGroup workerGroup,
            BusinessExecutor businessExecutor,
            HttpSecurityGuard securityGuard,
            Router router,
            PlatformRuntimeMetrics metrics,
            WebSocketEndpoint websocket)
            throws Exception {
        SslContext sslContext = TlsContexts.tcp(config);
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(transport.serverChannel())
                .option(ChannelOption.SO_BACKLOG, 1024)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast("channel-metrics", new NettyChannelMetricsHandler(metrics, "tcp"));
                        if (sslContext != null) {
                            ch.pipeline().addLast("ssl", sslContext.newHandler(ch.alloc()));
                            ch.pipeline()
                                    .addLast(
                                            "alpn",
                                            new HttpProtocolNegotiationHandler(
                                                    config,
                                                    businessExecutor,
                                                    securityGuard,
                                                    router,
                                                    metrics,
                                                    websocket));
                        } else if (config.h2cEnabled()) {
                            CleartextHttp2Initializer.configure(
                                    ch.pipeline(), config, businessExecutor, securityGuard, router, metrics, websocket);
                        } else {
                            ch.pipeline().addLast("http1-codec", new HttpServerCodec());
                            ch.pipeline()
                                    .addLast(
                                            "http1-timing",
                                            new HttpTransportMetricsHandler(
                                                    metrics, PlatformRuntimeMetrics.Protocol.HTTP1));
                            ch.pipeline().addLast("http1-order", new Http1PipelineGate(websocket != null));
                            ch.pipeline()
                                    .addLast("http1-aggregate", new Http1RequestAggregator(config.maxRequestBytes()));
                            if (websocket != null)
                                ch.pipeline()
                                        .addLast(
                                                "websocket-upgrade",
                                                new Http1WebSocketUpgrade(
                                                        businessExecutor,
                                                        securityGuard,
                                                        router,
                                                        "http",
                                                        metrics,
                                                        websocket));
                            ch.pipeline()
                                    .addLast(
                                            "dispatch",
                                            new HttpRequestDispatcher(
                                                    businessExecutor, securityGuard, router, "http", metrics));
                        }
                    }
                });
        return bootstrap
                .bind(new InetSocketAddress(config.host(), config.tcpPort()))
                .sync()
                .channel();
    }
}
