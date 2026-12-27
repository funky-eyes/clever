package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static icu.funkye.clever.routing.RequestAbortSignal.NONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmSemanticSessionsTest {
    private static final GatewayResponse OK = new GatewayResponse(200, Map.of(), new byte[0]);
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final LlmRegistry.Route A = route("a");
    private static final LlmRegistry.Route B = route("b");
    private static final LlmSemanticSessions.Revision AUX = LlmSemanticSessions.Revision.of(route("aux"));

    private static LlmRegistry.Route route(String provider) {
        return new LlmRegistry.Route("team", "chat", "chat-id", 2, provider, 1, "http://example.test", 0, "openai");
    }

    private static LlmSemanticSessions.Session session(int index) {
        return new LlmSemanticSessions.Session(
                new LlmSemanticSessions.Key("team", "chat-id", 2, 3, "digest-" + index), 60, true);
    }

    @Test
    void noSessionWithoutAnUnambiguousIdentity() {
        var request = new icu.funkye.clever.routing.GatewayRequest(
                "POST", "/chat", "", Map.of("X-Clever-Session-ID", java.util.List.of("same")), new byte[0], null);
        var routing = new LlmSemanticRouting.Settings(
                "embedding",
                0.8,
                "a",
                LlmSemanticRouting.FailureMode.DEFAULT,
                java.util.List.of(new LlmSemanticRouting.Example("example", "a")),
                null,
                new LlmSemanticRouting.SessionAffinity(true, 60));
        var policy = new LlmRegistry.ChatPolicy(3, null, 0, null, null, null, routing, null);
        var first = LlmSemanticSessions.session(request, policy, A, "caller", "oidc:first");
        assertThat(first.key())
                .isNotEqualTo(LlmSemanticSessions.session(request, policy, A, "caller", "oidc:second")
                        .key());
        assertThat(first.key().toString()).doesNotContain("oidc:first", "same");
        assertThat(LlmSemanticSessions.session(request, policy, A, "caller", null))
                .isNull();
    }

    @Test
    void renewsOnlyLivePinsAndAnOldReplyCannotReplaceTheWinner() {
        var now = new AtomicLong(Long.MAX_VALUE - 20 * SECOND);
        var sessions = new LlmSemanticSessions(now::get);
        var key = session(0);
        var pending = sessions.match(key, A, AUX);
        assertThat(sessions.find(key)).isNull();
        assertThat(pending.accept(OK, NONE)).isSameAs(OK);
        var pin = sessions.find(key);
        assertThat(pin.target().providerId()).isEqualTo("a");
        assertThat(new LlmSemanticSessions(now::get).find(key)).isNull();
        sessions.match(key, B, AUX).accept(OK, NONE);
        assertThat(sessions.find(key)).isSameAs(pin);
        now.addAndGet(59 * SECOND);
        sessions.touch(key, pin).accept(OK, NONE);
        var delayed = sessions.touch(key, pin);
        now.addAndGet(59 * SECOND);
        assertThat(sessions.find(key)).isSameAs(pin);
        now.addAndGet(SECOND);
        assertThat(sessions.find(key)).isNull();
        delayed.accept(OK, NONE);
        assertThat(sessions.find(key)).isNull();
        sessions.match(key, B, AUX).accept(OK, NONE);
        sessions.invalidate(key, pin);
        assertThat(sessions.find(key).target().providerId()).isEqualTo("b");
    }

    @Test
    void distinctScopesCannotReuseOrInvalidateEachOthersChoices() {
        var states = new LlmSemanticSessions(() -> 0);
        var first = session(1);
        states.match(first, A, AUX).accept(OK, NONE);
        var mutable = states.find(first);
        for (var other : java.util.List.of(
                new LlmSemanticSessions.Key("other", "chat-id", 2, 3, "digest-1"),
                new LlmSemanticSessions.Key("team", "other", 2, 3, "digest-1"),
                new LlmSemanticSessions.Key("team", "chat-id", 3, 3, "digest-1"),
                new LlmSemanticSessions.Key("team", "chat-id", 2, 4, "digest-1"),
                new LlmSemanticSessions.Key("team", "chat-id", 2, 3, "digest-2"))) {
            var session = new LlmSemanticSessions.Session(other, 60, true);
            assertThat(states.find(session)).isNull();
            states.invalidate(session, mutable);
            assertThat(states.find(first)).isSameAs(mutable);
        }
    }

    @Test
    void evictsTheLeastRecentlySuccessfulEntryAndDoesNotRetainTheEndpoint() {
        var sessions = new LlmSemanticSessions(() -> 0);
        for (int i = 0; i < 4096; i++) sessions.match(session(i), A, AUX).accept(OK, NONE);
        var first = sessions.find(session(0));
        assertThat(first.target().toString() + AUX).doesNotContain("example.test");
        sessions.touch(session(0), first).accept(OK, NONE);
        // Looking up a candidate without completing a successful dispatch cannot keep it alive.
        assertThat(sessions.find(session(1))).isNotNull();
        sessions.match(session(4096), B, AUX).accept(OK, NONE);
        assertThat(sessions.find(session(1))).isNull();
        assertThat(sessions.find(session(0))).isSameAs(first);
        assertThat(sessions.find(session(4096)).target().providerId()).isEqualTo("b");
    }

    @Test
    @Timeout(15)
    void concurrentResponsesPublishOneStableWinner() throws Exception {
        var sessions = new LlmSemanticSessions(System::nanoTime);
        var key = session(0);
        var start = new CountDownLatch(1);
        var winners = java.util.concurrent.ConcurrentHashMap.newKeySet();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = java.util.stream.IntStream.range(0, 64)
                    .mapToObj(i -> pool.submit(() -> {
                        var update = sessions.match(key, (i & 1) == 0 ? A : B, AUX);
                        start.await();
                        update.accept(OK, NONE);
                        winners.add(sessions.find(key));
                        return true;
                    }))
                    .toList();
            start.countDown();
            for (var task : tasks) assertThat(task.get()).isTrue();
        }
        assertThat(winners).hasSize(1).contains(sessions.find(key));
    }

    @Test
    void publishesAStreamOnlyAfterSuccessfulTerminalDelivery() throws Exception {
        var sessions = new LlmSemanticSessions(System::nanoTime);
        var key = session(0);
        var aborted = new AtomicInteger();
        var signal = new RequestAbortSignal() {
            public boolean isAborted() {
                return true;
            }

            public CompletableFuture<Void> whenAborted() {
                return CompletableFuture.completedFuture(null);
            }
        };
        var sink = new GatewayStreamSink() {
            public void write(byte[] frame) {
                assertThat(sessions.find(key)).isNull();
            }

            public boolean isOpen() {
                return true;
            }
        };
        var failed = new GatewayResponse(502, Map.of(), new byte[0]);
        sessions.match(key, A, AUX).accept(failed, NONE);
        sessions.match(key, A, AUX).accept(OK, signal);
        assertThat(sessions.find(key)).isNull();
        var partial = GatewayResponse.stream(200, Map.of(), out -> out.writeUtf8("data: {}\n\n"));
        sessions.match(key, A, AUX).accept(partial, NONE).stream().produce(sink);
        assertThat(sessions.find(key)).isNull();
        var stream = GatewayResponse.stream(
                200,
                Map.of(),
                out -> {
                    if (out.isOpen()) out.write(OpenAiStreamChunks.DONE.clone());
                },
                aborted::incrementAndGet);
        var cancelled = sessions.match(key, A, AUX).accept(stream, NONE);
        cancelled.abortStream();
        // A late worker may still complete after its transport is cancelled.
        cancelled.stream().produce(sink);
        assertThat(sessions.find(key)).isNull();
        assertThat(aborted).hasValue(1);
        var disconnected = new GatewayStreamSink() {
            public void write(byte[] frame) throws IOException {
                throw new IOException("client closed");
            }

            public boolean isOpen() {
                return true;
            }
        };
        assertThatThrownBy(() -> sessions.match(key, A, AUX).accept(stream, NONE).stream()
                        .produce(disconnected))
                .isInstanceOf(IOException.class);
        assertThat(sessions.find(key)).isNull();
        sessions.match(key, A, AUX).accept(stream, signal).stream().produce(sink);
        assertThat(sessions.find(key)).isNull();
        sessions.match(key, A, AUX).accept(stream, NONE).stream().produce(sink);
        assertThat(sessions.find(key)).isNotNull();
    }
}
