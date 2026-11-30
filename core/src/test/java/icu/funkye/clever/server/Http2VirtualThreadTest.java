package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class Http2VirtualThreadTest {
    @Test
    void slowStreamDoesNotBlockAnotherStreamAndBothRunOnVirtualThreads() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var virtual = new AtomicBoolean(true);
        var router = new Router();
        router.get("/slow", request -> {
            virtual.compareAndSet(true, Thread.currentThread().isVirtual());
            started.countDown();
            if (!release.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("slow request not released");
            return GatewayResponse.text(200, "slow");
        });
        router.get("/fast", request -> {
            virtual.compareAndSet(true, Thread.currentThread().isVirtual());
            return GatewayResponse.text(200, "fast");
        });
        var boss = new NioEventLoopGroup(1);
        var workers = new NioEventLoopGroup(1);
        try (var business = new BusinessExecutor();
                var client = new ProtocolTestClient(ProtocolTestClient.Protocol.H2C)) {
            var config = CleverConfig.fromSystem();
            var guard = new HttpSecurityGuard(config);
            Channel listener = new ServerBootstrap()
                    .group(boss, workers)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            CleartextHttp2Initializer.configure(
                                    channel.pipeline(),
                                    config,
                                    business,
                                    guard,
                                    router,
                                    PlatformRuntimeMetrics.disabled());
                        }
                    })
                    .bind(new InetSocketAddress("127.0.0.1", 0))
                    .sync()
                    .channel();
            try {
                int port = ((InetSocketAddress) listener.localAddress()).getPort();
                var http1 = java.net.http.HttpClient.newBuilder()
                        .version(java.net.http.HttpClient.Version.HTTP_1_1)
                        .build();
                var http1Request = java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("http://127.0.0.1:" + port + "/fast"))
                        .GET()
                        .build();
                assertThat(http1.send(http1Request, java.net.http.HttpResponse.BodyHandlers.ofString())
                                .body())
                        .isEqualTo("fast");
                var slow = client.get(port, "/slow");
                try {
                    assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
                    assertThat(client.get(port, "/fast")
                                    .get(2, TimeUnit.SECONDS)
                                    .getBodyText())
                            .isEqualTo("fast");
                } finally {
                    release.countDown();
                }
                assertThat(slow.get(3, TimeUnit.SECONDS).getBodyText()).isEqualTo("slow");
                assertThat(virtual).isTrue();
            } finally {
                listener.close().syncUninterruptibly();
            }
        } finally {
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
