package icu.funkye.clever.server;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.Protocol;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.TransportPhase;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.LastHttpContent;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicBoolean;

/** Per-request metrics after decoding, with a FIFO only when HTTP/1 requests overlap. */
final class HttpTransportMetricsHandler extends ChannelDuplexHandler {
    private static final int MAX_TRACKED_REQUESTS = 4096;

    private final PlatformRuntimeMetrics metrics;
    private final Protocol protocol;
    private Timing oldest;
    private ArrayDeque<Timing> pipelined;
    private Timing reading;
    private boolean recording = true;

    private static final class Timing {
        final long started;
        final String method;
        final String uri;
        final AtomicBoolean completed = new AtomicBoolean();
        long ioNanos;
        long writeStarted;
        volatile long upstreamNanos;
        int status;
        boolean finalResponse;

        Timing(long started, String method, String uri) {
            this.started = started;
            this.method = method;
            this.uri = uri;
        }
    }

    HttpTransportMetricsHandler(PlatformRuntimeMetrics metrics, Protocol protocol) {
        this.metrics = metrics;
        this.protocol = protocol;
    }

    /** Capture the request being delivered through this pipeline, including HTTP/1 pipelining. */
    static java.util.function.LongConsumer currentUpstreamRecorder(ChannelHandlerContext ctx) {
        var handler = ctx.pipeline().get(HttpTransportMetricsHandler.class);
        Timing current = handler == null ? null : handler.reading;
        return current == null ? null : value -> current.upstreamNanos = value;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        long began = metrics.startTimer();
        if (began == 0) began = System.nanoTime();
        if (msg instanceof HttpRequest request) {
            // The adjacent pipeline gate bounds buffered objects at 4096. Stop measuring rather than
            // retaining an unbounded per-connection queue if a future pipeline removes that fence.
            if (pipelined != null && pipelined.size() >= MAX_TRACKED_REQUESTS - 1) {
                recording = false;
                clearPending(true);
                metrics.accessLogDropped();
                reading = null;
            } else if (recording && began != 0) {
                reading = new Timing(
                        began, AccessLog.safeMethod(request.method().name()), AccessLog.safeUri(request.uri()));
                if (oldest == null) {
                    oldest = reading;
                } else {
                    if (pipelined == null) pipelined = new ArrayDeque<>();
                    pipelined.addLast(reading);
                }
                metrics.transportRequestStarted(protocol);
            } else if (!recording) {
                metrics.accessLogDropped();
            }
        }
        if (msg instanceof HttpContent content) {
            metrics.transportBytesRead(protocol, content.content().readableBytes());
        }
        Timing current = reading;
        try {
            ctx.fireChannelRead(msg);
        } finally {
            if (current != null) {
                current.ioNanos += Math.max(0, System.nanoTime() - began);
                if (msg instanceof LastHttpContent) {
                    metrics.observeTransport(protocol, TransportPhase.IO, current.ioNanos);
                    metrics.observeTransport(protocol, TransportPhase.READ, System.nanoTime() - current.started);
                    if (reading == current) reading = null;
                }
            }
        }
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise originalPromise) {
        Timing current = oldest;
        if (current != null
                && msg instanceof HttpResponse response
                && (response.status().code() >= 200 || response.status().code() == 101)) {
            current.finalResponse = true;
            current.status = response.status().code();
            current.writeStarted = metrics.startTimer();
        }
        boolean last = current != null && current.finalResponse && msg instanceof LastHttpContent;
        int bytes = msg instanceof HttpContent content ? content.content().readableBytes() : 0;
        ChannelPromise promise = originalPromise.isVoid() ? ctx.newPromise() : originalPromise;
        if (bytes > 0 || last) {
            promise.addListener(future -> {
                if (future.isSuccess()) {
                    metrics.transportBytesWritten(protocol, bytes);
                    if (last && current.completed.compareAndSet(false, true)) {
                        metrics.transportResponseCompleted(protocol, current.status);
                        long now = System.nanoTime();
                        long elapsed = Math.max(0, now - current.started);
                        metrics.observeTransport(protocol, TransportPhase.REQUEST, elapsed);
                        metrics.observeTransport(
                                protocol,
                                TransportPhase.REQUEST_LOCAL,
                                elapsed - Math.min(elapsed, current.upstreamNanos));
                        metrics.observeTransport(protocol, TransportPhase.WRITE, now - current.writeStarted);
                        AccessLog.record(
                                metrics,
                                protocol,
                                current.method,
                                current.uri,
                                current.status,
                                true,
                                now - current.started);
                        removeCompleted(current);
                    }
                } else if (last && current.completed.compareAndSet(false, true)) {
                    recordFailure(current);
                    removeCompleted(current);
                }
            });
        }
        ctx.write(msg, promise);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        clearPending(false);
        reading = null;
        super.channelInactive(ctx);
    }

    private void removeCompleted(Timing request) {
        // Only the oldest response can acquire a final-write listener while this channel is open.
        if (oldest == request) oldest = pipelined == null ? null : pipelined.pollFirst();
    }

    private void clearPending(boolean dropped) {
        if (oldest != null) finishUnwritten(oldest, dropped);
        oldest = null;
        if (pipelined != null) {
            for (Timing request : pipelined) finishUnwritten(request, dropped);
            pipelined.clear();
        }
    }

    private void finishUnwritten(Timing request, boolean dropped) {
        if (!request.completed.compareAndSet(false, true)) return;
        if (dropped) {
            metrics.transportTimingDropped(protocol);
            metrics.accessLogDropped();
        } else {
            recordFailure(request);
        }
    }

    private void recordFailure(Timing request) {
        metrics.transportWriteFailed(protocol);
        long now = System.nanoTime();
        metrics.observeTransport(protocol, TransportPhase.REQUEST_FAILED, now - request.started);
        AccessLog.record(metrics, protocol, request.method, request.uri, request.status, false, now - request.started);
        if (request.writeStarted != 0)
            metrics.observeTransport(protocol, TransportPhase.WRITE_FAILED, now - request.writeStarted);
    }
}
