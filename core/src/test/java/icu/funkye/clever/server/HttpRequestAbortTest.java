package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.upstream.ApacheAsyncHttpTransport;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http2.*;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpRequestAbortTest {
    @ParameterizedTest
    @EnumSource(ProtocolTestClient.Protocol.class)
    void disconnectNotifiesTheActiveRequestAndLetsTheHandlerFinish(ProtocolTestClient.Protocol protocol)
            throws Exception {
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
            try {
                if (protocol == ProtocolTestClient.Protocol.HTTP11) {
                    try (var socket = new Socket()) {
                        socket.connect(new InetSocketAddress("127.0.0.1", server.port()), 3_000);
                        socket.setSoLinger(true, 0);
                        String request = "GET /hold HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\n\r\n";
                        socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                        assertThat(exchange.entered.await(3, TimeUnit.SECONDS)).isTrue();
                    }
                } else {
                    var response = server.get("/hold");
                    assertThat(exchange.entered.await(3, TimeUnit.SECONDS)).isTrue();
                    assertThat(response.cancel(true)).isTrue();
                }
                exchange.assertAbortWhileRunning();
                exchange.release.countDown();
                assertThat(exchange.finished.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(server.get("/ok").get(3, TimeUnit.SECONDS)).isEqualTo("ok");
                if (protocol == ProtocolTestClient.Protocol.H2C)
                    assertThat(server.connections.get()).isEqualTo(1);
            } finally {
                exchange.release.countDown();
            }
        }
        assertThat(normal.get().isAborted()).isFalse();
        assertThat(normal.get().whenAborted().toCompletableFuture()).isNotDone();
    }

    @Test
    void apacheCancellationClosesAnInFlightHttp2Exchange() throws Exception {
        var exchange = new ObservedExchange();
        var router = new Router();
        router.get("/hold", request -> exchange.hold(request.requestAborted()));
        try (var server = new TcpListener(router, ProtocolTestClient.Protocol.HTTP11);
                var apache = new ApacheAsyncHttpTransport(
                        1, Duration.ofSeconds(3), javax.net.ssl.SSLContext.getDefault(), null, true)) {
            var request = java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create("http://127.0.0.1:" + server.port() + "/hold"))
                    .GET()
                    .build();
            var pending = apache.sendAsync(request, null, Duration.ofSeconds(6), 128, () -> {}, () -> {});
            try {
                assertThat(exchange.entered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(pending.cancel(true)).isTrue();
                exchange.assertAbortWhileRunning();
            } finally {
                exchange.release.countDown();
            }
        }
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
    @EnumSource(ProtocolTestClient.Protocol.class)
    void failedStreamingResponseClosesTransportAndNotifiesTheRequest(ProtocolTestClient.Protocol protocol)
            throws Exception {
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
            assertThatThrownBy(() -> server.get("/broken").get(3, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class);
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
        private final AtomicInteger connections = new AtomicInteger();
        private final ProtocolTestClient client;
        private final Channel h2Connection;
        private final Channel listener;

        TcpListener(Router router, ProtocolTestClient.Protocol protocol) throws InterruptedException {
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
            client = protocol == ProtocolTestClient.Protocol.HTTP11 ? new ProtocolTestClient(protocol) : null;
            h2Connection = client != null
                    ? null
                    : new Bootstrap()
                            .group(workers)
                            .channel(NioSocketChannel.class)
                            .handler(new ChannelInitializer<SocketChannel>() {
                                @Override
                                protected void initChannel(SocketChannel channel) {
                                    channel.pipeline()
                                            .addLast(Http2FrameCodecBuilder.forClient()
                                                    .build());
                                    channel.pipeline()
                                            .addLast(new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
                                                @Override
                                                protected void initChannel(Channel channel) {
                                                    channel.close();
                                                }
                                            }));
                                }
                            })
                            .connect(listener.localAddress())
                            .sync()
                            .channel();
        }

        int port() {
            return ((InetSocketAddress) listener.localAddress()).getPort();
        }

        Future<String> get(String path) throws Exception {
            int port = port();
            if (client != null) {
                var pending = client.get(port, path);
                var result = new CompletableFuture<String>();
                Thread.ofVirtual().start(() -> {
                    try {
                        result.complete(pending.get().getBodyText());
                    } catch (Exception failure) {
                        result.completeExceptionally(failure);
                    }
                });
                result.whenComplete((body, failure) -> {
                    if (result.isCancelled()) pending.cancel(true);
                });
                return result;
            }
            var result = new CompletableFuture<String>();
            var stream = new Http2StreamChannelBootstrap(h2Connection)
                    .handler(new H2Response(result))
                    .open()
                    .get();
            var headers = new DefaultHttp2Headers()
                    .method("GET")
                    .scheme("http")
                    .authority("127.0.0.1:" + port)
                    .path(path);
            stream.writeAndFlush(new DefaultHttp2HeadersFrame(headers, true)).addListener(write -> {
                if (!write.isSuccess()) result.completeExceptionally(write.cause());
            });
            result.whenComplete((body, failure) -> {
                if (result.isCancelled()) stream.writeAndFlush(new DefaultHttp2ResetFrame(Http2Error.CANCEL));
            });
            return result;
        }

        @Override
        public void close() {
            if (client != null) client.close();
            if (h2Connection != null) h2Connection.close().syncUninterruptibly();
            listener.close().syncUninterruptibly();
            business.close();
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    private static final class H2Response extends SimpleChannelInboundHandler<Http2StreamFrame> {
        private final CompletableFuture<String> result;
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();

        H2Response(CompletableFuture<String> result) {
            this.result = result;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Http2StreamFrame frame) throws IOException {
            if (frame instanceof Http2DataFrame data) {
                data.content()
                        .getBytes(
                                data.content().readerIndex(),
                                body,
                                data.content().readableBytes());
                if (data.isEndStream()) result.complete(body.toString(StandardCharsets.UTF_8));
            } else if (frame instanceof Http2HeadersFrame headers && headers.isEndStream()) {
                result.complete(body.toString(StandardCharsets.UTF_8));
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            result.completeExceptionally(new IOException("HTTP/2 stream closed before response completion"));
            super.channelInactive(ctx);
        }
    }
}
