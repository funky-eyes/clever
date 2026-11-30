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
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class Http2DefaultStreamConcurrencyTest {
    @Test
    void oneConnectionCanAdmitMoreThanOneHundredConcurrentStreams() throws Exception {
        int count = 120;
        var entered = new CountDownLatch(count);
        var release = new CountDownLatch(1);
        var router = new Router();
        router.get("/ready", request -> GatewayResponse.text(200, "ready"));
        router.get("/hold", request -> {
            entered.countDown();
            if (!release.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("test stream not released");
            return GatewayResponse.text(200, "ok");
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
                assertThat(client.get(port, "/ready").get(5, TimeUnit.SECONDS).getBodyText())
                        .isEqualTo("ready");
                var calls = new ArrayList<
                        java.util.concurrent.Future<org.apache.hc.client5.http.async.methods.SimpleHttpResponse>>();
                try {
                    for (int i = 0; i < count; i++) {
                        calls.add(client.get(port, "/hold"));
                    }
                    assertThat(entered.await(15, TimeUnit.SECONDS)).isTrue();
                    release.countDown();
                    for (var call : calls)
                        assertThat(call.get(10, TimeUnit.SECONDS).getBodyText()).isEqualTo("ok");
                } finally {
                    release.countDown();
                }
            } finally {
                listener.close().syncUninterruptibly();
            }
        } finally {
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
