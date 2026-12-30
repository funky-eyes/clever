package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/** Replica-local observations; asynchronous usage rows no longer represent active requests. */
final class LlmLocalRoutingSignals {
    private final ReentrantLock lock = new ReentrantLock();

    private static final int MAX_TARGETS = 4096;
    private static final int MAX_SAMPLES = 8;
    private static final long FRESH_MS = 60_000;

    record Pending(LlmRegistry.Model model, LlmRoutingSignal.Attempt route, boolean streaming, long started) {}

    private record Target(String team, String model, String provider, long version, String providerModel) {
        static Target of(LlmRegistry.Model model, LlmRoutingSignal.Attempt route) {
            return new Target(
                    model.teamId(), model.id(), model.providerId(), route.providerVersion(), model.providerModel());
        }

        static Target of(LlmRegistry.Route route) {
            return new Target(
                    route.teamId(),
                    route.modelId(),
                    route.providerId(),
                    route.providerVersion(),
                    route.providerModel());
        }
    }

    private record Series(Target target, LlmRoutingSignal.Kind kind, boolean streaming) {}

    private record Sample(long started, long nanos) {}

    private final LinkedHashMap<Series, List<Sample>> samples = new LinkedHashMap<>(16, 0.75f, true);

    void completed(Pending pending, LlmStreamOutcome outcome, long duration, Long first) {
        lock.lock();
        try {
            if (pending.route() == null || outcome != LlmStreamOutcome.SUCCESS) return;
            long value = pending.streaming() ? first == null ? 0 : first : duration;
            if (value <= 0) return;
            var series = new Series(
                    Target.of(pending.model(), pending.route()), pending.route().kind(), pending.streaming());
            var values = samples.computeIfAbsent(series, ignored -> new ArrayList<>());
            values.add(new Sample(pending.started(), value));
            values.sort(Comparator.comparingLong(Sample::started).reversed());
            if (values.size() > MAX_SAMPLES) values.removeLast();
            if (samples.size() > MAX_TARGETS) samples.pollFirstEntry();
        } finally {
            lock.unlock();
        }
    }

    Map<String, LlmRoutingSignal> read(
            List<LlmRegistry.Route> routes,
            LlmRoutingSignal.Kind kind,
            boolean streaming,
            Iterable<Pending> pending,
            Function<LlmRegistry.Route, LlmSpendStore.Pricing> prices,
            long now) {
        lock.lock();
        try {
            var counts = new HashMap<Target, Long>();
            for (var event : pending) {
                var attempt = event.route();
                if (attempt == null || busyGroup(attempt.kind()) != busyGroup(kind)) continue;
                long age = now - event.started();
                if (age >= 0 && age < attempt.leaseMillis())
                    counts.merge(Target.of(event.model(), attempt), 1L, Long::sum);
            }
            var result = new HashMap<String, LlmRoutingSignal>();
            for (var route : routes) {
                var target = Target.of(route);
                var values = samples.get(new Series(target, kind, streaming));
                Double latency = null;
                if (values != null) {
                    double sum = 0;
                    int count = 0;
                    for (var sample : values) {
                        long age = now - sample.started();
                        if (age >= 0 && age <= FRESH_MS) {
                            sum += sample.nanos();
                            count++;
                        }
                    }
                    if (count > 0) latency = sum / count;
                }
                result.put(
                        route.providerId(),
                        new LlmRoutingSignal(prices.apply(route), latency, counts.getOrDefault(target, 0L)));
            }
            return Map.copyOf(result);
        } finally {
            lock.unlock();
        }
    }

    private static LlmRoutingSignal.Kind busyGroup(LlmRoutingSignal.Kind kind) {
        return switch (Objects.requireNonNull(kind)) {
            case DECISIONS,
                    RERANK,
                    SPEECH,
                    IMAGE_GENERATION,
                    IMAGE_EDITING,
                    TRANSCRIPTION,
                    TRANSLATION,
                    VIDEO,
                    REALTIME,
                    PASSTHROUGH -> kind;
            default -> LlmRoutingSignal.Kind.CHAT;
        };
    }
}
