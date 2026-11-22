package icu.funkye.clever.localcatalog;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http2.*;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** H2 loopback server with a 1 KiB stream window and a selectively paused stream. */
final class ExperimentalH2FlowFixture implements AutoCloseable {
    private final NioEventLoopGroup boss = new NioEventLoopGroup(1);
    private final NioEventLoopGroup workers = new NioEventLoopGroup(1);
    private final java.util.List<Channel> peers = new CopyOnWriteArrayList<>();
    private final java.util.List<Channel> paused = new CopyOnWriteArrayList<>();
    private final CountDownLatch settingsAcknowledged = new CountDownLatch(1);
    private final CountDownLatch largeHeaders = new CountDownLatch(1);
    private final AtomicInteger streamCount = new AtomicInteger();
    private final AtomicInteger largeBytes = new AtomicInteger();
    private final AtomicInteger completed = new AtomicInteger();
    private volatile Http2FrameCodec codec;
    private final Channel server;

    ExperimentalH2FlowFixture(SSLContext context) throws Exception {
        this(context, 1024);
    }

    ExperimentalH2FlowFixture(SSLContext context, int initialStreamWindow) throws Exception {
        server = new ServerBootstrap()
                .group(boss, workers)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel channel) {
                        peers.add(channel);
                        SSLEngine engine = context.createSSLEngine();
                        engine.setUseClientMode(false);
                        var params = engine.getSSLParameters();
                        params.setApplicationProtocols(new String[] {"h2"});
                        engine.setSSLParameters(params);
                        channel.pipeline().addLast(new SslHandler(engine));
                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
                                if (!(event instanceof SslHandshakeCompletionEvent handshake)) {
                                    ctx.fireUserEventTriggered(event);
                                    return;
                                }
                                if (!handshake.isSuccess() || !"h2".equals(engine.getApplicationProtocol())) {
                                    ctx.close();
                                    return;
                                }
                                codec = Http2FrameCodecBuilder.forServer()
                                        .initialSettings(new Http2Settings().initialWindowSize(initialStreamWindow))
                                        .build();
                                ctx.pipeline().addLast(codec);
                                ctx.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                    @Override
                                    public void channelRead(ChannelHandlerContext parent, Object message) {
                                        if (message instanceof Http2SettingsAckFrame) settingsAcknowledged.countDown();
                                        parent.fireChannelRead(message);
                                    }
                                });
                                ctx.pipeline().addLast(new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
                                    @Override
                                    protected void initChannel(Channel stream) {
                                        streamCount.incrementAndGet();
                                        stream.pipeline().addLast(new SimpleChannelInboundHandler<Http2StreamFrame>() {
                                            private boolean large;

                                            @Override
                                            protected void channelRead0(
                                                    ChannelHandlerContext streamCtx, Http2StreamFrame frame) {
                                                if (frame instanceof Http2HeadersFrame headers) {
                                                    large = "/large"
                                                            .contentEquals(headers.headers()
                                                                    .path());
                                                    if (large) {
                                                        paused.add(streamCtx.channel());
                                                        streamCtx
                                                                .channel()
                                                                .config()
                                                                .setAutoRead(false);
                                                        largeHeaders.countDown();
                                                    }
                                                    if (headers.isEndStream()) respond(streamCtx);
                                                } else if (frame instanceof Http2DataFrame data) {
                                                    if (large)
                                                        largeBytes.addAndGet(
                                                                data.content().readableBytes());
                                                    if (data.isEndStream()) respond(streamCtx);
                                                }
                                            }

                                            private void respond(ChannelHandlerContext streamCtx) {
                                                completed.incrementAndGet();
                                                streamCtx.write(new DefaultHttp2HeadersFrame(
                                                        new DefaultHttp2Headers().status("200"), false));
                                                streamCtx.writeAndFlush(new DefaultHttp2DataFrame(
                                                        Unpooled.copiedBuffer("{}", StandardCharsets.US_ASCII), true));
                                            }

                                            @Override
                                            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                                ctx.close();
                                            }
                                        });
                                    }
                                }));
                                ctx.pipeline().remove(this);
                                ctx.fireUserEventTriggered(event);
                            }

                            @Override
                            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                ctx.close();
                            }
                        });
                    }
                })
                .bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                .sync()
                .channel();
    }

    int port() {
        return ((InetSocketAddress) server.localAddress()).getPort();
    }

    InetSocketAddress peer() {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), port());
    }

    String authority() {
        return "localhost:" + port();
    }

    boolean awaitSettings() throws InterruptedException {
        return settingsAcknowledged.await(3, TimeUnit.SECONDS);
    }

    boolean awaitLargeHeaders() throws InterruptedException {
        return largeHeaders.await(3, TimeUnit.SECONDS);
    }

    int streams() {
        return streamCount.get();
    }

    int largeBytes() {
        return largeBytes.get();
    }

    int completed() {
        return completed.get();
    }

    int connectionWindow() throws Exception {
        var result = new java.util.concurrent.CompletableFuture<Integer>();
        Channel channel = peers.get(0);
        channel.eventLoop()
                .execute(() -> result.complete(codec.connection()
                        .local()
                        .flowController()
                        .windowSize(codec.connection().connectionStream())));
        return result.get(2, TimeUnit.SECONDS);
    }

    void resumeLarge() {
        for (Channel channel : paused)
            channel.eventLoop().execute(() -> channel.config().setAutoRead(true));
    }

    @Override
    public void close() {
        resumeLarge();
        server.close().syncUninterruptibly();
        for (Channel channel : peers) channel.close();
        for (Channel channel : peers) channel.closeFuture().syncUninterruptibly();
        boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
}
