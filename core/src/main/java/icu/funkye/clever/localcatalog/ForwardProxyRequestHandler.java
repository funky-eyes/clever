package icu.funkye.clever.localcatalog;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.util.AttributeKey;

/** Writes the selected target in HTTP absolute-form for a forward-only proxy. */
@ChannelHandler.Sharable
final class ForwardProxyRequestHandler extends ChannelOutboundHandlerAdapter {
    static final AttributeKey<String> TARGET = AttributeKey.valueOf(ForwardProxyRequestHandler.class, "target");

    static void setTarget(Channel channel, String target) {
        if (!channel.eventLoop().inEventLoop()) throw new IllegalStateException("event loop required");
        if (!channel.attr(TARGET).compareAndSet(null, target)) {
            throw new IllegalStateException("proxy target already set");
        }
    }

    @Override
    public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
        if (message instanceof HttpRequest request) {
            String target = context.channel().attr(TARGET).getAndSet(null);
            if (target == null) {
                io.netty.util.ReferenceCountUtil.release(message);
                promise.setFailure(new IllegalStateException("missing proxy target"));
                return;
            }
            request.setUri(target);
        }
        context.write(message, promise);
    }
}
