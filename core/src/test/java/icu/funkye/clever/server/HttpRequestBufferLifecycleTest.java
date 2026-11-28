package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class HttpRequestBufferLifecycleTest {
    @Test
    void releasesAdaptedDirectBufferWhileHandlerRunsAndQueuedBufferOnDisconnect() throws Exception {
        var running = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var observedBody = new AtomicReference<String>();
        var router = new Router();
        router.post("/hold", request -> {
            observedBody.set(request.bodyUtf8());
            running.countDown();
            if (!finish.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("handler did not resume");
            return GatewayResponse.empty(204);
        });
        try (var executor = new BusinessExecutor()) {
            var channel = channel(executor, router);
            try {
                FullHttpRequest active = request();
                channel.writeInbound(active);
                assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(observedBody.get()).isEqualTo("body");
                assertThat(active.refCnt()).isZero();

                FullHttpRequest queued = request();
                channel.writeInbound(queued);
                assertThat(queued.refCnt()).isOne();
                channel.close().sync();
                assertThat(queued.refCnt()).isZero();
            } finally {
                finish.countDown();
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void releasesDirectBufferIfExecutorRejectsBeforeAdaptation() {
        var executor = new BusinessExecutor();
        executor.close();
        var channel = channel(executor, new Router());
        try {
            FullHttpRequest request = request();
            channel.writeInbound(request);
            assertThat(request.refCnt()).isZero();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static EmbeddedChannel channel(BusinessExecutor executor, Router router) {
        return new EmbeddedChannel(
                new HttpRequestDispatcher(executor, new HttpSecurityGuard(CleverConfig.fromSystem()), router, "http"));
    }

    private static FullHttpRequest request() {
        var buffer = Unpooled.directBuffer(4);
        buffer.writeBytes(new byte[] {'b', 'o', 'd', 'y'});
        var request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/hold", buffer);
        request.headers().set("host", "localhost");
        return request;
    }
}
