package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.routing.WebSocketEndpoint;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

public class Http1WebSocketUpgradeTest {
    private static final String REALTIME = "/v1/realtime?model=voice";
    private static final String KEY = "dGhlIHNhbXBsZSBub25jZQ==";
    private static final String CERT_DIR = "/icu/funkye/clever/localcatalog/tls/";

    private enum TcpMode {
        HTTP,
        H2C,
        TLS
    }

    @Test
    void realtimeDenialReportsUnknownOutcomeOnlyWhenPolicyChangesDuringAdmission() throws Exception {
        var generation = new AtomicReference<>(new Object());
        var calls = new AtomicInteger();
        var router = new Router();
        router.configureLlmHttpSnapshot((request, rejected) -> new Router.McpHttpSelection(
                new Router.McpHttpSnapshot(generation.get(), generation::get), Router.McpMessageKind.LLM));
        WebSocketEndpoint endpoint = (request, peer) -> {
            calls.incrementAndGet();
            if ("Bearer changing".equals(request.header("authorization"))) generation.set(new Object());
            return WebSocketEndpoint.OpenResult.reject(
                    GatewayResponse.problem(401, "authentication_required", "Unauthorized", "Caller required"));
        };
        try (var server = new TcpFixture(TcpMode.HTTP, endpoint, router)) {
            assertThat(server.status("Authorization: Bearer stable\r\n", KEY, "13", ""))
                    .isEqualTo(401);
            assertThat(calls).hasValue(1);
            try (Socket socket = server.connectRaw()) {
                socket.getOutputStream().write(server.rawRequest("Authorization: Bearer changing\r\n", KEY, "13", ""));
                String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                assertThat(response)
                        .startsWith("HTTP/1.1 409 ")
                        .containsIgnoringCase("\r\nx-should-retry: false\r\n")
                        .containsIgnoringCase("\r\ncache-control: no-store\r\n")
                        .doesNotContain("Bearer changing", "Caller required")
                        .endsWith(
                                "\r\n\r\n{\"error\":{\"code\":\"policy_changed\",\"outcome\":\"unknown\",\"retryable\":false}}");
            }
            assertThat(calls).hasValue(2);
        }
    }

    @ParameterizedTest
    @EnumSource(TcpMode.class)
    void opensOnlyAfterAdmissionAndRelaysTextBinaryAndClose(TcpMode mode) throws Exception {
        var admit = new CountDownLatch(1);
        var opened = new CountDownLatch(1);
        var terminated = new CompletableFuture<Integer>();
        var scopes = new CompletableFuture<RequestAbortSignal>();
        WebSocketEndpoint endpoint = (request, peer) -> {
            assertThat(request.path()).isEqualTo("/v1/realtime");
            assertThat(request.query()).isEqualTo("model=voice");
            assertThat(request.header("authorization")).isEqualTo("Bearer caller");
            scopes.complete(request.requestAborted());
            opened.countDown();
            if (!admit.await(4, TimeUnit.SECONDS)) throw new IOException("admission fixture timed out");
            return WebSocketEndpoint.OpenResult.accept(echo(peer, terminated));
        };

        try (var server = new TcpFixture(mode, endpoint);
                var client = server.client()) {
            var events = new ClientEvents();
            var upgrading = client.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer caller")
                    .header("Origin", server.origin())
                    .buildAsync(server.websocketUri(), events);
            try {
                assertThat(opened.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(upgrading).isNotDone();
            } finally {
                admit.countDown();
            }
            var socket = upgrading.get(3, TimeUnit.SECONDS);
            get(socket.sendText("hé", false));
            get(socket.sendText("llo", true));
            assertThat(get(events.text)).isEqualTo("héllo");
            get(socket.sendBinary(ByteBuffer.wrap(new byte[] {1, 2, 3}), true));
            assertThat(get(events.binary)).containsExactly(1, 2, 3);
            get(socket.sendPing(ByteBuffer.wrap(new byte[] {9})));
            assertThat(get(events.pong)).containsExactly(9);
            assertThat(get(scopes).isAborted()).isFalse();
            get(socket.sendClose(1000, "done"));
            assertThat(get(events.closed)).isEqualTo(1000);
            assertThat(get(terminated)).isEqualTo(1000);
            get(get(scopes).whenAborted());
            // Ordinary HTTP/1.1 on other sockets still reaches the normal router.
            var request = HttpRequest.newBuilder(URI.create(server.origin() + "/normal"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString())
                            .body())
                    .isEqualTo("ok");
        }
    }

    @Test
    void browserOffersAuthenticateWithoutEchoingOrPassingTheCredentialHeader() throws Exception {
        var terminated = new CompletableFuture<Integer>();
        try (var server = new TcpFixture(TcpMode.TLS, (request, peer) -> {
                    assertThat(request.headerValues("authorization")).containsExactly("Bearer browser.token");
                    assertThat(request.headerValues("sec-websocket-protocol")).isEmpty();
                    assertThat(request.headerValues("x-api-key")).isEmpty();
                    assertThat(request.headerValues("openai-beta")).containsExactly("realtime=v1");
                    return WebSocketEndpoint.OpenResult.accept(echo(peer, terminated));
                });
                var client = server.client()) {
            var socket = get(client.newWebSocketBuilder()
                    .header("Origin", server.origin())
                    .subprotocols("realtime", "openai-insecure-api-key.browser.token", "openai-beta.realtime-v1")
                    .buildAsync(server.websocketUri(), new ClientEvents()));
            assertThat(socket.getSubprotocol()).isEqualTo("realtime");
            get(socket.sendClose(1000, ""));
            assertThat(get(terminated)).isEqualTo(1000);
        }
    }

    @Test
    void acceptsSeparateProtocolFieldsAndCanonicalizesTheServerApiKeyAndBetaHeader() throws Exception {
        var options = new LinkedBlockingQueue<String>();
        try (var server = new TcpFixture(TcpMode.HTTP, (request, peer) -> {
            options.add(request.header("authorization") + "/" + request.header("openai-beta"));
            assertThat(request.headerValues("sec-websocket-protocol")).isEmpty();
            assertThat(request.headerValues("x-api-key")).isEmpty();
            return WebSocketEndpoint.OpenResult.reject(
                    GatewayResponse.problem(401, "authentication_required", "Unauthorized", "Caller required"));
        })) {
            assertThat(server.status(
                            "Sec-WebSocket-Protocol: realtime\r\n"
                                    + "sec-websocket-protocol: openai-insecure-api-key.browser.token\r\n"
                                    + "OpenAI-Beta: assistants=v2\r\nOpenAI-Beta: realtime=v1\r\n",
                            KEY,
                            "13",
                            ""))
                    .isEqualTo(401);
            assertThat(options.poll()).isEqualTo("Bearer browser.token/realtime=v1");
            assertThat(server.status("X-API-Key: server.token\r\nOpenAI-Beta: realtime=v10\r\n", KEY, "13", ""))
                    .isEqualTo(401);
            assertThat(options.poll()).isEqualTo("Bearer server.token/null");
        }
    }

    @Test
    void routesFunAsrWebSocketWithoutTheRealtimeModelQuery() throws Exception {
        var terminated = new CompletableFuture<Integer>();
        try (var server = new TcpFixture(TcpMode.HTTP, (request, peer) -> {
                    assertThat(request.path()).isEqualTo("/api-ws/v1/inference");
                    assertThat(request.query()).isNullOrEmpty();
                    return WebSocketEndpoint.OpenResult.accept(echo(peer, terminated));
                });
                var client = server.client()) {
            var events = new ClientEvents();
            var socket = get(client.newWebSocketBuilder()
                    .buildAsync(URI.create(server.origin().replace("http:", "ws:") + "/api-ws/v1/inference"), events));
            get(socket.sendBinary(ByteBuffer.wrap(new byte[] {1, 2}), true));
            assertThat(get(events.binary)).containsExactly(1, 2);
            get(socket.sendClose(1000, ""));
            assertThat(get(terminated)).isEqualTo(1000);
        }
    }

    @Test
    void malformedUpgradeAndUnauthorizedOriginNeverReachTheEndpoint() throws Exception {
        var admissions = new AtomicInteger();
        try (var server = new TcpFixture(TcpMode.HTTP, (request, peer) -> {
            admissions.incrementAndGet();
            return WebSocketEndpoint.OpenResult.reject(
                    GatewayResponse.problem(401, "authentication_required", "Unauthorized", "Caller required"));
        })) {
            assertThat(server.status("Origin: https://invalid.example\r\n", KEY, "13", ""))
                    .isEqualTo(403);
            assertThat(server.status("Origin: \r\n", KEY, "13", "")).isEqualTo(400);
            assertThat(server.status("hOsT: duplicate.example\r\n", KEY, "13", ""))
                    .isEqualTo(400);
            assertThat(server.status("Authorization: Bearer a\r\naUtHoRiZaTiOn: Bearer b\r\n", KEY, "13", ""))
                    .isEqualTo(400);
            assertThat(server.status("Upgrade: websocket\r\n", KEY, "13", "")).isEqualTo(400);
            assertThat(server.status("Sec-WebSocket-Key: " + KEY + "\r\n", KEY, "13", ""))
                    .isEqualTo(400);
            for (String ambiguous : new String[] {
                "Sec-WebSocket-Protocol: realtime,\r\n",
                "Sec-WebSocket-Protocol: realtime, realtime\r\n",
                "Sec-WebSocket-Protocol: realtime, openai-insecure-api-key.\r\n",
                "Sec-WebSocket-Protocol: realtime, openai-insecure-api-key.a\r\n"
                        + "sec-websocket-protocol: openai-insecure-api-key.b\r\n",
                "Sec-WebSocket-Protocol: realtime, openai-insecure-api-key.a\r\nAuthorization: Bearer a\r\n",
                "Sec-WebSocket-Protocol: realtime, openai-insecure-api-key.a\r\nX-API-Key: a\r\n",
                "X-API-Key: a\r\nx-api-key: b\r\n",
                "X-API-Key: a\r\nAuthorization: Bearer a\r\n"
            }) {
                assertThat(server.status(ambiguous, KEY, "13", "")).isEqualTo(400);
            }
            assertThat(server.status("Connection: authorization\r\n", KEY, "13", ""))
                    .isEqualTo(400);
            assertThat(server.status("", "invalid", "13", "")).isEqualTo(400);
            assertThat(server.status("", "dGhlIHNhbXBsZSBub25jZR==", "13", "")).isEqualTo(400);
            assertThat(server.status("", KEY, "12", "")).isEqualTo(426);
            assertThat(server.status("Transfer-Encoding: chunked\r\n", KEY, "13", "0\r\n\r\n"))
                    .isEqualTo(400);
            assertThat(server.status("Content-Length: 1\r\n", KEY, "13", "x")).isEqualTo(400);
            assertThat(admissions).hasValue(0);
            assertThat(server.status("", KEY, "13", "")).isEqualTo(401);
            assertThat(admissions).hasValue(1);
        }
    }

    @Test
    void disconnectDuringOpeningAbortsTheRequestAndClosesAnAdmittedSession() throws Exception {
        var pending = new CompletableFuture<RequestAbortSignal>();
        var terminated = new CompletableFuture<Integer>();
        try (var server = new TcpFixture(TcpMode.HTTP, (request, peer) -> {
            pending.complete(request.requestAborted());
            get(request.requestAborted().whenAborted());
            return WebSocketEndpoint.OpenResult.accept(echo(peer, terminated));
        })) {
            try (var socket = server.connectRaw()) {
                socket.getOutputStream().write(server.rawRequest("", KEY, "13", ""));
                assertThat(get(pending).isAborted()).isFalse();
            }
            get(get(pending).whenAborted());
            assertThat(get(terminated)).isEqualTo(1006);
        }
    }

    @Test
    void aggregatesFragmentsWithinLimitAndRejectsAnOversizedMessageBeforeApplicationDispatch() throws Exception {
        var count = new AtomicInteger();
        var sessionClose = new CompletableFuture<Integer>();
        try (var server = new TcpFixture(
                        TcpMode.HTTP,
                        (request, peer) -> WebSocketEndpoint.OpenResult.accept(new WebSocketEndpoint.Session() {
                            public void connected() {}

                            public CompletionStage<Void> text(String message) {
                                count.incrementAndGet();
                                return CompletableFuture.completedStage(null);
                            }

                            public CompletionStage<Void> binary(byte[] message) {
                                count.incrementAndGet();
                                return CompletableFuture.completedStage(null);
                            }

                            public void close(int status, String reason) {
                                sessionClose.complete(status);
                            }
                        }));
                var client = server.client()) {
            var events = new ClientEvents();
            var socket = get(client.newWebSocketBuilder().buildAsync(server.websocketUri(), events));
            String part = "x".repeat(WebSocketEndpoint.MAX_MESSAGE_BYTES * 3 / 4);
            get(socket.sendText(part, false));
            // The decoder can reject the continuation once its length field arrives.
            socket.sendText(part, true);
            assertThat(get(events.closed)).isEqualTo(1009);
            assertThat(get(sessionClose)).isEqualTo(1009);
            assertThat(count).hasValue(0);
        }
    }

    @Test
    void waitsForPriorForwardingBeforeDeliveringTheNextMessage() throws Exception {
        var messages = new LinkedBlockingQueue<String>();
        var firstSend = new CompletableFuture<Void>();
        var sessionClose = new CompletableFuture<Integer>();
        try (var server = new TcpFixture(
                        TcpMode.HTTP,
                        (request, peer) -> WebSocketEndpoint.OpenResult.accept(new WebSocketEndpoint.Session() {
                            public void connected() {}

                            public CompletionStage<Void> text(String message) {
                                messages.add(message);
                                return "first".equals(message) ? firstSend : CompletableFuture.completedStage(null);
                            }

                            public CompletionStage<Void> binary(byte[] message) {
                                return CompletableFuture.failedStage(new AssertionError());
                            }

                            public void close(int status, String reason) {
                                sessionClose.complete(status);
                            }
                        }));
                var client = server.client()) {
            var events = new ClientEvents();
            var socket = get(client.newWebSocketBuilder().buildAsync(server.websocketUri(), events));
            try {
                get(socket.sendText("first", true));
                get(socket.sendText("second", true));
                assertThat(messages.poll(3, TimeUnit.SECONDS)).isEqualTo("first");
                assertThat(messages.poll(150, TimeUnit.MILLISECONDS)).isNull();
            } finally {
                firstSend.complete(null);
            }
            assertThat(messages.poll(3, TimeUnit.SECONDS)).isEqualTo("second");
            get(socket.sendClose(1000, ""));
            assertThat(get(events.closed)).isEqualTo(1000);
            assertThat(get(sessionClose)).isEqualTo(1000);
        }
    }

    @Test
    void drainsFramesFromOneReadInOrderBeforeResumingReads() {
        var channel = new EmbeddedChannel();
        var bridge = new WebSocketBridge(channel);
        var messages = new ArrayList<String>();
        var firstSend = new CompletableFuture<Void>();
        var secondSend = new CompletableFuture<Void>();
        try {
            channel.pipeline().addLast(bridge);
            bridge.attach(new WebSocketEndpoint.Session() {
                public void connected() {}

                public CompletionStage<Void> text(String message) {
                    messages.add(message);
                    return switch (message) {
                        case "first" -> firstSend;
                        case "second" -> secondSend;
                        default -> CompletableFuture.completedStage(null);
                    };
                }

                public CompletionStage<Void> binary(byte[] message) {
                    return CompletableFuture.failedStage(new AssertionError("unexpected binary frame"));
                }

                public void close(int status, String reason) {}
            });
            bridge.connected();
            channel.writeInbound(
                    new TextWebSocketFrame("first"), new TextWebSocketFrame("second"), new TextWebSocketFrame("third"));
            assertThat(messages).containsExactly("first");
            assertThat(channel.config().isAutoRead()).isFalse();

            firstSend.complete(null);
            channel.runPendingTasks();
            assertThat(messages).containsExactly("first", "second");
            assertThat(channel.config().isAutoRead()).isFalse();

            secondSend.complete(null);
            channel.runPendingTasks();
            assertThat(messages).containsExactly("first", "second", "third");
            assertThat(channel.config().isAutoRead()).isTrue();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void invalidUtf8IsClosedWith1007BeforeTextDelivery() throws Exception {
        var sessionClose = new CompletableFuture<Integer>();
        try (var server = new TcpFixture(
                        TcpMode.HTTP,
                        (request, peer) -> WebSocketEndpoint.OpenResult.accept(new WebSocketEndpoint.Session() {
                            public void connected() {}

                            public CompletionStage<Void> text(String message) {
                                return CompletableFuture.failedStage(new AssertionError("invalid text was forwarded"));
                            }

                            public CompletionStage<Void> binary(byte[] message) {
                                return CompletableFuture.failedStage(new AssertionError());
                            }

                            public void close(int status, String reason) {
                                sessionClose.complete(status);
                            }
                        }));
                var socket = server.connectRaw()) {
            var output = socket.getOutputStream();
            var input = socket.getInputStream();
            output.write(server.rawRequest("", KEY, "13", ""));
            var response = new java.io.ByteArrayOutputStream();
            while (!response.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
                int value = input.read();
                assertThat(value).isNotEqualTo(-1);
                response.write(value);
            }
            assertThat(response.toString(StandardCharsets.US_ASCII)).startsWith("HTTP/1.1 101 ");
            // A masked text frame containing an incomplete two-byte UTF-8 character.
            output.write(new byte[] {(byte) 0x81, (byte) 0x81, 1, 2, 3, 4, (byte) (0xc3 ^ 1)});
            byte[] close = input.readNBytes(4);
            assertThat(close).hasSize(4);
            assertThat(close[0] & 0xff).isEqualTo(0x88);
            assertThat(((close[2] & 0xff) << 8) | (close[3] & 0xff)).isEqualTo(1007);
            assertThat(get(sessionClose)).isEqualTo(1007);
        }
    }

    private static WebSocketEndpoint.Session echo(WebSocketEndpoint.Peer peer, CompletableFuture<Integer> terminated) {
        return new WebSocketEndpoint.Session() {
            public void connected() {}

            public CompletionStage<Void> text(String message) {
                return peer.text(message);
            }

            public CompletionStage<Void> binary(byte[] message) {
                return peer.binary(message);
            }

            public void close(int status, String reason) {
                terminated.complete(status);
            }
        };
    }

    private static <V> V get(CompletionStage<V> stage) throws Exception {
        return stage.toCompletableFuture().get(4, TimeUnit.SECONDS);
    }

    private static final class ClientEvents implements WebSocket.Listener {
        final CompletableFuture<String> text = new CompletableFuture<>();
        final CompletableFuture<byte[]> binary = new CompletableFuture<>();
        final CompletableFuture<byte[]> pong = new CompletableFuture<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();

        public void onOpen(WebSocket socket) {
            socket.request(Long.MAX_VALUE);
        }

        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            text.complete(data.toString());
            return null;
        }

        public CompletionStage<?> onBinary(WebSocket socket, ByteBuffer data, boolean last) {
            binary.complete(copy(data));
            return null;
        }

        public CompletionStage<?> onPong(WebSocket socket, ByteBuffer data) {
            pong.complete(copy(data));
            return null;
        }

        public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
            closed.complete(status);
            return null;
        }

        public void onError(WebSocket socket, Throwable failure) {
            closed.completeExceptionally(failure);
        }

        private static byte[] copy(ByteBuffer data) {
            byte[] result = new byte[data.remaining()];
            data.get(result);
            return result;
        }
    }

    public static final class TcpFixture implements AutoCloseable {
        public static TcpFixture http(WebSocketEndpoint endpoint) throws Exception {
            return new TcpFixture(TcpMode.HTTP, endpoint);
        }

        private final NioEventLoopGroup boss = new NioEventLoopGroup(1);
        private final NioEventLoopGroup workers = new NioEventLoopGroup(1);
        private final BusinessExecutor business = new BusinessExecutor();
        private final Channel listener;
        private final TcpMode mode;
        private final int port;

        TcpFixture(TcpMode mode, WebSocketEndpoint endpoint) throws Exception {
            this(mode, endpoint, new Router());
        }

        @SuppressWarnings("deprecation")
        private TcpFixture(TcpMode mode, WebSocketEndpoint endpoint, Router router) throws Exception {
            this.mode = mode;
            var metrics = PlatformRuntimeMetrics.disabled();
            var config = CleverConfig.fromSystem();
            var guard = new HttpSecurityGuard(config);
            router.get("/normal", ignored -> GatewayResponse.text(200, "ok"));
            try {
                SslContext tls = mode == TcpMode.TLS ? serverTls() : null;
                listener = new ServerBootstrap()
                        .group(boss, workers)
                        .channel(NioServerSocketChannel.class)
                        .childHandler(new ChannelInitializer<SocketChannel>() {
                            @Override
                            protected void initChannel(SocketChannel channel) {
                                var pipeline = channel.pipeline();
                                if (tls != null) {
                                    pipeline.addLast("ssl", tls.newHandler(channel.alloc()));
                                    pipeline.addLast(
                                            "alpn",
                                            new HttpProtocolNegotiationHandler(
                                                    config, business, guard, router, metrics, endpoint));
                                } else if (mode == TcpMode.H2C) {
                                    CleartextHttp2Initializer.configure(
                                            pipeline, config, business, guard, router, metrics, endpoint);
                                } else {
                                    pipeline.addLast("http1-codec", new HttpServerCodec());
                                    pipeline.addLast(
                                            "http1-timing",
                                            new HttpTransportMetricsHandler(
                                                    metrics, PlatformRuntimeMetrics.Protocol.HTTP1));
                                    pipeline.addLast("http1-order", new Http1PipelineGate(true));
                                    pipeline.addLast(
                                            "http1-aggregate", new Http1RequestAggregator(config.maxRequestBytes()));
                                    pipeline.addLast(
                                            "websocket-upgrade",
                                            new Http1WebSocketUpgrade(
                                                    business, guard, router, "http", metrics, endpoint));
                                    pipeline.addLast(
                                            "dispatch",
                                            new HttpRequestDispatcher(business, guard, router, "http", metrics));
                                }
                            }
                        })
                        .bind(new InetSocketAddress("127.0.0.1", 0))
                        .sync()
                        .channel();
                port = ((InetSocketAddress) listener.localAddress()).getPort();
            } catch (Exception failure) {
                stopWorkers();
                throw failure;
            }
        }

        public String origin() {
            return (mode == TcpMode.TLS ? "https://" : "http://") + "127.0.0.1:" + port;
        }

        URI websocketUri() {
            return URI.create((mode == TcpMode.TLS ? "wss://" : "ws://") + "127.0.0.1:" + port + REALTIME);
        }

        Socket connectRaw() throws IOException {
            var socket = new Socket();
            socket.connect(new InetSocketAddress("127.0.0.1", port), 3_000);
            socket.setSoTimeout(4_000);
            return socket;
        }

        byte[] rawRequest(String headers, String key, String version, String body) {
            return ("GET " + REALTIME + " HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nConnection: keep-alive, Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: "
                            + key + "\r\nSec-WebSocket-Version: " + version + "\r\n" + headers + "\r\n" + body)
                    .getBytes(StandardCharsets.US_ASCII);
        }

        int status(String headers, String key, String version, String body) throws IOException {
            try (Socket socket = connectRaw()) {
                socket.getOutputStream().write(rawRequest(headers, key, version, body));
                var reader =
                        new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String status = reader.readLine();
                assertThat(status).startsWith("HTTP/1.1 ");
                return Integer.parseInt(status.substring(9, 12));
            }
        }

        HttpClient client() throws Exception {
            var builder =
                    HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3));
            if (mode == TcpMode.TLS) {
                var trust = KeyStore.getInstance(KeyStore.getDefaultType());
                trust.load(null, null);
                try (var cert = Http1WebSocketUpgradeTest.class.getResourceAsStream(CERT_DIR + "loopback-cert.pem")) {
                    trust.setCertificateEntry(
                            "loopback", CertificateFactory.getInstance("X.509").generateCertificate(cert));
                }
                var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                managers.init(trust);
                var context = SSLContext.getInstance("TLS");
                context.init(null, managers.getTrustManagers(), null);
                builder.sslContext(context);
            }
            return builder.build();
        }

        private static SslContext serverTls() throws Exception {
            try (var cert = Http1WebSocketUpgradeTest.class.getResourceAsStream(CERT_DIR + "loopback-cert.pem");
                    var key = Http1WebSocketUpgradeTest.class.getResourceAsStream(CERT_DIR + "loopback-key.pem")) {
                return SslContextBuilder.forServer(cert, key)
                        .applicationProtocolConfig(new ApplicationProtocolConfig(
                                ApplicationProtocolConfig.Protocol.ALPN,
                                ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                                ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                                ApplicationProtocolNames.HTTP_2,
                                ApplicationProtocolNames.HTTP_1_1))
                        .build();
            }
        }

        @Override
        public void close() {
            listener.close().syncUninterruptibly();
            stopWorkers();
        }

        private void stopWorkers() {
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            business.close();
        }
    }
}
