package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/** Per-gateway choices. Only successful completions publish or refresh a match. */
final class LlmSemanticSessions {
    private final ReentrantLock lock = new ReentrantLock();

    private static final int CAPACITY = 4096;
    private final LinkedHashMap<Key, Pin> pins = new LinkedHashMap<>();
    private final LongSupplier clock;

    LlmSemanticSessions(LongSupplier clock) {
        this.clock = clock;
    }

    record Key(String teamId, String modelId, long modelVersion, long policyVersion, String digest) {}

    record Session(Key key, int ttlSeconds, boolean create) {}

    static Session session(
            GatewayRequest request,
            LlmRegistry.ChatPolicy policy,
            LlmRegistry.Route route,
            String credential,
            String identity) {
        var settings = policy.semanticRouting();
        if (settings == null
                || settings.sessionAffinity() == null
                || !settings.sessionAffinity().enabled()) return null;
        var primary = request.headerValues(LlmTargetSelection.SESSION_HEADER);
        var alternate = request.headerValues("X-Aisix-Session-ID");
        if (primary.isEmpty() && alternate.isEmpty()) return null;
        if (!primary.isEmpty() && !alternate.isEmpty())
            throw OpenAiApi.Failure.invalid(null, "Send only one session ID header.");
        String id = LlmTargetSelection.sessionId(primary.isEmpty() ? alternate : primary);
        // A verified external identity may have no lossless cache key.
        if (identity == null) return null;
        String owner = StableKeyHash.composite(credential, identity);
        String digest = StableKeyHash.composite(owner, StableKeyHash.composite(route.alias(), id));
        var key = new Key(route.teamId(), route.modelId(), route.modelVersion(), policy.version(), digest);
        boolean create = !request.headerValues("X-Claude-Code-Request-Class").contains("auxiliary");
        return new Session(key, settings.sessionAffinity().ttlSeconds(), create);
    }

    // Never retain request bodies, raw session IDs, credentials, URLs or route descriptors in the map.
    record Revision(String modelId, long modelVersion, String providerId, long providerVersion, String endpoint) {
        static Revision of(LlmRegistry.Route route) {
            return new Revision(
                    route.modelId(),
                    route.modelVersion(),
                    route.providerId(),
                    route.providerVersion(),
                    StableKeyHash.composite(route.baseUrl(), Objects.toString(route.providerModel(), "")));
        }
    }

    static final class Pin {
        private final Revision target;
        private final Revision auxiliary;
        private long expiresAt;

        Pin(Revision target, Revision auxiliary) {
            this.target = target;
            this.auxiliary = auxiliary;
        }

        Revision target() {
            return target;
        }

        Revision auxiliary() {
            return auxiliary;
        }
    }

    Pin find(Session session) {
        lock.lock();
        try {
            var pin = pins.get(session.key());
            if (pin != null && clock.getAsLong() - pin.expiresAt >= 0) {
                pins.remove(session.key());
                return null;
            }
            return pin;
        } finally {
            lock.unlock();
        }
    }

    void invalidate(Session session, Pin observed) {
        lock.lock();
        try {
            pins.remove(session.key(), observed);
        } finally {
            lock.unlock();
        }
    }

    Update match(Session session, LlmRegistry.Route selected, Revision auxiliary) {
        var candidate = new Pin(Revision.of(selected), auxiliary);
        return new Update(() -> complete(session, null, candidate));
    }

    Update touch(Session session, Pin observed) {
        return new Update(() -> complete(session, observed, observed));
    }

    private void complete(Session session, Pin expected, Pin next) {
        lock.lock();
        try {
            // A late reply cannot replace another winner, renew an expired entry or resurrect a discarded one.
            if (find(session) != expected) return;
            next.expiresAt = clock.getAsLong() + TimeUnit.SECONDS.toNanos(session.ttlSeconds());
            pins.putLast(session.key(), next);
            if (pins.size() > CAPACITY) pins.pollFirstEntry();
        } finally {
            lock.unlock();
        }
    }

    record Update(Runnable complete) {
        GatewayResponse accept(GatewayResponse response, RequestAbortSignal abort) {
            if (response.status() != 200) return response;
            if (!response.streaming()) {
                if (!abort.isAborted()) complete.run();
                return response;
            }
            var finished = new AtomicBoolean();
            return GatewayResponse.stream(
                    200,
                    response.headers(),
                    sink -> {
                        var observed = new GatewayStreamSink() {
                            private boolean done;

                            @Override
                            public void write(byte[] frame) throws Exception {
                                sink.write(frame);
                                done = Arrays.equals(frame, OpenAiStreamChunks.DONE);
                            }

                            @Override
                            public boolean isOpen() {
                                return sink.isOpen();
                            }
                        };
                        response.stream().produce(observed);
                        if (observed.done && !abort.isAborted() && finished.compareAndSet(false, true)) complete.run();
                    },
                    () -> {
                        finished.set(true);
                        response.abortStream();
                    });
        }
    }
}
