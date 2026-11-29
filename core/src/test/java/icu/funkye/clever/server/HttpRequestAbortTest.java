package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.Router;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpRequestAbortTest {
    @ParameterizedTest
    @EnumSource(
            value = HttpProtocol.class,
            names = {"HTTP11", "H2C"})
    void disconnectNotifiesTheActiveRequestAndLetsTheHandlerFinish(HttpProtocol protocol) throws Exception {
        var exchange = new ObservedExchange();
        var normal = new AtomicReference<RequestAbortSignal>();
        var router = new Router();
        router.get(
                "/hold", request -> exchange.hold(request.withHeaders(Map.of()).requestAborted()));
        router.get("/ok", request -> {
            normal.set(request.requestAborted());
            return GatewayResponse.text(200, "ok");
        });

        try (var server = new TcpListener(router, protocol)) {
            var response = server.get("/hold")
                    .responseSingle((headers, body) -> body.asString())
                    .toFuture();
            try {
                assertThat(exchange.entered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(response.cancel(true)).isTrue();
                exchange.assertAbortWhileRunning();
                exchange.release.countDown();
                assertThat(exchange.finished.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(server.get("/ok")
                                .responseSingle((headers, body) -> body.asString())
                                .block(Duration.ofSeconds(3)))
                        .isEqualTo("ok");
                if (protocol == HttpProtocol.H2C)
                    assertThat(server.connections.get()).isEqualTo(1);
            } finally {
                exchange.release.countDown();
            }
        }
        assertThat(normal.get().isAborted()).isFalse();
        assertThat(normal.get().whenAborted().toCompletableFuture()).isNotDone();
    }

    @Test
    void quicInputFinDoesNotAbortAnActiveRequestButClosingTheStreamDoes() throws Exception {
        var exchange = new ObservedExchange();
        var config = CleverConfig.fromSystem();
        var router = new Router();
        router.get("/hold", request -> exchange.hold(request.requestAborted()));
        try (var business = new BusinessExecutor()) {
            var dispatcher = new Http3RequestDispatcher(65536, business, new HttpSecurityGuard(config), router);
            var stream = new EmbeddedChannel(dispatcher);
            try {
                var headers = new DefaultHttp3HeadersFrame();
                headers.headers()
                        .method("GET")
                        .scheme("https")
                        .authority("localhost")
                        .path("/hold");
                stream.writeInbound(headers);
                stream.pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
                assertThat(exchange.entered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(exchange.signal.get().isAborted()).isFalse();
                stream.close();
                exchange.assertAbortWhileRunning();
            } finally {
                exchange.release.countDown();
                stream.finishAndReleaseAll();
            }
            assertThat(exchange.finished.await(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = HttpProtocol.class,
            names = {"HTTP11", "H2C"})
    void failedStreamingResponseClosesTransportAndNotifiesTheRequest(HttpProtocol protocol) throws Exception {
        var router = new Router();
        var notified = new CountDownLatch(1);
        router.get("/broken", request -> {
            request.requestAborted().whenAborted().thenRun(notified::countDown);
            return GatewayResponse.stream(200, Map.of("content-type", "text/event-stream"), sink -> {
                sink.write("data: partial\n\n".getBytes(StandardCharsets.UTF_8));
                throw new IOException("test producer failure");
            });
        });
        try (var server = new TcpListener(router, protocol)) {
            assertThatThrownBy(() -> server.get("/broken")
                            .responseSingle((headers, body) -> body.asString())
                            .block(Duration.ofSeconds(3)))
                    .hasMessageContaining("closed");
            assertThat(notified.await(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static final class ObservedExchange {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CountDownLatch finished = new CountDownLatch(1);
        private final AtomicReference<RequestAbortSignal> signal = new AtomicReference<>();
        private final AtomicReference<Thread> notifiedOn = new AtomicReference<>();
        private final CountDownLatch notified = new CountDownLatch(1);

        GatewayResponse hold(RequestAbortSignal abort) throws InterruptedException {
            signal.set(abort);
            abort.whenAborted().thenRun(() -> {
                notifiedOn.set(Thread.currentThread());
                notified.countDown();
            });
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("test handler not released");
                return GatewayResponse.text(200, "done");
            } finally {
                finished.countDown();
            }
        }

        void assertAbortWhileRunning() throws Exception {
            assertThat(notified.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(notifiedOn.get().isVirtual()).isTrue();
            assertThat(signal.get().isAborted()).isTrue();
            assertThat(signal.get().whenAborted().toCompletableFuture()).isCompleted();
            assertThat(finished.getCount()).isEqualTo(1);
        }
    }

    private static final class TcpListener implements AutoCloseable {
        private final NioEventLoopGroup boss = new NioEventLoopGroup(1);
        private final NioEventLoopGroup workers = new NioEventLoopGroup(1);
        private final BusinessExecutor business = new BusinessExecutor();
        private final ConnectionProvider pool = ConnectionProvider.create("request-abort-test", 1);
        private final AtomicInteger connections = new AtomicInteger();
        private final HttpClient client;
        private final Channel listener;

        TcpListener(Router router, HttpProtocol protocol) throws InterruptedException {
            var config = CleverConfig.fromSystem();
            var guard = new HttpSecurityGuard(config);
            listener = new ServerBootstrap()
                    .group(boss, workers)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            connections.incrementAndGet();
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
            client = HttpClient.create(pool).protocol(protocol).disableRetry(true);
        }

        HttpClient.ResponseReceiver<?> get(String path) {
            int port = ((InetSocketAddress) listener.localAddress()).getPort();
            return client.get().uri("http://127.0.0.1:" + port + path);
        }

        @Override
        public void close() {
            pool.disposeLater().block(Duration.ofSeconds(3));
            listener.close().syncUninterruptibly();
            business.close();
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
