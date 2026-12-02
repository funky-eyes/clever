package icu.funkye.clever.server;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.Router;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http3.DefaultHttp3DataFrame;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import io.netty.handler.codec.http3.Http3DataFrame;
import io.netty.handler.codec.http3.Http3HeadersFrame;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class Http3VirtualThreadTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void requestBodyPreservesExactBytesAcrossDataFrames(boolean split) throws Exception {
        byte[] expected = {0, 1, (byte) 0x80, 3, (byte) 0xff, 5, 6};
        var received = new CompletableFuture<byte[]>();
        var router = new Router();
        router.post("/mcp", request -> {
            received.complete(request.body());
            return GatewayResponse.text(200, "ok");
        });
        try (var business = new BusinessExecutor()) {
            var dispatcher =
                    new Http3RequestDispatcher(8, business, new HttpSecurityGuard(CleverConfig.fromSystem()), router);
            var channel = new EmbeddedChannel(dispatcher);
            try {
                var context = channel.pipeline().context(dispatcher);
                var head = new DefaultHttp3HeadersFrame();
                head.headers()
                        .method("POST")
                        .scheme("https")
                        .authority("localhost")
                        .path("/mcp");
                dispatcher.channelRead(context, head);
                if (split) {
                    var first =
                            new DefaultHttp3DataFrame(Unpooled.directBuffer(4).writeBytes(expected, 0, 4));
                    dispatcher.channelRead(context, first);
                    assertThat(first.refCnt()).isZero();
                }
                int offset = split ? 4 : 0;
                int remaining = expected.length - offset;
                var last = new DefaultHttp3DataFrame(Unpooled.directBuffer(remaining + 1)
                        .writeByte(0x55)
                        .writeBytes(expected, offset, remaining)
                        .skipBytes(1));
                dispatcher.channelRead(context, last);
                assertThat(last.refCnt()).isZero();
                assertThat(received).isNotDone();
                dispatcher.channelInputClosed(context);
                assertThat(received.get(3, TimeUnit.SECONDS)).containsExactly(expected);

                // The route observes the body before it returns the response, so drain the response callback too.
                business.close();
                channel.runPendingTasks();
                Http3HeadersFrame responseHeaders = channel.readOutbound();
                Http3DataFrame responseBody = channel.readOutbound();
                try {
                    assertThat(responseHeaders).isNotNull();
                    assertThat(responseHeaders.headers().status().toString()).isEqualTo("200");
                    assertThat(responseBody).isNotNull();
                    assertThat(responseBody.content().toString(StandardCharsets.UTF_8))
                            .isEqualTo("ok");
                } finally {
                    ReferenceCountUtil.release(responseBody);
                }
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void oversizedHttp3RequestUsesProblemJson() {
        try (var business = new BusinessExecutor()) {
            var dispatcher = new Http3RequestDispatcher(
                    8, business, new HttpSecurityGuard(CleverConfig.fromSystem()), new Router());
            var channel = new EmbeddedChannel(dispatcher);
            try {
                var context = channel.pipeline().context(dispatcher);
                var headers = new DefaultHttp3HeadersFrame();
                headers.headers()
                        .method("POST")
                        .scheme("https")
                        .authority("localhost")
                        .path("/mcp");
                dispatcher.channelRead(context, headers);
                dispatcher.channelRead(
                        context, new DefaultHttp3DataFrame(Unpooled.copiedBuffer("1234", StandardCharsets.UTF_8)));
                dispatcher.channelRead(
                        context, new DefaultHttp3DataFrame(Unpooled.copiedBuffer("56789", StandardCharsets.UTF_8)));
                dispatcher.channelInputClosed(context);

                Http3HeadersFrame responseHeaders = channel.readOutbound();
                Http3DataFrame responseBody = channel.readOutbound();
                try {
                    assertThat(responseHeaders.headers().status().toString()).isEqualTo("413");
                    assertThat(responseHeaders.headers().get("content-type"))
                            .isEqualTo("application/problem+json; charset=utf-8");
                    assertThat(responseBody.content().toString(StandardCharsets.UTF_8))
                            .contains("\"code\":\"request_too_large\"")
                            .contains("\"status\":413");
                } finally {
                    responseBody.release();
                }
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void failedHttp3WriteLogsPathWithoutQuery() {
        var logger = (Logger) LoggerFactory.getLogger("icu.funkye.clever.access");
        var lines = new ConcurrentLinkedQueue<String>();
        var collector = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                lines.add(event.getFormattedMessage());
            }
        };
        collector.start();
        logger.addAppender(collector);
        try (var business = new BusinessExecutor()) {
            var dispatcher = new Http3RequestDispatcher(
                    65536, business, new HttpSecurityGuard(CleverConfig.fromSystem()), new Router());
            var channel = new EmbeddedChannel(dispatcher);
            try {
                var headers = new DefaultHttp3HeadersFrame();
                headers.headers()
                        .method("GET")
                        .scheme("https")
                        .authority("localhost")
                        .path("/mcp?token=secret");
                dispatcher.channelRead(channel.pipeline().context(dispatcher), headers);
                channel.close();
                assertThat(lines)
                        .singleElement()
                        .asString()
                        .contains("protocol=http3", "uri=/mcp", "outcome=write_failed")
                        .doesNotContain("token=secret");
            } finally {
                channel.finishAndReleaseAll();
            }
        } finally {
            logger.detachAppender(collector);
            collector.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedHttp3ResponseWriteAbortsAndRecordsFailure(boolean failHeaders) throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        var requestAbort = new CompletableFuture<RequestAbortSignal>();
        var router = new Router();
        router.get("/mcp", request -> {
            requestAbort.complete(request.requestAborted());
            return GatewayResponse.text(200, "ok");
        });
        var failure = new IOException("test HTTP/3 write failure");
        var failedWrite = new AtomicReference<ChannelPromise>();
        var writes = new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                if (failHeaders ? msg instanceof Http3HeadersFrame : msg instanceof Http3DataFrame) {
                    ReferenceCountUtil.release(msg);
                    failedWrite.set(promise);
                    promise.setFailure(failure);
                } else {
                    ctx.write(msg, promise);
                }
            }
        };
        try (var business = new BusinessExecutor()) {
            var dispatcher = new Http3RequestDispatcher(
                    65536, business, new HttpSecurityGuard(CleverConfig.fromSystem()), router, metrics);
            var channel = new EmbeddedChannel(writes, dispatcher);
            try {
                var headers = new DefaultHttp3HeadersFrame();
                headers.headers()
                        .method("GET")
                        .scheme("https")
                        .authority("localhost")
                        .path("/mcp");
                var context = channel.pipeline().context(dispatcher);
                dispatcher.channelRead(context, headers);
                dispatcher.channelInputClosed(context);
                var signal = requestAbort.get(3, TimeUnit.SECONDS);
                business.close();
                channel.runPendingTasks();

                assertThat(failedWrite.get()).isNotNull();
                assertThat(failedWrite.get().cause()).isSameAs(failure);
                assertThat(signal.isAborted()).isTrue();
                assertThat(metrics.prometheus())
                        .contains(
                                "clever_transport_duration_seconds_count{protocol=\"http3\",phase=\"write_failed\"} 1")
                        .contains("clever_transport_response_write_failures_total{protocol=\"http3\"} 1")
                        .contains("clever_transport_responses_total{protocol=\"http3\",status_class=\"2xx\"} 0");
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void decodedHttp3RequestDispatchesOnAVirtualThread() throws Exception {
        var called = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var virtual = new AtomicBoolean();
        var router = new Router();
        router.post("/mcp", request -> {
            virtual.set(Thread.currentThread().isVirtual());
            called.countDown();
            release.await(3, TimeUnit.SECONDS);
            return GatewayResponse.text(200, "ok");
        });
        try (var business = new BusinessExecutor()) {
            var dispatcher = new Http3RequestDispatcher(
                    65536, business, new HttpSecurityGuard(CleverConfig.fromSystem()), router);
            var channel = new EmbeddedChannel(dispatcher);
            try {
                var headers = new DefaultHttp3HeadersFrame();
                headers.headers()
                        .method("POST")
                        .scheme("https")
                        .authority("localhost")
                        .path("/mcp");
                var context = channel.pipeline().context(dispatcher);
                dispatcher.channelRead(context, headers);
                dispatcher.channelInputClosed(context);
                assertThat(called.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(virtual).isTrue();
                channel.close();
            } finally {
                release.countDown();
                channel.finishAndReleaseAll();
            }
        }
    }
}
