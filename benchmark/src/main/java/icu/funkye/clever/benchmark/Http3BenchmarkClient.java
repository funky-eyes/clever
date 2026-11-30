package icu.funkye.clever.benchmark;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.http3.*;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class Http3BenchmarkClient implements AutoCloseable {
    private final EventLoopGroup loops;
    private final Channel socket;
    private final QuicChannel[] connections;
    private final InetSocketAddress remote;
    private final String authority;
    private final String path;
    private final int timeoutSeconds;

    Http3BenchmarkClient(URI endpoint, Path ca, int timeoutSeconds, int workers, int ioThreads) throws Exception {
        this.timeoutSeconds = timeoutSeconds;
        authority = endpoint.getRawAuthority();
        String rawPath = endpoint.getRawPath();
        path = (rawPath.isEmpty() ? "/" : rawPath)
                + (endpoint.getRawQuery() == null ? "" : "?" + endpoint.getRawQuery());
        remote = new InetSocketAddress(endpoint.getHost(), endpoint.getPort() == -1 ? 443 : endpoint.getPort());
        if (remote.isUnresolved()) throw new IOException("Could not resolve the benchmark endpoint");
        connections = new QuicChannel[workers];
        var tls = QuicSslContextBuilder.forClient()
                .trustManager(ca.toFile())
                .endpointIdentificationAlgorithm("HTTPS")
                .applicationProtocols(Http3.supportedApplicationProtocols())
                .build();
        var codec = Http3.newQuicClientCodecBuilder()
                .sslEngineProvider(channel -> tls.newEngine(channel.alloc(), endpoint.getHost(), remote.getPort()))
                .maxIdleTimeout(60, TimeUnit.SECONDS)
                .initialMaxData(4L * HttpTransport.RESPONSE_LIMIT)
                .initialMaxStreamDataBidirectionalLocal(HttpTransport.RESPONSE_LIMIT + 8192L)
                .build();
        loops = new MultiThreadIoEventLoopGroup(ioThreads, NioIoHandler.newFactory());
        try {
            socket = new Bootstrap()
                    .group(loops)
                    .channel(NioDatagramChannel.class)
                    .handler(codec)
                    .bind(0)
                    .sync()
                    .channel();
        } catch (Exception | Error failure) {
            loops.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            throw failure;
        }
    }

    HttpTransport.Reply post(int worker, Map<String, String> headers, byte[] body)
            throws ExecutionException, InterruptedException, TimeoutException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        QuicChannel parent = connections[worker];
        if (parent == null || !parent.isActive()) {
            parent = awaitChannel(
                    QuicChannel.newBootstrap(socket)
                            .remoteAddress(remote)
                            .handler(new Http3ClientConnectionHandler())
                            .connect(),
                    deadline);
            connections[worker] = parent;
        }
        var reply = new CompletableFuture<HttpTransport.Reply>();
        var stream = awaitChannel(Http3.newRequestStream(parent, new ResponseHandler(reply)), deadline);
        try {
            var fields = new DefaultHttp3HeadersFrame();
            fields.headers().method("POST").scheme("https").authority(authority).path(path);
            headers.forEach((name, value) -> fields.headers().set(name.toLowerCase(Locale.ROOT), value));
            fields.headers().set("content-type", "application/json").setInt("content-length", body.length);
            stream.write(fields).addListener(future -> {
                if (!future.isSuccess()) reply.completeExceptionally(future.cause());
            });
            stream.writeAndFlush(new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(body)))
                    .addListener(future -> {
                        if (future.isSuccess()) stream.shutdownOutput();
                        else reply.completeExceptionally(future.cause());
                    });
            return reply.get(remaining(deadline), TimeUnit.NANOSECONDS);
        } finally {
            stream.close();
        }
    }

    private static long remaining(long deadline) throws TimeoutException {
        long duration = deadline - System.nanoTime();
        if (duration <= 0) throw new TimeoutException("Benchmark HTTP/3 request timed out");
        return duration;
    }

    private static <T extends Channel> T awaitChannel(Future<T> future, long deadline)
            throws ExecutionException, InterruptedException, TimeoutException {
        try {
            return future.get(remaining(deadline), TimeUnit.NANOSECONDS);
        } catch (InterruptedException | TimeoutException failure) {
            future.addListener(ignored -> {
                T channel = future.getNow();
                if (channel != null) channel.close();
            });
            throw failure;
        }
    }

    private static final class ResponseHandler extends Http3RequestStreamInboundHandler {
        private final CompletableFuture<HttpTransport.Reply> reply;
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final List<String> contentTypes = new ArrayList<>();
        private int status;

        ResponseHandler(CompletableFuture<HttpTransport.Reply> reply) {
            this.reply = reply;
        }

        @Override
        protected void channelRead(ChannelHandlerContext context, Http3HeadersFrame frame) {
            try {
                var value = frame.headers().status();
                if (value == null) return;
                int code = Integer.parseInt(value.toString());
                if (code < 200) return;
                status = code;
                frame.headers().getAll("content-type").forEach(type -> contentTypes.add(type.toString()));
            } finally {
                ReferenceCountUtil.release(frame);
            }
        }

        @Override
        protected void channelRead(ChannelHandlerContext context, Http3DataFrame frame) {
            try {
                int bytes = frame.content().readableBytes();
                if (bytes > HttpTransport.RESPONSE_LIMIT - body.size()) {
                    fail(context, new IOException("Benchmark response too large"));
                    return;
                }
                frame.content().getBytes(frame.content().readerIndex(), body, bytes);
            } catch (IOException failure) {
                fail(context, failure);
            } finally {
                ReferenceCountUtil.release(frame);
            }
        }

        @Override
        protected void channelInputClosed(ChannelHandlerContext context) {
            if (status == 0) {
                fail(context, new IOException("HTTP/3 stream closed without response headers"));
            } else {
                reply.complete(new HttpTransport.Reply(
                        HttpTransport.Protocol.H3, status, List.copyOf(contentTypes), body.toByteArray()));
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) throws Exception {
            reply.completeExceptionally(new IOException("HTTP/3 stream closed before the response completed"));
            super.channelInactive(context);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable failure) {
            fail(context, failure);
        }

        private void fail(ChannelHandlerContext context, Throwable failure) {
            reply.completeExceptionally(failure);
            context.close();
        }
    }

    @Override
    public void close() {
        try {
            for (var connection : connections) {
                if (connection != null) connection.close();
            }
            socket.close().syncUninterruptibly();
        } finally {
            loops.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
