package icu.funkye.clever.llm;

import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.WebSocketEndpoint;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CorruptedWebSocketFrameException;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolHandler;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;
import io.netty.handler.ssl.SslHandshakeTimeoutException;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** One direct, DNS-pinned client connection. Only app data crosses the two independently negotiated sockets. */
final class LlmRealtimeSocket {
    private static final int MAX_PENDING_MESSAGES = 8;
    private static final int MAX_BYTES = WebSocketEndpoint.MAX_MESSAGE_BYTES;

    interface Listener {
        CompletionStage<Void> textFromUpstream(String message);

        void closed(int status);
    }

    private final CompletableFuture<Void> ready = new CompletableFuture<>();
    private final Listener listener;
    private final Function<byte[], CompletionStage<Void>> receiveBinary;
    private volatile Channel channel;
    private Bridge bridge;

    LlmRealtimeSocket(Listener listener) {
        this(listener, null);
    }

    LlmRealtimeSocket(Listener listener, Function<byte[], CompletionStage<Void>> receiveBinary) {
        this.listener = listener;
        this.receiveBinary = receiveBinary;
    }

    void connect(
            EventLoopGroup loops,
            SslContext tls,
            LlmRealtimeWire.Target target,
            Map<String, String> authorization,
            long timeoutMillis,
            RequestAbortSignal abort)
            throws IOException, InterruptedException {
        if (abort.isAborted()) throw new IOException("Realtime upgrade cancelled");
        var headers = new DefaultHttpHeaders();
        authorization.forEach(headers::set);
        var handshake = WebSocketClientProtocolConfig.newBuilder()
                .webSocketUri(target.uri())
                .version(WebSocketVersion.V13)
                .allowExtensions(false)
                .allowMaskMismatch(false)
                .handleCloseFrames(false)
                .generateOriginHeader(false)
                .withUTF8Validator(true)
                .maxFramePayloadLength(MAX_BYTES)
                .handshakeTimeoutMillis(timeoutMillis)
                .forceCloseTimeoutMillis(1000)
                .customHeaders(headers)
                .build();
        var connect = new Bootstrap()
                .group(loops)
                .channelFactory(NioSocketChannel::new)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) timeoutMillis)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel socket) {
                        if (target.tls()) {
                            var ssl = tls.newHandler(
                                    socket.alloc(),
                                    target.host(),
                                    target.address().getPort());
                            ssl.setHandshakeTimeoutMillis(timeoutMillis);
                            socket.pipeline().addLast(ssl);
                        }
                        bridge = new Bridge();
                        socket.pipeline()
                                .addLast(new HttpClientCodec())
                                .addLast(new HttpObjectAggregator(16 * 1024))
                                .addLast(new WebSocketClientProtocolHandler(handshake))
                                .addLast(new WebSocketFrameAggregator(MAX_BYTES))
                                .addLast(bridge);
                    }
                })
                .connect(target.address());
        channel = connect.channel();
        connect.addListener(future -> {
            if (!future.isSuccess()) failHandshake(future.cause() instanceof ConnectTimeoutException);
        });
        abort.whenAborted().thenRun(() -> {
            ready.completeExceptionally(new IOException("Realtime upgrade cancelled"));
            close(1001);
        });
        try {
            ready.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            close(1001);
            throw new HttpTimeoutException("Realtime upstream upgrade timed out");
        } catch (ExecutionException failure) {
            close(1001);
            if (failure.getCause() instanceof HttpTimeoutException timeout) throw timeout;
            throw new IOException("Realtime upstream upgrade failed");
        } catch (InterruptedException interrupted) {
            close(1001);
            throw interrupted;
        }
    }

    private void failHandshake(boolean timeout) {
        ready.completeExceptionally(
                timeout
                        ? new HttpTimeoutException("Realtime upstream upgrade timed out")
                        : new IOException("Realtime upstream upgrade failed"));
    }

    boolean isOpen() {
        var socket = channel;
        return socket != null && socket.isActive();
    }

    void start() {
        var socket = channel;
        if (socket != null) socket.eventLoop().execute(() -> bridge.start());
    }

    CompletionStage<Void> text(String message) {
        return write(new TextWebSocketFrame(message));
    }

    CompletionStage<Void> binary(byte[] message) {
        return write(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(message)));
    }

    private CompletionStage<Void> write(WebSocketFrame message) {
        var socket = channel;
        if (socket == null || !socket.isActive()) {
            message.release();
            return CompletableFuture.failedFuture(new IOException("Realtime upstream closed"));
        }
        var sent = new CompletableFuture<Void>();
        socket.writeAndFlush(message).addListener(future -> {
            if (future.isSuccess()) sent.complete(null);
            else sent.completeExceptionally(new IOException("Realtime upstream write failed"));
        });
        return sent;
    }

    void close(int status) {
        var socket = channel;
        if (socket == null || !socket.isOpen()) return;
        if (!ready.isDone() || ready.isCompletedExceptionally()) {
            socket.close();
            return;
        }
        socket.writeAndFlush(new CloseWebSocketFrame(status, "")).addListener(ChannelFutureListener.CLOSE);
        socket.eventLoop()
                .schedule(
                        () -> {
                            socket.close();
                        },
                        1,
                        TimeUnit.SECONDS);
    }

    private final class Bridge extends SimpleChannelInboundHandler<WebSocketFrame> {
        private final ArrayDeque<Message> pending = new ArrayDeque<>();
        private ChannelHandlerContext context;
        private boolean started;
        private boolean delivering;
        private boolean upgraded;
        private boolean ended;
        private int pendingBytes;
        private int closingStatus;

        private record Message(String text, byte[] binary, int bytes) {}

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            context = ctx;
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
            if (event == WebSocketClientProtocolHandler.ClientHandshakeStateEvent.HANDSHAKE_COMPLETE) {
                upgraded = true;
                ctx.channel().config().setAutoRead(false);
                ready.complete(null);
            } else if (event == WebSocketClientProtocolHandler.ClientHandshakeStateEvent.HANDSHAKE_TIMEOUT
                    || event instanceof SslHandshakeCompletionEvent ssl
                            && ssl.cause() instanceof SslHandshakeTimeoutException) {
                failHandshake(true);
            }
            ctx.fireUserEventTriggered(event);
        }

        void start() {
            started = true;
            deliver();
        }

        // All terminal paths run on the channel event loop, including late delivery completions.
        private void notifyClosed(int status) {
            if (ended) return;
            ended = true;
            listener.closed(status);
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, WebSocketFrame frame) {
            if (ended || closingStatus != 0) return;
            if (frame instanceof CloseWebSocketFrame close) {
                int status = close.statusCode();
                if (status >= 3000 && status <= 4999) closingStatus = status;
                else closingStatus = status == 1000 || status == 1001 || status == -1 ? 1000 : 1011;
                deliver();
                return;
            }
            if (!(frame instanceof TextWebSocketFrame)
                    && !(frame instanceof BinaryWebSocketFrame && receiveBinary != null)) {
                notifyClosed(1003);
                return;
            }
            int bytes = frame.content().readableBytes();
            if (bytes > MAX_BYTES - pendingBytes || pending.size() == MAX_PENDING_MESSAGES) {
                notifyClosed(1009);
                return;
            }
            // The inbound frame is released on return. Own the payload until its asynchronous write finishes.
            pending.addLast(
                    frame instanceof TextWebSocketFrame text
                            ? new Message(text.text(), null, bytes)
                            : new Message(null, ByteBufUtil.getBytes(frame.content()), bytes));
            pendingBytes += bytes;
            deliver();
        }

        private void deliver() {
            if (!started || delivering || ended) return;
            var message = pending.pollFirst();
            if (message == null) {
                if (closingStatus != 0) {
                    notifyClosed(closingStatus);
                } else if (context.channel().isActive()) context.read();
                return;
            }
            delivering = true;
            (message.text() != null ? listener.textFromUpstream(message.text()) : receiveBinary.apply(message.binary()))
                    .whenComplete((result, failure) -> context.executor().execute(() -> {
                        pendingBytes -= message.bytes();
                        delivering = false;
                        if (failure == null) deliver();
                        else notifyClosed(1011);
                    }));
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) {
            deliver();
            ctx.fireChannelReadComplete();
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            if (!upgraded) ready.completeExceptionally(new IOException("Realtime upstream closed during upgrade"));
            else if (!ended) {
                if (closingStatus == 0) closingStatus = 1011;
                if (started) deliver();
                else notifyClosed(closingStatus);
            }
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable failure) {
            if (!upgraded) {
                failHandshake(failure instanceof SslHandshakeTimeoutException);
                ctx.close();
                return;
            }
            if (!ended) {
                int status = failure instanceof TooLongFrameException
                                || failure instanceof CorruptedWebSocketFrameException frame
                                        && frame.closeStatus().code() == 1009
                        ? 1009
                        : 1011;
                notifyClosed(status);
            }
        }
    }
}
