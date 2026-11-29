package icu.funkye.clever.server;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class HttpTransportMetricsHandlerTest {
    @Test
    void accessLogIsSubmittedFromFinalWriteCallbackAndOmitsSecrets() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger("icu.funkye.clever.access");
        boolean originalAdditivity = logger.isAdditive();
        Level originalLevel = logger.getLevel();
        var lines = new ConcurrentLinkedQueue<String>();
        var loggingThread = new AtomicReference<Thread>();
        var logged = new CountDownLatch(1);
        var collector = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                loggingThread.set(Thread.currentThread());
                lines.add(event.getFormattedMessage());
                logged.countDown();
            }
        };
        collector.start();
        logger.setLevel(Level.INFO);
        logger.setAdditive(false);
        logger.addAppender(collector);
        try {
            var metrics = new PlatformRuntimeMetrics();
            var writes = new DelayedWrites();
            var channel = new EmbeddedChannel(
                    writes, new HttpTransportMetricsHandler(metrics, PlatformRuntimeMetrics.Protocol.HTTP1));
            try {
                var request =
                        new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/mcp?token=secret-token");
                request.headers().set("Authorization", "Bearer secret-value");
                channel.writeInbound(request);
                ReferenceCountUtil.release(channel.readInbound());
                channel.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
                assertThat(lines).isEmpty();
                writes.complete(true);
                channel.runPendingTasks();
                assertThat(logged.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(loggingThread.get()).isSameAs(Thread.currentThread());
                assertThat(lines)
                        .singleElement()
                        .asString()
                        .contains(
                                "protocol=http1",
                                "method=POST",
                                "uri=/mcp",
                                "status=200",
                                "outcome=complete",
                                "duration_ms=")
                        .doesNotContain("secret-token", "secret-value", "Authorization");
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            logger.detachAppender(collector);
            logger.setAdditive(originalAdditivity);
            logger.setLevel(originalLevel);
            collector.stop();
        }
    }

    @Test
    void accessUrisExcludeQueryAndCannotForgeLogLines() {
        assertThat(AccessLog.safeUri("/mcp/路径?token=secret")).isEqualTo("/mcp/路径");
        assertThat(AccessLog.safeUri("/foo\r\n forged#fragment")).isEqualTo("/foo___forged");
        assertThat(AccessLog.safeUri("http://user:secret@example.test/path")).isEqualTo("-");
        assertThat(AccessLog.safeUri(null)).isEqualTo("-");
        assertThat(AccessLog.safeUri("/" + "x".repeat(3000))).hasSize(2051).endsWith("...");
    }

    @Test
    void pipelinedRequestsAreCountedOnlyWhenTheirFinalWritesComplete() {
        var metrics = new PlatformRuntimeMetrics();
        var writes = new DelayedWrites();
        var channel = new EmbeddedChannel(
                writes, new HttpTransportMetricsHandler(metrics, PlatformRuntimeMetrics.Protocol.HTTP1));
        try {
            for (int i = 0; i < 2; i++) {
                channel.writeInbound(new DefaultFullHttpRequest(
                        HttpVersion.HTTP_1_1, HttpMethod.POST, "/secret/" + i, Unpooled.wrappedBuffer(new byte[] {1, 2
                        })));
                ReferenceCountUtil.release(channel.readInbound());
            }
            channel.writeAndFlush(new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.wrappedBuffer(new byte[] {1, 2, 3})));
            assertThat(metrics.prometheus())
                    .contains("clever_transport_duration_seconds_count{protocol=\"http1\",phase=\"request\"} 0");
            writes.complete(true);
            channel.runPendingTasks();
            assertThat(metrics.prometheus())
                    .contains("clever_transport_duration_seconds_count{protocol=\"http1\",phase=\"request\"} 1");
            channel.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
            writes.complete(false);
            channel.runPendingTasks();
            String text = metrics.prometheus();
            assertThat(text)
                    .contains("clever_transport_duration_seconds_count{protocol=\"http1\",phase=\"request\"} 1")
                    .contains("clever_transport_duration_seconds_count{protocol=\"http1\",phase=\"request_local\"} 1")
                    .contains("clever_transport_duration_seconds_count{protocol=\"http1\",phase=\"request_failed\"} 1")
                    .contains("clever_transport_duration_seconds_count{protocol=\"http1\",phase=\"write_failed\"} 1")
                    .contains("clever_transport_requests_in_flight{protocol=\"http1\"} 0")
                    .contains("clever_transport_responses_total{protocol=\"http1\",status_class=\"2xx\"} 1")
                    .contains("clever_transport_request_body_bytes_total{protocol=\"http1\"} 4")
                    .contains("clever_transport_response_body_bytes_total{protocol=\"http1\"} 3")
                    .contains("clever_transport_response_write_failures_total{protocol=\"http1\"} 1")
                    .doesNotContain("/secret/");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void pipelinedRequestsKeepTheirOwnUpstreamTimeUntilFinalWrite() {
        var metrics = new PlatformRuntimeMetrics();
        var writes = new DelayedWrites();
        var recorders = new ArrayList<java.util.function.LongConsumer>();
        var capture = new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object message) {
                recorders.add(HttpTransportMetricsHandler.currentUpstreamRecorder(ctx));
                ctx.fireChannelRead(message);
            }
        };
        var channel = new EmbeddedChannel(
                writes, new HttpTransportMetricsHandler(metrics, PlatformRuntimeMetrics.Protocol.HTTP1), capture);
        try {
            for (int i = 0; i < 2; i++) {
                channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/mcp"));
                ReferenceCountUtil.release(channel.readInbound());
            }
            assertThat(recorders).hasSize(2).doesNotContainNull();
            recorders.get(0).accept(Long.MAX_VALUE);
            recorders.get(1).accept(0);
            channel.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
            writes.complete(true);
            channel.runPendingTasks();
            assertThat(metrics.prometheus())
                    .contains("clever_transport_duration_seconds_sum{protocol=\"http1\",phase=\"request_local\"} 0.0");
            channel.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
            writes.complete(true);
            channel.runPendingTasks();
            assertThat(metrics.prometheus())
                    .contains("clever_transport_duration_seconds_count{protocol=\"http1\",phase=\"request_local\"} 2")
                    .doesNotContain(
                            "clever_transport_duration_seconds_sum{protocol=\"http1\",phase=\"request_local\"} 0.0\n");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void closingHttp2StreamRecordsOneFailureEvenWhenFinalWriteCompletesLater() {
        var metrics = new PlatformRuntimeMetrics();
        var writes = new DelayedWrites();
        var channel = new EmbeddedChannel(
                writes, new HttpTransportMetricsHandler(metrics, PlatformRuntimeMetrics.Protocol.HTTP2));
        try {
            channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/mcp"));
            ReferenceCountUtil.release(channel.readInbound());
            channel.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
            channel.close().syncUninterruptibly();
            writes.complete(false);
            channel.runPendingTasks();
            assertThat(metrics.prometheus())
                    .contains("clever_transport_duration_seconds_count{protocol=\"http2\",phase=\"request_failed\"} 1")
                    .contains("clever_transport_duration_seconds_count{protocol=\"http2\",phase=\"request\"} 0")
                    .contains("clever_transport_requests_in_flight{protocol=\"http2\"} 0");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static final class DelayedWrites extends ChannelOutboundHandlerAdapter {
        private final ArrayDeque<Pending> pending = new ArrayDeque<>();

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            pending.add(new Pending(msg, promise));
        }

        void complete(boolean success) {
            Pending item = pending.removeFirst();
            ReferenceCountUtil.release(item.message());
            if (success) item.promise().setSuccess();
            else item.promise().setFailure(new IllegalStateException("test write failure"));
        }

        private record Pending(Object message, ChannelPromise promise) {}
    }
}
