package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class Http3VirtualThreadTest {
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
