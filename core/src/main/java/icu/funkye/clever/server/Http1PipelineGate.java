package icu.funkye.clever.server;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;

import java.util.ArrayDeque;

/** Keeps aggregator-generated responses in the same order as application responses. */
final class Http1PipelineGate extends ChannelInboundHandlerAdapter {
    private static final int MAX_BUFFERED_BYTES = 1024 * 1024;
    private static final int MAX_BUFFERED_OBJECTS = 4096;
    private final boolean websocketEnabled;
    private final ArrayDeque<Object> waiting = new ArrayDeque<>();
    private ChannelHandlerContext context;
    private boolean responsePending;
    private boolean draining;
    private boolean pausedReads;
    private boolean upgrading;
    private boolean upgradeAccepted;
    private int bufferedBytes;

    Http1PipelineGate() {
        this(false);
    }

    Http1PipelineGate(boolean websocketEnabled) {
        this.websocketEnabled = websocketEnabled;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        context = ctx;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object message) {
        if (upgrading) {
            ReferenceCountUtil.release(message);
            if (upgradeAccepted) ctx.close();
            return;
        }
        if (!responsePending && waiting.isEmpty()) {
            forward(message);
            return;
        }
        int bytes = message instanceof HttpContent content ? content.content().readableBytes() : 0;
        if (waiting.size() >= MAX_BUFFERED_OBJECTS || bytes > MAX_BUFFERED_BYTES - bufferedBytes) {
            ReferenceCountUtil.release(message);
            ctx.close();
            return;
        }
        waiting.addLast(message);
        bufferedBytes += bytes;
        if ((waiting.size() >= MAX_BUFFERED_OBJECTS / 2 || bufferedBytes >= MAX_BUFFERED_BYTES / 2)
                && ctx.channel().config().isAutoRead()) {
            pausedReads = true;
            ctx.channel().config().setAutoRead(false);
        }
    }

    void responseComplete() {
        responsePending = false;
        if (draining || !context.channel().isActive()) return;
        draining = true;
        try {
            while (!responsePending && !waiting.isEmpty() && context.channel().isActive()) {
                Object message = waiting.removeFirst();
                if (message instanceof HttpContent content)
                    bufferedBytes -= content.content().readableBytes();
                forward(message);
            }
            if (pausedReads
                    && !responsePending
                    && waiting.isEmpty()
                    && context.channel().isActive()) {
                pausedReads = false;
                context.channel().config().setAutoRead(true);
            }
        } finally {
            draining = false;
        }
    }

    boolean startUpgrade() {
        if (upgrading || !responsePending || !waiting.isEmpty()) return false;
        upgrading = true;
        upgradeAccepted = true;
        return true;
    }

    private void forward(Object message) {
        if (websocketEnabled
                && message instanceof HttpRequest request
                && Http1WebSocketUpgrade.matches(request)
                && Http1WebSocketUpgrade.invalidFraming(request)) {
            upgrading = true;
            responsePending = true;
            ReferenceCountUtil.release(message);
            Http1WebSocketUpgrade.reject(context, Http1WebSocketUpgrade.badHandshake());
            return;
        }
        if (message instanceof LastHttpContent) responsePending = true;
        context.fireChannelRead(message);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        while (!waiting.isEmpty()) ReferenceCountUtil.release(waiting.removeFirst());
        bufferedBytes = 0;
        super.channelInactive(ctx);
    }
}
