package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpServerCodec;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class Http1PipeliningVirtualThreadTest {
    @Test
    void responsesKeepRequestOrderWhenFirstHandlerIsDelayed() throws Exception {
        var firstStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var virtual = new AtomicBoolean(true);
        var router = new Router();
        router.get("/slow", request -> {
            virtual.compareAndSet(true, Thread.currentThread().isVirtual());
            firstStarted.countDown();
            if (!releaseFirst.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("first request not released");
            return GatewayResponse.text(200, "first");
        });
        router.get("/fast", request -> {
            virtual.compareAndSet(true, Thread.currentThread().isVirtual());
            return GatewayResponse.text(200, "second");
        });
        try (var server = new TestListener(router);
                var socket = server.connect()) {
            send(
                    socket,
                    "GET /slow HTTP/1.1\r\nHost: localhost\r\n\r\n"
                            + "GET /fast HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
            try {
                assertThat(firstStarted.await(3, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(150);
            } finally {
                releaseFirst.countDown();
            }
            var in = new BufferedInputStream(socket.getInputStream());
            assertThat(readResponse(in)).isEqualTo(new Response(200, "first"));
            assertThat(readResponse(in)).isEqualTo(new Response(200, "second"));
            assertThat(virtual).isTrue();
        }
    }

    @Test
    void unsafePipelinedRequestsExecuteInOrder() throws Exception {
        var firstStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var secondStarted = new CountDownLatch(1);
        var phase = new AtomicInteger();
        var router = new Router();
        router.post("/first", request -> {
            firstStarted.countDown();
            if (!releaseFirst.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("first request not released");
            phase.set(1);
            return GatewayResponse.text(200, "first");
        });
        router.post("/second", request -> {
            secondStarted.countDown();
            return GatewayResponse.text(200, Integer.toString(phase.get()));
        });
        try (var server = new TestListener(router);
                var socket = server.connect()) {
            send(
                    socket,
                    "POST /first HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n"
                            + "POST /second HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
            try {
                assertThat(firstStarted.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(secondStarted.await(150, TimeUnit.MILLISECONDS)).isFalse();
            } finally {
                releaseFirst.countDown();
            }
            var in = new BufferedInputStream(socket.getInputStream());
            assertThat(readResponse(in)).isEqualTo(new Response(200, "first"));
            assertThat(readResponse(in)).isEqualTo(new Response(200, "1"));
        }
    }

    @Test
    void transportRejectionCannotOvertakeAnEarlierRequest() throws Exception {
        var firstStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var router = new Router();
        router.get("/slow", request -> {
            firstStarted.countDown();
            if (!releaseFirst.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("first request not released");
            return GatewayResponse.text(200, "first");
        });
        try (var server = new TestListener(router);
                var socket = server.connect()) {
            send(
                    socket,
                    "GET /slow HTTP/1.1\r\nHost: localhost\r\n\r\n"
                            + "CONNECT example.test:443 HTTP/1.1\r\nHost: example.test:443\r\nConnection: close\r\n\r\n");
            var in = new BufferedInputStream(socket.getInputStream());
            try {
                assertThat(firstStarted.await(3, TimeUnit.SECONDS)).isTrue();
                socket.setSoTimeout(200);
                org.assertj.core.api.Assertions.assertThatThrownBy(in::read)
                        .isInstanceOf(java.net.SocketTimeoutException.class);
            } finally {
                releaseFirst.countDown();
            }
            socket.setSoTimeout(5000);
            assertThat(readResponse(in)).isEqualTo(new Response(200, "first"));
            Response rejected = readResponse(in);
            assertThat(rejected.status()).isEqualTo(405);
            assertThat(rejected.body()).contains("\"code\":\"method_not_allowed\"");
        }
    }

    @Test
    void oversizedPipelinedRequestCannotOvertakeEarlierResponse() throws Exception {
        var firstStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var router = new Router();
        router.get("/slow", request -> {
            firstStarted.countDown();
            if (!releaseFirst.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("first request not released");
            return GatewayResponse.text(200, "first");
        });
        try (var server = new TestListener(router);
                var socket = server.connect()) {
            send(
                    socket,
                    "GET /slow HTTP/1.1\r\nHost: localhost\r\n\r\n"
                            + "POST /large HTTP/1.1\r\nHost: localhost\r\nContent-Length: 65537\r\n\r\n");
            var in = new BufferedInputStream(socket.getInputStream());
            try {
                assertThat(firstStarted.await(3, TimeUnit.SECONDS)).isTrue();
                socket.setSoTimeout(200);
                org.assertj.core.api.Assertions.assertThatThrownBy(in::read)
                        .isInstanceOf(java.net.SocketTimeoutException.class);
            } finally {
                releaseFirst.countDown();
            }
            socket.setSoTimeout(5000);
            assertThat(readResponse(in)).isEqualTo(new Response(200, "first"));
            assertThat(readResponse(in).status()).isEqualTo(413);
        }
    }

    @Test
    void continueResponseWaitsForEarlierResponse() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var router = new Router();
        router.get("/slow", request -> {
            started.countDown();
            if (!release.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("first request not released");
            return GatewayResponse.text(200, "first");
        });
        router.post("/next", request -> GatewayResponse.text(200, "second"));
        try (var server = new TestListener(router);
                var socket = server.connect()) {
            send(
                    socket,
                    "GET /slow HTTP/1.1\r\nHost: localhost\r\n\r\n"
                            + "POST /next HTTP/1.1\r\nHost: localhost\r\nExpect: 100-continue\r\nContent-Length: 4\r\nConnection: close\r\n\r\n");
            var in = new BufferedInputStream(socket.getInputStream());
            try {
                assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
                socket.setSoTimeout(200);
                org.assertj.core.api.Assertions.assertThatThrownBy(in::read)
                        .isInstanceOf(java.net.SocketTimeoutException.class);
            } finally {
                release.countDown();
            }
            socket.setSoTimeout(5000);
            assertThat(readResponse(in)).isEqualTo(new Response(200, "first"));
            assertThat(line(in)).isEqualTo("HTTP/1.1 100 Continue");
            while (!line(in).isEmpty()) {
                /* ignore interim headers */
            }
            send(socket, "data");
            assertThat(readResponse(in)).isEqualTo(new Response(200, "second"));
        }
    }

    @Test
    void unsupportedExpectationClosesAfterOrderedResponse() throws Exception {
        var router = new Router();
        router.get("/first", request -> GatewayResponse.text(200, "first"));
        try (var server = new TestListener(router);
                var socket = server.connect()) {
            send(
                    socket,
                    "GET /first HTTP/1.1\r\nHost: localhost\r\n\r\n"
                            + "POST /next HTTP/1.1\r\nHost: localhost\r\nExpect: unsupported\r\nContent-Length: 4\r\n\r\n");
            var in = new BufferedInputStream(socket.getInputStream());
            assertThat(readResponse(in)).isEqualTo(new Response(200, "first"));
            assertThat(readResponse(in).status()).isEqualTo(417);
            assertThat(in.read()).isEqualTo(-1);
        }
    }

    @Test
    void streamedResponseFinishesBeforeNextRequestStarts() throws Exception {
        var streamStarted = new CountDownLatch(1);
        var releaseStream = new CountDownLatch(1);
        var nextStarted = new CountDownLatch(1);
        var virtual = new AtomicBoolean(true);
        var router = new Router();
        router.get(
                "/stream",
                request -> GatewayResponse.stream(200, Map.of("content-type", "text/plain"), sink -> {
                    virtual.compareAndSet(true, Thread.currentThread().isVirtual());
                    sink.write("first-".getBytes(StandardCharsets.UTF_8));
                    streamStarted.countDown();
                    if (!releaseStream.await(3, TimeUnit.SECONDS))
                        throw new IllegalStateException("stream not released");
                    sink.write("done".getBytes(StandardCharsets.UTF_8));
                }));
        router.get("/next", request -> {
            nextStarted.countDown();
            return GatewayResponse.text(200, "second");
        });
        try (var server = new TestListener(router);
                var socket = server.connect()) {
            send(
                    socket,
                    "GET /stream HTTP/1.1\r\nHost: localhost\r\n\r\n"
                            + "GET /next HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
            try {
                assertThat(streamStarted.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(nextStarted.await(150, TimeUnit.MILLISECONDS)).isFalse();
            } finally {
                releaseStream.countDown();
            }
            var in = new BufferedInputStream(socket.getInputStream());
            assertThat(readResponse(in)).isEqualTo(new Response(200, "first-done"));
            assertThat(readResponse(in)).isEqualTo(new Response(200, "second"));
            assertThat(virtual).isTrue();
        }
    }

    @Test
    void requestAfterConnectionCloseIsNeverDispatched() throws Exception {
        var laterStarted = new CountDownLatch(1);
        var router = new Router();
        router.get("/first", request -> GatewayResponse.text(200, "first"));
        router.post("/later", request -> {
            laterStarted.countDown();
            return GatewayResponse.text(200, "unexpected");
        });
        try (var server = new TestListener(router);
                var socket = server.connect()) {
            send(
                    socket,
                    "GET /first HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                            + "POST /later HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n");
            assertThat(readResponse(new BufferedInputStream(socket.getInputStream())))
                    .isEqualTo(new Response(200, "first"));
            assertThat(laterStarted.await(250, TimeUnit.MILLISECONDS)).isFalse();
        }
    }

    @Test
    void disconnectedPipelineDoesNotDispatchQueuedRequests() throws Exception {
        var firstStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var secondStarted = new CountDownLatch(1);
        var router = new Router();
        router.post("/first", request -> {
            firstStarted.countDown();
            releaseFirst.await(3, TimeUnit.SECONDS);
            return GatewayResponse.text(200, "first");
        });
        router.post("/second", request -> {
            secondStarted.countDown();
            return GatewayResponse.text(200, "second");
        });
        try (var server = new TestListener(router)) {
            try {
                try (var socket = server.connect()) {
                    send(
                            socket,
                            "POST /first HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n"
                                    + "POST /second HTTP/1.1\r\nHost: localhost\r\nContent-Length: 4\r\n\r\ndata");
                    assertThat(firstStarted.await(3, TimeUnit.SECONDS)).isTrue();
                }
                assertThat(server.disconnected.await(3, TimeUnit.SECONDS)).isTrue();
                releaseFirst.countDown();
                assertThat(secondStarted.await(250, TimeUnit.MILLISECONDS)).isFalse();
            } finally {
                releaseFirst.countDown();
            }
        }
    }

    @Test
    void blockingStreamAbortDoesNotRunOnTheIoThread() throws Exception {
        var streamStarted = new CountDownLatch(1);
        var abortStarted = new CountDownLatch(1);
        var releaseAbort = new CountDownLatch(1);
        var releaseStream = new CountDownLatch(1);
        var abortWasVirtual = new AtomicBoolean();
        var router = new Router();
        router.get(
                "/stream",
                request -> GatewayResponse.stream(
                        200,
                        Map.of("content-type", "text/plain"),
                        sink -> {
                            sink.write("open".getBytes(StandardCharsets.UTF_8));
                            streamStarted.countDown();
                            releaseStream.await(4, TimeUnit.SECONDS);
                        },
                        () -> {
                            abortWasVirtual.set(Thread.currentThread().isVirtual());
                            abortStarted.countDown();
                            try {
                                releaseAbort.await(4, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            } finally {
                                releaseStream.countDown();
                            }
                        }));
        router.get("/fast", request -> GatewayResponse.text(200, "ok"));
        try (var server = new TestListener(router)) {
            try {
                try (var first = server.connect()) {
                    send(first, "GET /stream HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    assertThat(streamStarted.await(3, TimeUnit.SECONDS)).isTrue();
                }
                assertThat(abortStarted.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(abortWasVirtual).isTrue();
                try (var second = server.connect()) {
                    second.setSoTimeout(1000);
                    send(second, "GET /fast HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
                    assertThat(readResponse(new BufferedInputStream(second.getInputStream())))
                            .isEqualTo(new Response(200, "ok"));
                }
            } finally {
                releaseAbort.countDown();
                releaseStream.countDown();
            }
        }
    }

    @Test
    void readBackpressureResumesForPipelinesLongerThanTheHighWatermark() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var count = new AtomicInteger();
        var router = new Router();
        router.get("/work", request -> {
            if (count.getAndIncrement() == 0) {
                entered.countDown();
                if (!release.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("request not released");
            }
            return GatewayResponse.text(200, "ok");
        });
        try (var server = new TestListener(router);
                var socket = server.connect()) {
            var requests = new StringBuilder();
            for (int i = 0; i < 100; i++) {
                requests.append("GET /work HTTP/1.1\r\nHost: localhost\r\n");
                if (i == 99) requests.append("Connection: close\r\n");
                requests.append("\r\n");
            }
            send(socket, requests.toString());
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            } finally {
                release.countDown();
            }
            var in = new BufferedInputStream(socket.getInputStream());
            for (int i = 0; i < 100; i++) assertThat(readResponse(in)).isEqualTo(new Response(200, "ok"));
            assertThat(count).hasValue(100);
        }
    }

    private static void send(Socket socket, String requests) throws Exception {
        socket.getOutputStream().write(requests.getBytes(StandardCharsets.US_ASCII));
    }

    private record Response(int status, String body) {}

    private static Response readResponse(BufferedInputStream in) throws Exception {
        String statusLine = line(in);
        assertThat(statusLine).startsWith("HTTP/1.1 ");
        int status = Integer.parseInt(statusLine.substring(9, 12));
        int length = -1;
        boolean chunked = false;
        String header;
        while (!(header = line(in)).isEmpty()) {
            String lower = header.toLowerCase(java.util.Locale.ROOT);
            if (lower.startsWith("content-length:"))
                length = Integer.parseInt(header.substring(15).trim());
            if (lower.equals("transfer-encoding: chunked")) chunked = true;
        }
        var body = new java.io.ByteArrayOutputStream();
        if (chunked) {
            int size;
            while ((size = Integer.parseInt(line(in), 16)) > 0) {
                body.write(in.readNBytes(size));
                assertThat(line(in)).isEmpty();
            }
            assertThat(line(in)).isEmpty();
        } else {
            assertThat(length).isGreaterThanOrEqualTo(0);
            body.write(in.readNBytes(length));
        }
        return new Response(status, body.toString(StandardCharsets.UTF_8));
    }

    private static String line(BufferedInputStream in) throws Exception {
        var result = new java.io.ByteArrayOutputStream();
        int current;
        while ((current = in.read()) != -1) {
            if (current == '\r') {
                assertThat(in.read()).isEqualTo('\n');
                return result.toString(StandardCharsets.US_ASCII);
            }
            result.write(current);
        }
        throw new java.io.EOFException("incomplete HTTP response");
    }

    private static final class TestListener implements AutoCloseable {
        private final NioEventLoopGroup boss = new NioEventLoopGroup(1);
        private final NioEventLoopGroup workers = new NioEventLoopGroup(1);
        private final BusinessExecutor business = new BusinessExecutor();
        private final CountDownLatch disconnected = new CountDownLatch(1);
        private final Channel listener;

        TestListener(Router router) throws Exception {
            var security = new HttpSecurityGuard(CleverConfig.fromSystem());
            listener = new ServerBootstrap()
                    .group(boss, workers)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            channel.pipeline().addLast(new HttpServerCodec());
                            channel.pipeline().addLast(new Http1PipelineGate());
                            channel.pipeline().addLast(new Http1RequestAggregator(65536));
                            channel.pipeline().addLast(new HttpRequestDispatcher(business, security, router, "http"));
                            channel.pipeline().addLast(new io.netty.channel.ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelInactive(io.netty.channel.ChannelHandlerContext ctx)
                                        throws Exception {
                                    disconnected.countDown();
                                    super.channelInactive(ctx);
                                }
                            });
                        }
                    })
                    .bind(new InetSocketAddress("127.0.0.1", 0))
                    .sync()
                    .channel();
        }

        Socket connect() throws Exception {
            var socket = new Socket();
            socket.connect(listener.localAddress());
            socket.setSoTimeout(5000);
            return socket;
        }

        @Override
        public void close() {
            listener.close().syncUninterruptibly();
            business.close();
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
