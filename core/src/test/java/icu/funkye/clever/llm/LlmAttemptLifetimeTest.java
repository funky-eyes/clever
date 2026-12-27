package icu.funkye.clever.llm;

import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.net.http.HttpHeaders;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

class LlmAttemptLifetimeTest {
    private static final TelemetryTracer TELEMETRY = TelemetryTracer.disabled();
    private static final HttpHeaders JSON =
            HttpHeaders.of(Map.of("Content-Type", List.of("application/json")), (k, v) -> true);

    @Test
    void suspensionDuringDispatchKeepsAllAttemptValuesLocalToTheCall() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int first = 0; first < 65536; first += 64) {
                var jobs = new ArrayList<Future<Void>>();
                for (int i = 0; i < 64; i++) {
                    int index = first + i;
                    jobs.add(executor.submit(() -> {
                        exercise(index);
                        return null;
                    }));
                }
                for (var job : jobs) job.get();
            }
        }
    }

    @Test
    void exceptionsRestoreTheOuterCorrelationAndNewThreadsRequireExplicitHandoff() throws Exception {
        var outer = new LlmRequestExplanation("outer", null);
        var inner = new LlmRequestExplanation("inner", null);
        var failure = new java.io.IOException("stop");
        assertNull(LlmRequestExplanation.currentOrNull());
        assertThrows(java.util.NoSuchElementException.class, LlmRequestExplanation::current);
        outer.call(() -> {
            assertSame(outer, LlmRequestExplanation.current());
            assertSame(
                    failure,
                    assertThrows(
                            java.io.IOException.class,
                            () -> inner.call(() -> {
                                assertEquals(
                                        "inner", LlmRequestExplanation.current().requestId());
                                throw failure;
                            })));
            assertEquals("outer", LlmRequestExplanation.current().requestId());
            try (var child = Executors.newVirtualThreadPerTaskExecutor()) {
                assertNull(child.submit(LlmRequestExplanation::currentOrNull).get());
            }
            return null;
        });
        assertNull(LlmRequestExplanation.currentOrNull());
    }

    private static void unbound() {
        assertSame(LlmInstructionPolicy.LEGACY, LlmInstructionPolicy.current());
        assertFalse(LlmProviderThrottle.readsBody(429, JSON));
        assertNull(LlmTargetTimeouts.currentStream());
        assertEquals(0L, LlmTargetTimeouts.currentDeadline(0L));
    }

    private static void exercise(int n) throws Exception {
        unbound();
        var budget = new LlmTargetTimeouts.Budget(10000000L + n, 1000000L + n, 100L);
        var policy = n % 3 == 0 ? LlmInstructionPolicy.PRESERVE : LlmInstructionPolicy.AS_USER;
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 5000, null, null, null, false);
        var response = LlmRateLimitHeaders.capture(
                true,
                () -> budget.call(() -> policy.call(() -> LlmUsageAttempt.withRoute(
                        route,
                        TELEMETRY,
                        "openai",
                        () -> LlmProviderThrottle.inspectOpenAi("openai", () -> {
                            if ((n & 3) == 0) {
                                if ((n & 4) == 0) Thread.yield();
                                else LockSupport.parkNanos(10000L);
                            }
                            assertSame(budget, LlmTargetTimeouts.currentStream());
                            assertEquals(1000000L + n, LlmTargetTimeouts.currentDeadline(-1));
                            assertSame(policy, LlmInstructionPolicy.current());
                            assertTrue(LlmProviderThrottle.readsBody(429, JSON));
                            LlmRateLimitHeaders.admitted(new LlmQuotaStore.RequestWindow(100000, n, 59));
                            return GatewayResponse.text(200, "ok");
                        })))));
        assertEquals(String.valueOf(n), response.headers().get("x-ratelimit-remaining-requests"));
        unbound();
    }
}
