package icu.funkye.clever.localcatalog;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.upstream.ApacheAsyncHttpTransport;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class SingleAttemptNoDefaultConcurrencyLimitTest {
    @Test
    void moreThan128RequestsCanReachThePredispatchFenceConcurrently() throws Exception {
        int count = 140;
        var entered = new CountDownLatch(count);
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 256);
        try (var serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
                var callerExecutor = Executors.newVirtualThreadPerTaskExecutor();
                var client =
                        new ApacheAsyncHttpTransport(2, Duration.ofSeconds(10), SSLContext.getDefault(), null, false)) {
            server.setExecutor(serverExecutor);
            server.createContext("/", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, 2);
                    exchange.getResponseBody().write(new byte[] {'o', 'k'});
                }
            });
            server.start();
            var request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"))
                    .GET()
                    .build();
            try {
                var tasks = new ArrayList<java.util.concurrent.Future<ApacheAsyncHttpTransport.Response>>();
                for (int i = 0; i < count; i++) {
                    tasks.add(callerExecutor.submit(() -> client.send(
                            request,
                            null,
                            Duration.ofSeconds(30),
                            16,
                            () -> {
                                assertThat(Thread.currentThread().isVirtual()).isTrue();
                                entered.countDown();
                                release.await();
                            },
                            () -> {})));
                }
                assertThat(entered.await(20, TimeUnit.SECONDS)).isTrue();
                release.countDown();
                for (var task : tasks)
                    assertThat(task.get(30, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            } finally {
                release.countDown();
                server.stop(0);
            }
        }
    }
}
