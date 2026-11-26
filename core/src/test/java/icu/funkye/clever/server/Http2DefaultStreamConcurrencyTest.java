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
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.net.InetSocketAddress;
import java.time.Duration;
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
        var pool = ConnectionProvider.create("h2-default-streams", 1);
        try (var business = new BusinessExecutor()) {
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
                var client = HttpClient.create(pool).protocol(HttpProtocol.H2C);
                assertThat(client.get()
                                .uri("http://127.0.0.1:" + port + "/ready")
                                .responseSingle((response, body) -> body.asString())
                                .block(Duration.ofSeconds(5)))
                        .isEqualTo("ready");
                var calls = new ArrayList<java.util.concurrent.CompletableFuture<String>>();
                try {
                    for (int i = 0; i < count; i++) {
                        calls.add(client.get()
                                .uri("http://127.0.0.1:" + port + "/hold")
                                .responseSingle((response, body) -> body.asString())
                                .toFuture());
                    }
                    assertThat(entered.await(15, TimeUnit.SECONDS)).isTrue();
                    release.countDown();
                    for (var call : calls)
                        assertThat(call.get(10, TimeUnit.SECONDS)).isEqualTo("ok");
                } finally {
                    release.countDown();
                }
            } finally {
                listener.close().syncUninterruptibly();
            }
        } finally {
            pool.disposeLater().block(Duration.ofSeconds(3));
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
