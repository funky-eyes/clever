package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code beforeSend} recheck that fails after usage admission must settle the admitted attempt exactly once, without
 * reaching the provider, and must rethrow the recheck failure unchanged.
 */
final class LlmDispatchDeadlineTest {
    private static final LlmUsageStore.Key KEY = new LlmUsageStore.Key("synthetic", 1);
    private static final LlmRegistry.Model MODEL =
            new LlmRegistry.Model("id", "team", "embedding", "provider", "synthetic-model", true, 0);

    /** Records the single admitted attempt and refuses every other store interaction. */
    private static final class RecordingUsageStore implements LlmUsageStore {
        int begun;
        final List<LlmStreamOutcome> outcomes = new java.util.ArrayList<>();

        @Override
        public boolean begin(
                LlmUsageStore.Key key,
                String credentialId,
                LlmRegistry.Model model,
                boolean streaming,
                long startedMillis) {
            assertEquals(KEY, key);
            assertEquals("credential", credentialId);
            assertSame(MODEL, model);
            assertFalse(streaming);
            begun++;
            return true;
        }

        @Override
        public boolean finish(
                LlmUsageStore.Key key,
                LlmStreamOutcome outcome,
                Counts counts,
                long durationNanos,
                Long firstContentNanos) {
            throw new AssertionError("non-refundable settlement");
        }

        @Override
        public boolean finish(
                LlmUsageStore.Key key,
                LlmStreamOutcome outcome,
                Counts counts,
                long durationNanos,
                Long firstContentNanos,
                boolean refundableAttempt) {
            assertEquals(KEY, key);
            assertNull(counts, "nothing was dispatched, so no token counts can be reported");
            assertNull(firstContentNanos, "nothing was dispatched, so no content was received");
            assertTrue(durationNanos >= 0);
            outcomes.add(outcome);
            assertTrue(refundableAttempt);
            return true;
        }

        @Override
        public Aggregate aggregate(String team, String caller, String model, String provider) {
            throw new AssertionError("aggregate");
        }
    }

    @ParameterizedTest
    @CsvSource({
        "true,false,false,TIMEOUT",
        "false,false,false,UPSTREAM_ERROR",
        "false,true,false,TIMEOUT",
        "true,false,true,CLIENT_CLOSED"
    })
    void settlesFailedEmbeddingRecheckOnceWithoutDispatch(
            boolean expired, boolean explicitTimeout, boolean cancel, LlmStreamOutcome expected) throws Exception {
        var aborted = new CompletableFuture<Void>();
        var signal = new RequestAbortSignal() {
            @Override
            public boolean isAborted() {
                return aborted.isDone();
            }

            @Override
            public CompletionStage<Void> whenAborted() {
                return aborted.minimalCompletionStage();
            }
        };
        var hits = new AtomicInteger();
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/", exchange -> {
            try (exchange) {
                hits.incrementAndGet();
                exchange.sendResponseHeaders(503, -1);
            }
        });
        provider.start();
        var store = new RecordingUsageStore();
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(2));
                var adapter = new OpenAiChatAdapter(
                        http, Duration.ofSeconds(2), 4096, 4096, PlatformRuntimeMetrics.disabled(), store)) {
            var request = OpenAiEmbeddings.request(
                    "{\"input\":\"sample\",\"model\":\"embedding\"}".getBytes(StandardCharsets.UTF_8));
            var base = URI.create("http://127.0.0.1:" + provider.getAddress().getPort());
            Exception failure =
                    explicitTimeout ? new HttpTimeoutException("expired") : new InterruptedException("interrupted");
            long deadline =
                    System.nanoTime() + (expired ? -1 : Duration.ofMinutes(1).toNanos());
            var thrown = assertThrows(
                    Exception.class,
                    () -> adapter.embedGoogle(
                            request, MODEL, base, "fixture", signal, KEY, "credential", deadline, () -> {
                                assertEquals(1, store.begun);
                                if (cancel) aborted.complete(null);
                                throw failure;
                            }));
            assertSame(failure, thrown);
            assertEquals(1, store.begun);
            assertEquals(List.of(expected), store.outcomes);
            assertEquals(0, hits.get());
        } finally {
            provider.stop(0);
        }
    }
}
