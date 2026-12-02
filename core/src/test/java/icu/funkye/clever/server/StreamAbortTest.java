package icu.funkye.clever.server;

import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class StreamAbortTest {
    @Test
    void rejectedSubmissionRunsCleanupOnceOnAFallbackVirtualThread() throws Exception {
        var aborted = new CompletableFuture<Thread>();
        var cleanups = new AtomicInteger();
        var productions = new AtomicInteger();
        var response = GatewayResponse.stream(200, Map.of(), sink -> productions.incrementAndGet(), () -> {
            cleanups.incrementAndGet();
            aborted.complete(Thread.currentThread());
        });
        var business = new BusinessExecutor();
        business.close();

        StreamAbort.submit(business, response);

        Thread cleanup = aborted.get(3, TimeUnit.SECONDS);
        assertThat(cleanup).isNotSameAs(Thread.currentThread());
        assertThat(cleanup.isVirtual()).isTrue();
        assertThat(cleanup.join(Duration.ofSeconds(3))).isTrue();
        assertThat(cleanups.get()).isEqualTo(1);
        assertThat(productions.get()).isZero();
    }
}
