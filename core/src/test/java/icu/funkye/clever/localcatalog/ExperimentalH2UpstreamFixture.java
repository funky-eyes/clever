package icu.funkye.clever.localcatalog;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamFrame;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Loopback-only H2 peer for measuring writes and explicit GOAWAY/RST behavior. */
final class ExperimentalH2UpstreamFixture implements AutoCloseable {
    enum Mode {
        NORMAL,
        RESET,
        GOAWAY_ACKNOWLEDGED,
        GOAWAY_ACKNOWLEDGED_RESPOND,
        GOAWAY_UNPROCESSED,
        HOLD
    }

    private static final char[] PASSWORD = "fixture-pass".toCharArray();
    private static final byte[] RESPONSE = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
    private final Path directory;
    private final SSLContext serverContext;
    private final SSLContext trustedContext;
    private final NioEventLoopGroup boss = new NioEventLoopGroup(1);
    private final NioEventLoopGroup workers = new NioEventLoopGroup(1);
    private final List<Channel> peers = new CopyOnWriteArrayList<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicInteger streams = new AtomicInteger();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger h2Handshakes = new AtomicInteger();
    private final AtomicInteger handshakeFailures = new AtomicInteger();
    private final List<Integer> streamIds = new CopyOnWriteArrayList<>();
    private final AtomicReference<Mode> mode = new AtomicReference<>(Mode.NORMAL);
    private final AtomicReference<CompletableFuture<Void>> held = new AtomicReference<>(new CompletableFuture<>());
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Channel server;

    ExperimentalH2UpstreamFixture() throws Exception {
        directory = Files.createTempDirectory("clever-h2-fixture-");
        try {
            Path keyFile = directory.resolve("fixture.p12");
            Process keytool = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "keytool")
                                    .toString(),
                            "-genkeypair",
                            "-alias",
                            "fixture",
                            "-keyalg",
                            "RSA",
                            "-keysize",
                            "2048",
                            "-validity",
                            "2",
                            "-dname",
                            "CN=localhost",
                            "-ext",
                            "SAN=dns:localhost,ip:127.0.0.1",
                            "-storetype",
                            "PKCS12",
                            "-keystore",
                            keyFile.toString(),
                            "-storepass",
                            "fixture-pass",
                            "-keypass",
                            "fixture-pass",
                            "-noprompt")
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!keytool.waitFor(20, TimeUnit.SECONDS)) {
                keytool.destroyForcibly();
                throw new IllegalStateException("fixture keytool timed out");
            }
            if (keytool.exitValue() != 0) throw new IllegalStateException("fixture keytool failed");
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(keyFile)) {
                keys.load(in, PASSWORD);
            }
            KeyManagerFactory keyManager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManager.init(keys, PASSWORD);
            serverContext = SSLContext.getInstance("TLS");
            serverContext.init(keyManager.getKeyManagers(), null, null);
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            trust.setCertificateEntry("fixture", keys.getCertificate("fixture"));
            TrustManagerFactory trustManager =
                    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManager.init(trust);
            trustedContext = SSLContext.getInstance("TLS");
            trustedContext.init(null, trustManager.getTrustManagers(), null);

            server = new ServerBootstrap()
                    .group(boss, workers)
                    .channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            peers.add(channel);
                            connections.incrementAndGet();
                            SSLEngine engine = serverContext.createSSLEngine();
                            engine.setUseClientMode(false);
                            SSLParameters parameters = engine.getSSLParameters();
                            parameters.setApplicationProtocols(new String[] {"h2"});
                            engine.setSSLParameters(parameters);
                            SslHandler tls = new SslHandler(engine);
                            channel.pipeline().addLast(tls);
                            channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                private boolean handshakeFailed;

                                @Override
                                public void userEventTriggered(ChannelHandlerContext ctx, Object event)
                                        throws Exception {
                                    if (!(event instanceof SslHandshakeCompletionEvent handshake)) {
                                        ctx.fireUserEventTriggered(event);
                                        return;
                                    }
                                    if (!handshake.isSuccess()) {
                                        recordHandshakeFailure();
                                        ctx.close();
                                        return;
                                    }
                                    if (!"h2".equals(engine.getApplicationProtocol())) {
                                        ctx.close();
                                        return;
                                    }
                                    h2Handshakes.incrementAndGet();
                                    Http2FrameCodec codec =
                                            Http2FrameCodecBuilder.forServer().build();
                                    ctx.pipeline().addLast(codec);
                                    ctx.pipeline().addLast(new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
                                        @Override
                                        protected void initChannel(Channel stream) {
                                            streams.incrementAndGet();
                                            stream.pipeline().addLast(new StreamHandler(codec));
                                        }
                                    }));
                                    ctx.pipeline().remove(this);
                                    ctx.fireUserEventTriggered(event);
                                }

                                @Override
                                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                    // Fixture failures are observable by a counter; do not expose TLS exception text.
                                    if (!tls.handshakeFuture().isSuccess()) {
                                        recordHandshakeFailure();
                                        ctx.close();
                                    } else {
                                        ctx.fireExceptionCaught(cause);
                                    }
                                }

                                private void recordHandshakeFailure() {
                                    if (!handshakeFailed) {
                                        handshakeFailed = true;
                                        handshakeFailures.incrementAndGet();
                                    }
                                }
                            });
                        }
                    })
                    .bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                    .sync()
                    .channel();
        } catch (Throwable failure) {
            boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            try (var paths = Files.walk(directory)) {
                for (Path path :
                        paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
            throw failure;
        }
    }

    SSLContext trustedContext() {
        return trustedContext;
    }

    SSLContext serverContext() {
        return serverContext;
    }

    int port() {
        return ((InetSocketAddress) server.localAddress()).getPort();
    }

    InetSocketAddress peer() {
        return new InetSocketAddress("127.0.0.1", port());
    }

    String authority() {
        return "localhost:" + port();
    }

    int connections() {
        return connections.get();
    }

    int streams() {
        return streams.get();
    }

    int requests() {
        return requests.get();
    }

    int negotiatedH2() {
        return h2Handshakes.get();
    }

    int handshakeFailures() {
        return handshakeFailures.get();
    }

    List<Integer> streamIds() {
        return List.copyOf(streamIds);
    }

    void mode(Mode value) {
        if (value == Mode.HOLD && held.get().isDone()) held.set(new CompletableFuture<>());
        mode.set(value);
    }

    void releaseHeld() {
        held.get().complete(null);
    }

    /** No polling of Netty channels: this only waits for test-facing counters. */
    void awaitRequests(int expected, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (requests.get() < expected && System.nanoTime() - deadline < 0) Thread.sleep(5);
        if (requests.get() < expected) throw new IllegalStateException("fixture request counter timed out");
    }

    private final class StreamHandler extends SimpleChannelInboundHandler<Http2StreamFrame> {
        private final Http2FrameCodec codec;
        private boolean complete;

        StreamHandler(Http2FrameCodec codec) {
            this.codec = codec;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Http2StreamFrame frame) {
            boolean end = frame instanceof Http2HeadersFrame headers && headers.isEndStream()
                    || frame instanceof Http2DataFrame data && data.isEndStream();
            if (!end || complete) return;
            complete = true;
            int streamId = ((Http2StreamChannel) ctx.channel()).stream().id();
            streamIds.add(streamId);
            requests.incrementAndGet();
            switch (mode.get()) {
                case NORMAL -> respond(ctx);
                case RESET -> ctx.writeAndFlush(new DefaultHttp2ResetFrame(Http2Error.REFUSED_STREAM));
                case GOAWAY_ACKNOWLEDGED -> sendGoaway(ctx, streamId);
                case GOAWAY_ACKNOWLEDGED_RESPOND -> {
                    sendGoaway(ctx, streamId);
                    respond(ctx);
                }
                case GOAWAY_UNPROCESSED -> sendGoaway(ctx, Math.max(0, streamId - 2));
                case HOLD -> held.get().thenRun(() -> ctx.executor().execute(() -> respond(ctx)));
            }
        }

        private void respond(ChannelHandlerContext ctx) {
            if (!ctx.channel().isActive()) return;
            ctx.write(new DefaultHttp2HeadersFrame(
                    new DefaultHttp2Headers().status("200").add("content-type", "application/json"), false));
            ctx.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(RESPONSE.clone()), true));
        }

        private void sendGoaway(ChannelHandlerContext ctx, int lastStreamId) {
            // The public GOAWAY frame derives lastStreamId from connection state. Encode it explicitly
            // so tests can distinguish acknowledged and peer-declared unprocessed streams.
            ChannelHandlerContext codecContext =
                    ctx.channel().parent().pipeline().context(codec);
            ByteBuf frame = codecContext.alloc().buffer(17);
            frame.writeMedium(8)
                    .writeByte(7)
                    .writeByte(0)
                    .writeInt(0)
                    .writeInt(lastStreamId)
                    .writeInt(0);
            codecContext.writeAndFlush(frame);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }

    @Override
    public void close() throws Exception {
        if (!closed.compareAndSet(false, true)) return;
        releaseHeld();
        server.close().syncUninterruptibly();
        for (Channel peer : peers) peer.close();
        for (Channel peer : peers) peer.closeFuture().syncUninterruptibly();
        boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
