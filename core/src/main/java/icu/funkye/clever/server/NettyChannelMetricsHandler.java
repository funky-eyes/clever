package icu.funkye.clever.server;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

import java.util.Objects;

/** Per-channel lifecycle probe with a fixed, low-cardinality channel kind. */
final class NettyChannelMetricsHandler extends ChannelInboundHandlerAdapter {
    private final PlatformRuntimeMetrics metrics;
    private final String kind;
    private boolean active;

    NettyChannelMetricsHandler(PlatformRuntimeMetrics metrics, String kind) {
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.kind = Objects.requireNonNull(kind, "kind");
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        if (!active) {
            active = true;
            metrics.nettyChannelOpened(kind);
        }
        ctx.fireChannelActive();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (active) {
            active = false;
            metrics.nettyChannelClosed(kind);
        }
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        metrics.nettyChannelException(kind);
        ctx.fireExceptionCaught(cause);
    }
}
