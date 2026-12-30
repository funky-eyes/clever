package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoop;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class HttpRequestDispatcherStreamTest {
    enum Delivery {
        SUCCESS,
        DISCONNECT_WHILE_QUEUED,
        INTERRUPT_WHILE_QUEUED,
        WRITE_FAILURE
    }

    enum Frame {
        UTF8,
        BORROWED,
        OWNED
    }

    @ParameterizedTest
    @EnumSource(Delivery.class)
    void pendingStreamWriteCompletesOrAbortsExactlyOnce(Delivery delivery) throws Exception {
        for (var frame : Frame.values()) checkDelivery(delivery, frame);
    }

    private static void checkDelivery(Delivery delivery, Frame frame) throws Exception {
        byte[] payload = "payload".getBytes(StandardCharsets.UTF_8);
        var loop = new WriteLoop();
        var ready = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var terminal = new CountDownLatch(1);
        var outcome = new CompletableFuture<Exception>();
        var interrupted = new CompletableFuture<Boolean>();
        var cancellations = new AtomicInteger();
        var cancelled = new CountDownLatch(1);
        var cleanups = new AtomicInteger();
        var writes = new AtomicInteger();
        var router = new Router();
        router.get("/stream", request -> {
            request.requestAborted().whenAborted().thenRun(() -> {
                cancellations.incrementAndGet();
                cancelled.countDown();
            });
            return GatewayResponse.stream(
                    200,
                    Map.of("content-type", "text/plain"),
                    sink -> {
                        ready.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("writer not released");
                        loop.writer = Thread.currentThread();
                        try {
                            switch (frame) {
                                case UTF8 -> sink.writeUtf8("payload");
                                case BORROWED -> sink.write(payload);
                                case OWNED -> sink.writeOwned(payload);
                            }
                            outcome.complete(null);
                        } catch (Exception failure) {
                            interrupted.complete(Thread.currentThread().isInterrupted());
                            outcome.complete(failure);
                            throw failure;
                        } finally {
                            loop.writer = null;
                        }
                    },
                    cleanups::incrementAndGet);
        });

        var transportFailure = new IOException("downstream failed");
        var channel = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
                if (message instanceof LastHttpContent) {
                    terminal.countDown();
                } else if (message instanceof HttpContent body) {
                    writes.incrementAndGet();
                    if (delivery == Delivery.WRITE_FAILURE) {
                        body.release();
                        promise.setFailure(transportFailure);
                        return;
                    }
                }
                ctx.write(message, promise);
            }
        });
        channel.closeFuture().addListener(ignored -> terminal.countDown());
        try (var business = new BusinessExecutor()) {
            var guard = new HttpSecurityGuard(CleverConfig.fromSystem());
            channel.pipeline().addLast(loop, "dispatch", new HttpRequestDispatcher(business, guard, router, "http"));
            var request =
                    new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/stream", Unpooled.buffer());
            request.headers().set("host", "localhost");
            channel.writeInbound(request);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            // The producer can start before channelRead returns and releases its inbound reference.
            assertThat(loop.submit(request::refCnt).get(5, TimeUnit.SECONDS)).isZero();
            HttpResponse head = channel.readOutbound();
            assertThat(head.status()).isEqualTo(HttpResponseStatus.OK);
            assertThat(HttpUtil.isTransferEncodingChunked(head)).isTrue();

            // The producer sees an active channel. Hold the dispatcher loop until its write is queued.
            loop.submit(() -> {
                        release.countDown();
                        assertThat(loop.queued.await(5, TimeUnit.SECONDS)).isTrue();
                        assertThat(outcome).isNotDone();
                        if (frame == Frame.BORROWED) payload[0] = 'X';
                        if (delivery == Delivery.INTERRUPT_WHILE_QUEUED) {
                            // As with an LLM stream deadline, interrupt the producer while its write is pending.
                            loop.writer.interrupt();
                            assertThat(interrupted.get(5, TimeUnit.SECONDS)).isTrue();
                            channel.close();
                        }
                        if (delivery == Delivery.DISCONNECT_WHILE_QUEUED) channel.close();
                        return null;
                    })
                    .get(10, TimeUnit.SECONDS);

            var failure = outcome.get(5, TimeUnit.SECONDS);
            assertThat(terminal.await(5, TimeUnit.SECONDS)).isTrue();
            boolean active = loop.submit(channel::isActive).get(5, TimeUnit.SECONDS);
            if (delivery == Delivery.SUCCESS) {
                assertThat(failure).isNull();
                assertThat(active).isTrue();
                HttpContent body = channel.readOutbound();
                try {
                    assertThat(body.content().toString(StandardCharsets.UTF_8)).isEqualTo("payload");
                    if (frame == Frame.OWNED) assertThat(body.content().array()).isSameAs(payload);
                    if (frame == Frame.BORROWED)
                        assertThat(body.content().array()).isNotSameAs(payload);
                } finally {
                    body.release();
                }
                HttpContent end = channel.readOutbound();
                try {
                    assertThat(end).isInstanceOf(LastHttpContent.class);
                    assertThat(end.content().isReadable()).isFalse();
                } finally {
                    end.release();
                }
                // Closing after a clean end must not signal an abandoned request.
                channel.close();
            } else {
                assertThat(active).isFalse();
                if (delivery == Delivery.DISCONNECT_WHILE_QUEUED) {
                    assertThat(failure).isInstanceOf(IOException.class).hasMessage("HTTP stream is closed");
                } else if (delivery == Delivery.INTERRUPT_WHILE_QUEUED) {
                    assertThat(failure).isInstanceOf(InterruptedException.class);
                } else {
                    assertThat(failure).isSameAs(transportFailure);
                }
            }
            assertThat(loop.submit(channel::isActive).get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(writes).hasValue(delivery == Delivery.SUCCESS || delivery == Delivery.WRITE_FAILURE ? 1 : 0);
            assertThat(channel.outboundMessages()).isEmpty();
        } finally {
            release.countDown();
            channel.finishAndReleaseAll();
            loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
        // TransportRequestAbort delivers the notification on a separate virtual thread.
        // Shutting down the dispatcher event loop does not join that callback.
        if (delivery != Delivery.SUCCESS)
            assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(cancellations).hasValue(delivery == Delivery.SUCCESS ? 0 : 1);
        assertThat(cleanups).hasValue(delivery == Delivery.SUCCESS ? 0 : 1);
    }

    // EmbeddedChannel's own loop treats any caller as local. A dedicated executor gives the
    // dispatcher a real event-loop thread and lets us observe submission without polling.
    private static final class WriteLoop extends DefaultEventLoop {
        final CountDownLatch queued = new CountDownLatch(1);
        volatile Thread writer;

        @Override
        public void execute(Runnable task) {
            super.execute(task);
            if (Thread.currentThread() == writer) queued.countDown();
        }
    }
}
