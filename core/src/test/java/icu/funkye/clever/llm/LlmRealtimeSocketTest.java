package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.WebSocketEndpoint;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolHandler;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmRealtimeSocketTest {
    static final UpstreamTargetPolicy POLICY = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
    static final String SECRET = "fixture-provider-key";
    private static final Map<String, String> HEADERS = Map.of("Authorization", "Bearer " + SECRET);
    static final String CREATED = "{\"type\":\"session.created\",\"session\":{\"model\":\"supplier\"}}";

    private static RequestAbortSignal abortSignal(CompletableFuture<Void> aborted) {
        return new RequestAbortSignal() {
            @Override
            public boolean isAborted() {
                return aborted.isDone();
            }

            @Override
            public CompletionStage<Void> whenAborted() {
                return aborted;
            }
        };
    }

    @Test
    void negotiatesActualFramesAndAppliesBackpressureBeforeAndAfterTheDownstreamUpgrade() throws Exception {
        try (var upstream = new Supplier()) {
            var eventLoops = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
            var blocker = new CompletableFuture<Void>();
            var received = new LinkedBlockingQueue<String>();
            var close = new CompletableFuture<Integer>();
            var socket = new LlmRealtimeSocket(new LlmRealtimeSocket.Listener() {
                @Override
                public CompletionStage<Void> textFromUpstream(String message) {
                    received.add(message);
                    return CREATED.equals(message) ? blocker : CompletableFuture.completedFuture(null);
                }

                @Override
                public void closed(int status) {
                    close.complete(status);
                }
            });
            try {
                var target = LlmRealtimeWire.target(upstream.base(), "supplier", POLICY);
                socket.connect(eventLoops, null, target, HEADERS, 3_000, RequestAbortSignal.NONE);
                var handshake = take(upstream.opened);
                assertThat(handshake.requestUri()).isEqualTo("/v1/realtime?model=supplier");
                assertThat(handshake.requestHeaders().getAll("Authorization")).containsExactly("Bearer " + SECRET);
                assertThat(handshake.requestHeaders().getAll("Origin")).isEmpty();
                assertThat(socket.isOpen()).isTrue();
                assertThat(received.poll(100, TimeUnit.MILLISECONDS)).isNull();
                socket.start();
                assertThat(take(received)).isEqualTo(CREATED);
                socket.text("text and audio AQD/fw== 好").toCompletableFuture().get(3, TimeUnit.SECONDS);
                assertThat(take(upstream.inbound)).isEqualTo("text and audio AQD/fw== 好");
                upstream.send(new TextWebSocketFrame("supplier text"));
                upstream.send(new CloseWebSocketFrame(1000, ""));
                assertThat(received.poll(100, TimeUnit.MILLISECONDS)).isNull();
                assertThat(close).isNotDone();
                blocker.complete(null);
                assertThat(take(received)).isEqualTo("supplier text");
                assertThat(close.get(3, TimeUnit.SECONDS)).isEqualTo(1000);
                socket.close(1000);
                take(upstream.disconnected);
                assertThatThrownBy(() ->
                                socket.text("closed").toCompletableFuture().get(3, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(IOException.class);
            } finally {
                socket.close(1001);
                eventLoops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
            }
        }
    }

    @Test
    void abortClosesAnUpgradedSupplierSocketWithoutSendingApplicationData() throws Exception {
        try (var upstream = new Supplier()) {
            var eventLoops = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
            var aborted = new CompletableFuture<Void>();
            var closed = new LinkedBlockingQueue<Integer>();
            var socket = new LlmRealtimeSocket(new LlmRealtimeSocket.Listener() {
                @Override
                public CompletionStage<Void> textFromUpstream(String message) {
                    throw new AssertionError("downstream never upgraded");
                }

                @Override
                public void closed(int status) {
                    closed.add(status);
                }
            });
            var abort = abortSignal(aborted);
            try {
                socket.connect(
                        eventLoops,
                        null,
                        LlmRealtimeWire.target(upstream.base(), "supplier", POLICY),
                        HEADERS,
                        3_000,
                        abort);
                take(upstream.opened);
                aborted.complete(null);
                take(upstream.disconnected);
                assertThat(take(closed)).isEqualTo(1011);
                assertThat(upstream.inbound).isEmpty();
                assertThatThrownBy(() -> socket.connect(
                                eventLoops,
                                null,
                                LlmRealtimeWire.target(upstream.base(), "supplier", POLICY),
                                HEADERS,
                                3_000,
                                abort))
                        .isInstanceOf(IOException.class);
            } finally {
                socket.close(1001);
                eventLoops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
            }
            assertThat(closed)
                    .as("no second notification after abort and shutdown")
                    .isEmpty();
        }
    }

    @Test
    void rejectedUpgradeDoesNotExposeTheSupplierResponseOrAcceptBinaryWrites() throws Exception {
        var rejected = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var attempts = new LinkedBlockingQueue<String>();
        rejected.createContext("/v1/realtime", exchange -> {
            try (exchange) {
                attempts.add(exchange.getRequestMethod());
                exchange.getResponseHeaders().set("X-Provider-Detail", SECRET);
                exchange.sendResponseHeaders(403, -1);
            }
        });
        var eventLoops = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        var events = new LinkedBlockingQueue<String>();
        var socket = new LlmRealtimeSocket(new LlmRealtimeSocket.Listener() {
            @Override
            public CompletionStage<Void> textFromUpstream(String message) {
                events.add(message);
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public void closed(int status) {
                events.add(Integer.toString(status));
            }
        });
        try {
            rejected.start();
            var base = URI.create("http://127.0.0.1:" + rejected.getAddress().getPort() + "/v1");
            var target = LlmRealtimeWire.target(base, "supplier", POLICY);
            assertThatThrownBy(() -> socket.connect(eventLoops, null, target, HEADERS, 3_000, RequestAbortSignal.NONE))
                    .isInstanceOf(IOException.class)
                    .hasMessage("Realtime upstream upgrade failed")
                    .hasNoCause();
            assertThatThrownBy(() ->
                            socket.binary(new byte[] {1}).toCompletableFuture().get(3, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IOException.class);
        } finally {
            socket.close(1001);
            rejected.stop(0);
            eventLoops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
        assertThat(attempts).containsExactly("GET");
        assertThat(events).isEmpty();
    }

    @Test
    void rejectsStalledAndOversizedSupplierTraffic() throws Exception {
        var eventLoops = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        var received = new LinkedBlockingQueue<String>();
        var closed = new LinkedBlockingQueue<Integer>();
        var listener = new LlmRealtimeSocket.Listener() {
            @Override
            public CompletionStage<Void> textFromUpstream(String message) {
                received.add(message);
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public void closed(int status) {
                closed.add(status);
            }
        };
        try (var stalled = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                var upstream = new Supplier()) {
            var base = URI.create("http://127.0.0.1:" + stalled.getLocalPort() + "/v1");
            var timeout = new LlmRealtimeSocket(listener);
            assertThatThrownBy(() -> timeout.connect(
                            eventLoops,
                            null,
                            LlmRealtimeWire.target(base, "supplier", POLICY),
                            HEADERS,
                            150,
                            RequestAbortSignal.NONE))
                    .isInstanceOf(HttpTimeoutException.class);
            var socket = new LlmRealtimeSocket(listener);
            socket.connect(
                    eventLoops,
                    null,
                    LlmRealtimeWire.target(upstream.base(), "supplier", POLICY),
                    HEADERS,
                    3_000,
                    RequestAbortSignal.NONE);
            take(upstream.opened);
            socket.start();
            assertThat(take(received)).isEqualTo(CREATED);
            // The gateway can close as soon as it reads the declared size, while the write is still pending.
            upstream.peer.writeAndFlush(new TextWebSocketFrame("x".repeat(WebSocketEndpoint.MAX_MESSAGE_BYTES + 1)));
            assertThat(take(closed)).isEqualTo(1009);
            assertThat(received).isEmpty();
        } finally {
            eventLoops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    private static final class ClientLoops extends MultiThreadIoEventLoopGroup {
        private volatile Channel client;

        ClientLoops() {
            super(1, NioIoHandler.newFactory());
        }

        @Override
        public ChannelFuture register(Channel channel) {
            client = channel;
            return super.register(channel);
        }

        void drain() throws Exception {
            client.eventLoop().submit(() -> {}).get(3, TimeUnit.SECONDS);
        }
    }

    private static final class PendingDelivery implements LlmRealtimeSocket.Listener {
        final CompletableFuture<Void> delivery = new CompletableFuture<>();
        final BlockingQueue<String> texts = new LinkedBlockingQueue<>();
        final BlockingQueue<Integer> statuses = new LinkedBlockingQueue<>();

        @Override
        public CompletionStage<Void> textFromUpstream(String message) {
            texts.add(message);
            return delivery;
        }

        @Override
        public void closed(int status) {
            statuses.add(status);
        }
    }

    @Test
    void deadlineIncludesTimeQueuedBehindABusyEventLoop() throws Exception {
        var loops = new ClientLoops();
        var listener = new PendingDelivery();
        var socket = new LlmRealtimeSocket(listener);
        var busy = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        var upstream = new Supplier();
        try (upstream) {
            var target = LlmRealtimeWire.target(upstream.base(), "supplier", POLICY);
            // Registration and the transport's own timers cannot run until the event loop is available.
            var task = loops.next().submit(() -> {
                busy.complete(null);
                resume.orTimeout(10, TimeUnit.SECONDS).join();
            });
            busy.get(3, TimeUnit.SECONDS);
            assertThatThrownBy(() -> socket.connect(loops, null, target, HEADERS, 150, RequestAbortSignal.NONE))
                    .isInstanceOf(HttpTimeoutException.class)
                    .hasMessage("Realtime upstream upgrade timed out")
                    .hasNoCause();
            assertThat(resume).isNotDone();
            resume.complete(null);
            task.get(3, TimeUnit.SECONDS);
            loops.client.closeFuture().get(3, TimeUnit.SECONDS);
            loops.drain();
            assertThat(socket.isOpen()).isFalse();
        } finally {
            resume.complete(null);
            socket.close(1001);
            loops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
        // Both event loops must finish before checking for a late upgrade or application frame.
        assertThat(upstream.opened).isEmpty();
        assertThat(upstream.inbound).isEmpty();
        assertThat(upstream.binary).isEmpty();
        assertThat(listener.texts).isEmpty();
        assertThat(listener.statuses).isEmpty();
    }

    private enum UpgradeEnd {
        INTERRUPT,
        CANCEL,
        PEER_EOF,
        HANDSHAKE_TIMEOUT
    }

    @Test
    void interruptDuringUpgradeClosesTheTransportBeforeAnyApplicationFrame() throws Exception {
        assertUnfinishedUpgrade(UpgradeEnd.INTERRUPT);
    }

    @ParameterizedTest
    @CsvSource({"CANCEL", "PEER_EOF", "HANDSHAKE_TIMEOUT"})
    void releasesAnUnfinishedUpgradeWithoutApplicationCallbacks(UpgradeEnd end) throws Exception {
        assertUnfinishedUpgrade(end);
    }

    private static void assertUnfinishedUpgrade(UpgradeEnd end) throws Exception {
        var loops = new ClientLoops();
        var listener = new PendingDelivery();
        var socket = new LlmRealtimeSocket(listener);
        var aborted = new CompletableFuture<Void>();
        try (var stalled = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            stalled.setSoTimeout(5_000);
            var base = URI.create("http://127.0.0.1:" + stalled.getLocalPort() + "/v1");
            var target = LlmRealtimeWire.target(base, "supplier", POLICY);
            var outcome = new CompletableFuture<Void>();
            var connecting = Thread.startVirtualThread(() -> {
                try {
                    socket.connect(loops, null, target, HEADERS, 15_000, abortSignal(aborted));
                    outcome.complete(null);
                } catch (Exception failure) {
                    outcome.completeExceptionally(failure);
                }
            });
            try (var peer = stalled.accept()) {
                peer.setSoTimeout(5_000);
                var input =
                        new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.ISO_8859_1));
                assertThat(input.readLine()).startsWith("GET /v1/realtime?");
                // The supplier receives the complete upgrade request, but never replies with a 101.
                String header;
                do {
                    header = input.readLine();
                    assertThat(header).isNotNull();
                } while (!header.isEmpty());
                assertThat(loops.client.isActive()).isTrue();
                switch (end) {
                    case INTERRUPT -> connecting.interrupt();
                    case CANCEL -> aborted.complete(null);
                    case PEER_EOF -> peer.shutdownOutput();
                    // Deliver Netty's protocol event before the caller's separate wait budget expires.
                    case HANDSHAKE_TIMEOUT ->
                        loops.client
                                .pipeline()
                                .fireUserEventTriggered(
                                        WebSocketClientProtocolHandler.ClientHandshakeStateEvent.HANDSHAKE_TIMEOUT);
                }
                var failure = assertThatThrownBy(() -> outcome.get(3, TimeUnit.SECONDS))
                        .cause();
                switch (end) {
                    case INTERRUPT -> failure.isInstanceOf(InterruptedException.class);
                    case HANDSHAKE_TIMEOUT ->
                        failure.isInstanceOf(HttpTimeoutException.class)
                                .hasMessage("Realtime upstream upgrade timed out")
                                .hasNoCause();
                    case CANCEL, PEER_EOF ->
                        failure.isExactlyInstanceOf(IOException.class)
                                .hasMessage("Realtime upstream upgrade failed")
                                .hasNoCause();
                }
                assertThat(input.read()).isEqualTo(-1);
                loops.client.closeFuture().get(3, TimeUnit.SECONDS);
                assertThat(socket.isOpen()).isFalse();
                assertThatThrownBy(() -> socket.binary(new byte[] {1})
                                .toCompletableFuture()
                                .get(3, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(IOException.class);
            } finally {
                connecting.interrupt();
                assertThat(connecting.join(Duration.ofSeconds(3))).isTrue();
            }
        } finally {
            socket.close(1001);
            loops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
        assertThat(listener.texts).isEmpty();
        assertThat(listener.statuses).isEmpty();
    }

    @Test
    void failedWriteAfterUpgrade() throws Exception {
        var loops = new ClientLoops();
        var listener = new PendingDelivery();
        var socket = new LlmRealtimeSocket(listener);
        var failures = new java.util.concurrent.atomic.AtomicInteger();
        try (var upstream = new Supplier("/v1/realtime", false)) {
            socket.connect(
                    loops,
                    null,
                    LlmRealtimeWire.target(upstream.base(), "supplier", POLICY),
                    HEADERS,
                    3_000,
                    RequestAbortSignal.NONE);
            take(upstream.opened);
            // Fail the first text frame on the client event loop after releasing it, so the bytes never leave.
            // The private fixture exception must not reach the caller.
            loops.client
                    .eventLoop()
                    .submit(() -> loops.client.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
                            if (message instanceof TextWebSocketFrame frame) {
                                failures.incrementAndGet();
                                ReferenceCountUtil.release(frame);
                                promise.setFailure(new IllegalStateException("private fixture failure"));
                                return;
                            }
                            ctx.write(message, promise);
                        }
                    }))
                    .get(3, TimeUnit.SECONDS);
            assertThatThrownBy(() -> socket.text("{\"type\":\"response.create\"}")
                            .toCompletableFuture()
                            .get(3, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IOException.class)
                    .cause()
                    .hasMessage("Realtime upstream write failed")
                    .hasNoCause();
            assertThat(upstream.inbound).isEmpty();
            assertThat(failures).hasValue(1);
        } finally {
            socket.close(1001);
            loops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    void disconnectBeforeStartDoesNotNotifyAgainWhenDeliveryStarts() throws Exception {
        var loops = new ClientLoops();
        var listener = new PendingDelivery();
        var socket = new LlmRealtimeSocket(listener);
        try (var upstream = new Supplier("/v1/realtime", false)) {
            var target = LlmRealtimeWire.target(upstream.base(), "supplier", POLICY);
            socket.connect(loops, null, target, HEADERS, 3_000, RequestAbortSignal.NONE);
            take(upstream.opened);
            loops.client.close().get(3, TimeUnit.SECONDS);
            assertThat(take(listener.statuses)).isEqualTo(1011);
            socket.start();
            loops.drain();
            take(upstream.disconnected);
            assertThat(listener.statuses).isEmpty();
            assertThat(listener.texts).isEmpty();
        } finally {
            socket.close(1001);
            loops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    @ParameterizedTest
    @CsvSource({"drain,1000", "bytes,1009", "count,1009", "failed,1011"})
    void sharesOneBoundedQueueAcrossAuthorizedBinaryAndText(String mode, int expected) throws Exception {
        var loops = new ClientLoops();
        var listener = new PendingDelivery();
        var binaries = new LinkedBlockingQueue<byte[]>();
        var socket = new LlmRealtimeSocket(listener, bytes -> {
            binaries.add(bytes);
            return mode.equals("failed")
                    ? CompletableFuture.failedFuture(new IOException("write failed"))
                    : CompletableFuture.completedFuture(null);
        });
        try (var upstream = new Supplier()) {
            socket.connect(
                    loops,
                    null,
                    LlmRealtimeWire.target(upstream.base(), "supplier", POLICY),
                    HEADERS,
                    3000,
                    RequestAbortSignal.NONE);
            take(upstream.opened);
            socket.start();
            assertThat(take(listener.texts)).isEqualTo(CREATED);
            loops.client.config().setAutoRead(true);
            if (mode.equals("bytes")) {
                int remaining = WebSocketEndpoint.MAX_MESSAGE_BYTES - CREATED.getBytes(StandardCharsets.UTF_8).length;
                upstream.send(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(new byte[remaining])));
            } else {
                for (int i = 0; i < 4; i++) {
                    upstream.send(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(new byte[] {(byte) i})));
                    upstream.send(new TextWebSocketFrame("next-" + i));
                }
            }
            upstream.send(new PingWebSocketFrame(Unpooled.wrappedBuffer(new byte[] {47})));
            assertThat(take(upstream.pongs)).containsExactly((byte) 47);
            assertThat(binaries).isEmpty();
            assertThat(listener.texts).isEmpty();
            assertThat(listener.statuses).isEmpty();
            if (expected == 1009) {
                upstream.send(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(new byte[] {(byte) 42})));
                assertThat(take(listener.statuses)).isEqualTo(1009);
                listener.delivery.complete(null);
            } else {
                upstream.send(new CloseWebSocketFrame(1000, ""));
                listener.delivery.complete(null);
                assertThat(take(listener.statuses)).isEqualTo(expected);
                for (int i = 0; i < (expected == 1000 ? 4 : 1); i++)
                    assertThat(take(binaries)).containsExactly((byte) i);
                if (expected == 1000)
                    assertThat(listener.texts).containsExactly("next-0", "next-1", "next-2", "next-3");
                else assertThat(listener.texts).isEmpty();
            }
            loops.drain();
            socket.close(expected);
            take(upstream.disconnected);
            assertThat(binaries).isEmpty();
            assertThat(listener.statuses).isEmpty();
        } finally {
            listener.delivery.cancel(false);
            socket.close(1001);
            loops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    private enum NextFrame {
        BINARY,
        TEXT_AT_LIMIT,
        NONE
    }

    @ParameterizedTest
    @CsvSource({"NONE,1000", "BINARY,1003", "TEXT,1009"})
    void boundsTheQueueBehindOneUnfinishedDelivery(String next, int expected) throws Exception {
        var loops = new ClientLoops();
        var listener = new PendingDelivery();
        var socket = new LlmRealtimeSocket(listener);
        try (var upstream = new Supplier()) {
            socket.connect(
                    loops,
                    null,
                    LlmRealtimeWire.target(upstream.base(), "supplier", POLICY),
                    HEADERS,
                    3_000,
                    RequestAbortSignal.NONE);
            take(upstream.opened);
            socket.start();
            assertThat(take(listener.texts)).isEqualTo(CREATED);

            // Exercise frames decoded while the first delivery is held, independent of TCP segmentation.
            loops.client.config().setAutoRead(true);
            for (int i = 0; i < 8; i++) upstream.send(new TextWebSocketFrame("queued-" + i));
            upstream.send(new PingWebSocketFrame(Unpooled.wrappedBuffer(new byte[] {42})));
            assertThat(take(upstream.pongs)).containsExactly((byte) 42);
            assertThat(listener.statuses).isEmpty();
            assertThat(listener.texts).isEmpty();
            if (next.equals("NONE")) {
                upstream.send(new CloseWebSocketFrame(1000, ""));
                listener.delivery.complete(null);
                for (int i = 0; i < 8; i++) assertThat(take(listener.texts)).isEqualTo("queued-" + i);
                assertThat(take(listener.statuses)).isEqualTo(expected);
            } else {
                upstream.send(next.equals("BINARY") ? new BinaryWebSocketFrame() : new TextWebSocketFrame("overflow"));
                assertThat(take(listener.statuses)).isEqualTo(expected);
                listener.delivery.complete(null);
            }
            loops.drain();
            socket.close(expected);
            take(upstream.disconnected);
            assertThat(listener.texts).isEmpty();
            assertThat(listener.statuses).isEmpty();
        } finally {
            listener.delivery.cancel(false);
            socket.close(1001);
            loops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    @ParameterizedTest(name = "next frame={0}, text delivery fails={1}, close {2}")
    @CsvSource({"BINARY,true,1003", "BINARY,false,1003", "TEXT_AT_LIMIT,true,1009", "NONE,true,1011"})
    void pendingTextCompletionReportsOnlyTheFirstTerminalStatus(NextFrame next, boolean failDelivery, int expected)
            throws Exception {
        var loops = new ClientLoops();
        var listener = new PendingDelivery();
        var socket = new LlmRealtimeSocket(listener);
        try (var upstream = new Supplier()) {
            var target = LlmRealtimeWire.target(upstream.base(), "supplier", POLICY);
            socket.connect(loops, null, target, HEADERS, 3_000, RequestAbortSignal.NONE);
            take(upstream.opened);
            socket.start();
            assertThat(take(listener.texts)).isEqualTo(CREATED);
            if (next != NextFrame.NONE) {
                // A single read can decode more than one frame. Explicitly read the next frame
                // while delivery is pending so the test does not depend on TCP packet boundaries.
                if (next == NextFrame.BINARY) {
                    upstream.send(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(new byte[] {1})));
                } else {
                    // The pending first message still counts against the aggregate byte limit.
                    upstream.peer.writeAndFlush(
                            new TextWebSocketFrame("x".repeat(WebSocketEndpoint.MAX_MESSAGE_BYTES)));
                }
                loops.client.read();
                assertThat(take(listener.statuses)).isEqualTo(expected);
            }
            if (failDelivery) listener.delivery.completeExceptionally(new IOException("downstream write failed"));
            else listener.delivery.complete(null);
            if (next == NextFrame.NONE) assertThat(take(listener.statuses)).isEqualTo(expected);
            // Wait behind the completion callback on the same event loop.
            loops.drain();
            socket.close(expected);
            take(upstream.disconnected);
            assertThat(listener.statuses).isEmpty();
            assertThat(listener.texts).isEmpty();
        } finally {
            listener.delivery.cancel(false);
            socket.close(1001);
            loops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    @ParameterizedTest
    @CsvSource({"0,1003", "1,1009"})
    void closesFragmentedSupplierBinaryAtAndAboveTheMessageLimit(int excess, int expected) throws Exception {
        var eventLoops = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        var received = new LinkedBlockingQueue<String>();
        var closed = new LinkedBlockingQueue<Integer>();
        var listener = new LlmRealtimeSocket.Listener() {
            @Override
            public CompletionStage<Void> textFromUpstream(String message) {
                received.add(message);
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public void closed(int status) {
                closed.add(status);
            }
        };
        try (var upstream = new Supplier()) {
            var socket = new LlmRealtimeSocket(listener);
            socket.connect(
                    eventLoops,
                    null,
                    LlmRealtimeWire.target(upstream.base(), "supplier", POLICY),
                    HEADERS,
                    3_000,
                    RequestAbortSignal.NONE);
            take(upstream.opened);
            socket.start();
            assertThat(take(received)).isEqualTo(CREATED);
            int half = WebSocketEndpoint.MAX_MESSAGE_BYTES / 2;
            upstream.send(new BinaryWebSocketFrame(false, 0, Unpooled.wrappedBuffer(new byte[half])));
            upstream.peer.writeAndFlush(
                    new ContinuationWebSocketFrame(true, 0, Unpooled.wrappedBuffer(new byte[half + excess])));
            int status = take(closed);
            assertThat(status).isEqualTo(expected);
            socket.close(status);
            take(upstream.disconnected);
            assertThat(received).isEmpty();
            assertThat(closed).isEmpty();
        } finally {
            eventLoops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    static <T> T take(BlockingQueue<T> queue) throws InterruptedException {
        T event = queue.poll(3, TimeUnit.SECONDS);
        assertThat(event).isNotNull();
        return event;
    }

    static final class Supplier implements AutoCloseable {
        private final MultiThreadIoEventLoopGroup loops = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        private final Channel listener;
        private volatile Channel peer;
        final BlockingQueue<WebSocketServerProtocolHandler.HandshakeComplete> opened = new LinkedBlockingQueue<>();
        final BlockingQueue<String> inbound = new LinkedBlockingQueue<>();
        final BlockingQueue<String> order = new LinkedBlockingQueue<>();
        final BlockingQueue<byte[]> binary = new LinkedBlockingQueue<>();
        private final BlockingQueue<byte[]> pongs = new LinkedBlockingQueue<>();
        final BlockingQueue<Boolean> disconnected = new LinkedBlockingQueue<>();

        Supplier() throws InterruptedException {
            this("/v1/realtime");
        }

        Supplier(String path) throws InterruptedException {
            this(path, true);
        }

        Supplier(String path, boolean sendInitialEvent) throws InterruptedException {
            listener = new ServerBootstrap()
                    .group(loops)
                    .channelFactory(NioServerSocketChannel::new)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel socket) {
                            var config = WebSocketServerProtocolConfig.newBuilder()
                                    .websocketPath(path)
                                    .checkStartsWith(true)
                                    .dropPongFrames(false)
                                    .maxFramePayloadLength(WebSocketEndpoint.MAX_MESSAGE_BYTES)
                                    .build();
                            socket.pipeline()
                                    .addLast(
                                            new HttpServerCodec(),
                                            new HttpObjectAggregator(4096),
                                            new WebSocketServerProtocolHandler(config),
                                            new SimpleChannelInboundHandler<WebSocketFrame>() {
                                                @Override
                                                public void userEventTriggered(
                                                        ChannelHandlerContext ctx, Object event) {
                                                    if (event
                                                            instanceof
                                                            WebSocketServerProtocolHandler.HandshakeComplete accepted) {
                                                        peer = ctx.channel();
                                                        opened.add(accepted);
                                                        if (sendInitialEvent)
                                                            ctx.writeAndFlush(new TextWebSocketFrame(CREATED));
                                                    }
                                                    ctx.fireUserEventTriggered(event);
                                                }

                                                @Override
                                                protected void channelRead0(
                                                        ChannelHandlerContext ctx, WebSocketFrame frame) {
                                                    if (frame instanceof TextWebSocketFrame text) {
                                                        order.add("text");
                                                        inbound.add(text.text());
                                                    } else if (frame instanceof PongWebSocketFrame pong)
                                                        pongs.add(io.netty.buffer.ByteBufUtil.getBytes(pong.content()));
                                                    else if (frame instanceof BinaryWebSocketFrame audio) {
                                                        byte[] bytes = new byte
                                                                [audio.content().readableBytes()];
                                                        audio.content().readBytes(bytes);
                                                        order.add("binary");
                                                        binary.add(bytes);
                                                    }
                                                }

                                                @Override
                                                public void channelInactive(ChannelHandlerContext ctx) {
                                                    disconnected.add(true);
                                                    ctx.fireChannelInactive();
                                                }
                                            });
                        }
                    })
                    .bind("127.0.0.1", 0)
                    .sync()
                    .channel();
        }

        URI base() {
            var address = (java.net.InetSocketAddress) listener.localAddress();
            return URI.create("http://127.0.0.1:" + address.getPort() + "/v1");
        }

        void send(WebSocketFrame frame) throws InterruptedException {
            peer.writeAndFlush(frame).sync();
        }

        void sendPartialBinaryAndAwaitPong() throws InterruptedException {
            send(new BinaryWebSocketFrame(false, 0, Unpooled.wrappedBuffer(new byte[] {0, (byte) 0xff})));
            // The gateway must read the fragment before it can answer the following ping.
            send(new PingWebSocketFrame(Unpooled.wrappedBuffer(new byte[] {17})));
            assertThat(take(pongs)).containsExactly((byte) 17);
        }

        @Override
        public void close() throws InterruptedException {
            var socket = peer;
            if (socket != null) socket.close().sync();
            listener.close().sync();
            loops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }
}
