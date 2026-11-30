package icu.funkye.clever.server;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http2.*;
import io.netty.handler.ssl.SslContext;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Prior-knowledge HTTP/2 or TLS+ALPN server, with success or REFUSED_STREAM at the stream boundary. */
public final class Http2TransportFixture implements AutoCloseable {
    private final NioEventLoopGroup group = new NioEventLoopGroup(1);
    private final AtomicInteger calls = new AtomicInteger();
    private final Channel listener;

    public Http2TransportFixture(SslContext tls, byte[] responseBody) throws InterruptedException {
        try {
            listener = new ServerBootstrap()
                    .group(group)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            if (tls != null) channel.pipeline().addLast(tls.newHandler(channel.alloc()));
                            channel.pipeline()
                                    .addLast(Http2FrameCodecBuilder.forServer().build());
                            channel.pipeline().addLast(new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
                                @Override
                                protected void initChannel(Channel stream) {
                                    stream.pipeline().addLast(new SimpleChannelInboundHandler<Http2StreamFrame>() {
                                        @Override
                                        protected void channelRead0(ChannelHandlerContext ctx, Http2StreamFrame frame) {
                                            if (!(frame instanceof Http2HeadersFrame headers && headers.isEndStream())
                                                    && !(frame instanceof Http2DataFrame data && data.isEndStream()))
                                                return;
                                            calls.incrementAndGet();
                                            if (responseBody == null) {
                                                ctx.writeAndFlush(
                                                        new DefaultHttp2ResetFrame(Http2Error.REFUSED_STREAM));
                                                return;
                                            }
                                            ctx.write(new DefaultHttp2HeadersFrame(
                                                    new DefaultHttp2Headers().status("200"), false));
                                            ctx.writeAndFlush(new DefaultHttp2DataFrame(
                                                    Unpooled.wrappedBuffer(responseBody), true));
                                        }
                                    });
                                }
                            }));
                        }
                    })
                    .bind(new InetSocketAddress("127.0.0.1", 0))
                    .sync()
                    .channel();
        } catch (InterruptedException | RuntimeException | Error failure) {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            throw failure;
        }
    }

    public int port() {
        return ((InetSocketAddress) listener.localAddress()).getPort();
    }

    public int calls() {
        return calls.get();
    }

    @Override
    public void close() {
        listener.close().syncUninterruptibly();
        group.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
}
