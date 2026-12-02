package icu.funkye.clever.server;

import icu.funkye.clever.routing.WebSocketEndpoint;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CorruptedWebSocketFrameException;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static icu.funkye.clever.routing.WebSocketEndpoint.MAX_MESSAGE_BYTES;

/** Relays complete messages with one outstanding send in each direction. */
final class WebSocketBridge extends SimpleChannelInboundHandler<WebSocketFrame> implements WebSocketEndpoint.Peer {
    // A single socket read may deliver several messages even after AUTO_READ is disabled.
    private static final int MAX_PENDING_MESSAGES = 16;
    private static final int MAX_PENDING_BYTES = 2 * MAX_MESSAGE_BYTES;
    private static final long SEND_TIMEOUT_SECONDS = 15;

    private final Channel channel;
    private final AtomicBoolean writing = new AtomicBoolean();
    private final ArrayDeque<Inbound> pending = new ArrayDeque<>();
    private WebSocketEndpoint.Session session;
    private volatile boolean connected;
    private volatile boolean closing;
    private boolean forwarding;
    private int pendingBytes;

    private record Inbound(String text, byte[] binary, int wireBytes) {
        CompletionStage<Void> send(WebSocketEndpoint.Session target) {
            return text == null ? target.binary(binary) : target.text(text);
        }
    }

    WebSocketBridge(Channel channel) {
        super(WebSocketFrame.class);
        this.channel = channel;
    }

    void attach(WebSocketEndpoint.Session admitted) {
        session = Objects.requireNonNull(admitted);
        channel.closeFuture().addListener(ignored -> socketClosed());
    }

    void connected() {
        if (!isOpen()) return;
        connected = true;
        try {
            session.connected();
            if (!closing) channel.config().setAutoRead(true);
        } catch (RuntimeException failure) {
            closeOnLoop(1011, "WebSocket session setup failed");
        }
    }

    @Override
    public boolean isOpen() {
        return !closing && channel.isActive();
    }

    @Override
    public CompletionStage<Void> text(String message) {
        if (message.length() > MAX_MESSAGE_BYTES || ByteBufUtil.utf8Bytes(message) > MAX_MESSAGE_BYTES)
            return sizeRejected();
        return write(() -> new TextWebSocketFrame(message));
    }

    @Override
    public CompletionStage<Void> binary(byte[] message) {
        if (message.length > MAX_MESSAGE_BYTES) return sizeRejected();
        return write(() -> new BinaryWebSocketFrame(Unpooled.wrappedBuffer(message)));
    }

    private static CompletionStage<Void> sizeRejected() {
        return CompletableFuture.failedFuture(new IOException("WebSocket message exceeds its byte limit"));
    }

    private CompletionStage<Void> write(Supplier<WebSocketFrame> frame) {
        if (!connected || !isOpen() || !writing.compareAndSet(false, true))
            return CompletableFuture.failedFuture(new IOException("WebSocket write unavailable"));
        var completion = new CompletableFuture<Void>();
        if (!schedule(() -> {
            if (!isOpen() || !channel.isWritable()) {
                failWrite(completion, "WebSocket write unavailable");
                return;
            }
            var timer = channel.eventLoop()
                    .schedule(
                            () -> {
                                failWrite(completion, "WebSocket write timed out");
                                closeOnLoop(1011, "WebSocket write timed out");
                            },
                            SEND_TIMEOUT_SECONDS,
                            TimeUnit.SECONDS);
            channel.writeAndFlush(frame.get()).addListener(done -> {
                timer.cancel(false);
                writing.set(false);
                if (done.isSuccess()) completion.complete(null);
                else {
                    completion.completeExceptionally(new IOException("WebSocket write failed"));
                    channel.close();
                }
            });
        })) failWrite(completion, "WebSocket is closed");
        return completion;
    }

    private void failWrite(CompletableFuture<Void> completion, String detail) {
        writing.set(false);
        completion.completeExceptionally(new IOException(detail));
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, WebSocketFrame frame) {
        if (closing) return;
        if (!connected) {
            closeOnLoop(1002, "Frame received before WebSocket Upgrade");
            return;
        }
        switch (frame) {
            case PingWebSocketFrame ping -> {
                if (!ctx.channel().isWritable()) {
                    closeOnLoop(1011, "WebSocket write unavailable");
                    return;
                }
                ctx.writeAndFlush(new PongWebSocketFrame(ping.content().retain()))
                        .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
            }
            case PongWebSocketFrame ignored -> {}
            case CloseWebSocketFrame close -> {
                int code = close.statusCode();
                closeOnLoop(code == -1 ? 1000 : validCode(code) ? code : 1002, "");
            }
            case TextWebSocketFrame text -> receive(text);
            case BinaryWebSocketFrame binary -> receive(binary);
            default -> closeOnLoop(1002, "Unexpected WebSocket frame");
        }
    }

    private void receive(WebSocketFrame frame) {
        int bytes = frame.content().readableBytes();
        if (bytes > MAX_MESSAGE_BYTES
                || pending.size() >= MAX_PENDING_MESSAGES
                || bytes > MAX_PENDING_BYTES - pendingBytes) {
            closeOnLoop(1009, "WebSocket receive buffer limit exceeded");
            return;
        }
        var message = frame instanceof TextWebSocketFrame text
                ? new Inbound(text.text(), null, bytes)
                : new Inbound(null, ByteBufUtil.getBytes(frame.content()), bytes);
        if (forwarding) {
            pending.addLast(message);
            pendingBytes += bytes;
            return;
        }
        forward(message);
    }

    private void forward(Inbound message) {
        forwarding = true;
        channel.config().setAutoRead(false);
        try {
            var timer = channel.eventLoop()
                    .schedule(
                            () -> closeOnLoop(1011, "WebSocket forwarding timed out"),
                            SEND_TIMEOUT_SECONDS,
                            TimeUnit.SECONDS);
            message.send(session)
                    .whenComplete((ignored, error) -> schedule(() -> {
                        timer.cancel(false);
                        if (closing) return;
                        if (error != null) {
                            closeOnLoop(1011, "WebSocket forwarding failed");
                            return;
                        }
                        var next = pending.pollFirst();
                        if (next == null) {
                            forwarding = false;
                            channel.config().setAutoRead(true);
                        } else {
                            pendingBytes -= next.wireBytes();
                            forward(next);
                        }
                    }));
        } catch (RuntimeException failure) {
            closeOnLoop(1011, "WebSocket forwarding failed");
        }
    }

    @Override
    public void close(int status, String reason) {
        if (closing) return;
        schedule(() -> closeOnLoop(status, reason));
    }

    private void closeOnLoop(int status, String reason) {
        if (closing) return;
        closing = true;
        if (!connected || !channel.isActive()) {
            notifySession(1006, "");
            channel.close();
            return;
        }
        int code = validCode(status) ? status : 1011;
        String detail = validReason(reason) ? reason : "";
        notifySession(code, detail);
        var timer = channel.eventLoop().schedule((Runnable) channel::close, SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        channel.writeAndFlush(new CloseWebSocketFrame(code, detail)).addListener(done -> {
            timer.cancel(false);
            channel.close();
        });
    }

    private static boolean validCode(int code) {
        return code >= 1000 && code <= 4999 && WebSocketCloseStatus.isValidStatusCode(code);
    }

    private static boolean validReason(String reason) {
        return reason != null
                && reason.length() <= 123
                && ByteBufUtil.utf8Bytes(reason) <= 123
                && reason.codePoints().noneMatch(Character::isISOControl);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        socketClosed();
        super.channelInactive(ctx);
    }

    private void socketClosed() {
        closing = true;
        pending.clear();
        notifySession(1006, "");
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        int status =
                switch (cause) {
                    case TooLongFrameException ignored -> 1009;
                    case CorruptedWebSocketFrameException malformed ->
                        malformed.closeStatus().code();
                    default -> 1011;
                };
        closeOnLoop(status, "WebSocket frame rejected");
    }

    private void notifySession(int status, String reason) {
        var previous = session;
        session = null;
        if (previous != null) closeSession(previous, status, reason);
    }

    static void closeSession(WebSocketEndpoint.Session session, int status, String reason) {
        try {
            session.close(status, reason);
        } catch (RuntimeException ignored) {
            // The transport must still close if an application cleanup callback fails.
        }
    }

    private boolean schedule(Runnable action) {
        try {
            channel.eventLoop().execute(action);
            return true;
        } catch (RejectedExecutionException closedLoop) {
            return false;
        }
    }
}
