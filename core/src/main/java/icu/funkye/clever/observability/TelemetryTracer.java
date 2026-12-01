package icu.funkye.clever.observability;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.upstream.ApacheHttpRuntime;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Dependency-free W3C trace-context propagation and span lifecycle manager. */
public final class TelemetryTracer implements AutoCloseable {
    public static final int SPAN_KIND_INTERNAL = 1;
    public static final int SPAN_KIND_SERVER = 2;
    public static final int SPAN_KIND_CLIENT = 3;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final TraceSpanExporter NOOP_EXPORTER = span -> {};

    private final boolean enabled;
    private final double sampleRatio;
    private final TraceSpanExporter exporter;
    private final ThreadLocal<TraceContext> current = new ThreadLocal<>();

    public TelemetryTracer(boolean enabled, double sampleRatio, TraceSpanExporter exporter) {
        if (!Double.isFinite(sampleRatio) || sampleRatio < 0.0 || sampleRatio > 1.0) {
            throw new IllegalArgumentException("sampleRatio must be between 0 and 1");
        }
        this.enabled = enabled;
        this.sampleRatio = sampleRatio;
        this.exporter = Objects.requireNonNull(exporter, "exporter");
    }

    public static TelemetryTracer disabled() {
        return new TelemetryTracer(false, 0.0, NOOP_EXPORTER);
    }

    public static TelemetryTracer fromSystem(PlatformRuntimeMetrics metrics) {
        return fromSystem(metrics, null);
    }

    public static TelemetryTracer fromSystem(PlatformRuntimeMetrics metrics, ApacheHttpRuntime runtime) {
        TelemetrySettings settings = TelemetrySettings.fromSystem();
        if (!settings.enabled()) return disabled();
        return new TelemetryTracer(true, settings.sampleRatio(), new OtlpHttpTraceExporter(settings, metrics, runtime));
    }

    public boolean enabled() {
        return enabled;
    }

    public SpanScope startServerSpan(GatewayRequest request, String method, String routeTemplate) {
        if (!enabled) return SpanScope.noop();
        TraceContext remote = request == null
                ? null
                : TraceContext.parse(request.header("traceparent"), request.header("tracestate"));
        String traceId = remote == null ? randomHex(16) : remote.traceId();
        boolean sampled = remote == null ? shouldSample(traceId) : remote.sampled() && shouldSample(traceId);
        String spanId = randomHex(8);
        String traceState = remote == null ? null : remote.traceState();
        TraceContext context = new TraceContext(traceId, spanId, (byte) (sampled ? 1 : 0), traceState);
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("http.request.method", safeMethod(method));
        attributes.put("http.route", safeRoute(routeTemplate));
        return start(
                context,
                remote == null ? null : remote.spanId(),
                "HTTP " + safeMethod(method) + " " + safeRoute(routeTemplate),
                SPAN_KIND_SERVER,
                attributes);
    }

    public SpanScope startClientSpan(String name, Map<String, ?> attributes) {
        return clientSpan(name, attributes, true);
    }

    /** Capture the current parent without installing the child on this thread. */
    public SpanScope startDetachedClientSpan(String name, Map<String, ?> attributes) {
        return clientSpan(name, attributes, false);
    }

    private SpanScope clientSpan(String name, Map<String, ?> attributes, boolean activate) {
        if (!enabled) return SpanScope.noop();
        TraceContext parent = current.get();
        if (parent == null) {
            String traceId = randomHex(16);
            boolean sampled = shouldSample(traceId);
            TraceContext context = new TraceContext(traceId, randomHex(8), (byte) (sampled ? 1 : 0), null);
            return start(context, null, name, SPAN_KIND_CLIENT, attributes, activate);
        }
        TraceContext context = parent.withSpan(randomHex(8), parent.sampled());
        return start(context, parent.spanId(), name, SPAN_KIND_CLIENT, attributes, activate);
    }

    public SpanScope startInternalSpan(String name, Map<String, ?> attributes) {
        if (!enabled) return SpanScope.noop();
        TraceContext parent = current.get();
        if (parent == null) {
            String traceId = randomHex(16);
            boolean sampled = shouldSample(traceId);
            TraceContext context = new TraceContext(traceId, randomHex(8), (byte) (sampled ? 1 : 0), null);
            return start(context, null, name, SPAN_KIND_INTERNAL, attributes);
        }
        return start(
                parent.withSpan(randomHex(8), parent.sampled()), parent.spanId(), name, SPAN_KIND_INTERNAL, attributes);
    }

    public String traceparent() {
        TraceContext context = current.get();
        return context == null ? null : context.traceparent();
    }

    public String tracestate() {
        TraceContext context = current.get();
        return context == null ? null : context.traceState();
    }

    TraceContext currentContext() {
        return current.get();
    }

    private SpanScope start(
            TraceContext context, String parentSpanId, String name, int kind, Map<String, ?> attributes) {
        return start(context, parentSpanId, name, kind, attributes, true);
    }

    private SpanScope start(
            TraceContext context,
            String parentSpanId,
            String name,
            int kind,
            Map<String, ?> attributes,
            boolean activate) {
        TraceContext previous = activate ? current.get() : null;
        if (activate) current.set(context);
        return new SpanScope(
                this,
                context,
                previous,
                parentSpanId,
                boundedName(name),
                kind,
                nowUnixNano(),
                System.nanoTime(),
                SpanData.sanitizeAttributes(attributes));
    }

    private void finish(SpanScope scope) {
        TraceContext active = current.get();
        if (active != null && active.equals(scope.context)) {
            if (scope.previous == null) current.remove();
            else current.set(scope.previous);
        }
        if (!scope.context.sampled()) return;
        long elapsed = Math.max(0L, System.nanoTime() - scope.startedMonotonicNanos);
        long ended = safeAdd(scope.startedUnixNanos, elapsed);
        try {
            exporter.export(new SpanData(
                    scope.context.traceId(),
                    scope.context.spanId(),
                    scope.parentSpanId,
                    scope.context.traceState(),
                    scope.name,
                    scope.kind,
                    scope.startedUnixNanos,
                    ended,
                    scope.attributes,
                    scope.events == null ? List.of() : scope.events,
                    scope.links == null ? List.of() : scope.links,
                    scope.error));
        } catch (RuntimeException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/observability/TelemetryTracer.java:150", ignored);
            // Export is deliberately best-effort and must never affect a business request.
        }
    }

    private boolean shouldSample(String traceId) {
        if (sampleRatio <= 0.0) return false;
        if (sampleRatio >= 1.0) return true;
        long sample = Long.parseUnsignedLong(traceId.substring(0, 13), 16); // 52 uniformly random bits.
        double fraction = sample / (double) (1L << 52);
        return fraction < sampleRatio;
    }

    private static long nowUnixNano() {
        Instant now = Instant.now();
        return Math.addExact(Math.multiplyExact(now.getEpochSecond(), 1_000_000_000L), now.getNano());
    }

    private static long safeAdd(long left, long right) {
        if (right > 0 && left > Long.MAX_VALUE - right) return Long.MAX_VALUE;
        return left + right;
    }

    private static String randomHex(int byteCount) {
        byte[] bytes = new byte[byteCount];
        do {
            RANDOM.nextBytes(bytes);
        } while (allZero(bytes));
        char[] chars = new char[byteCount * 2];
        final char[] hex = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            chars[i * 2] = hex[value >>> 4];
            chars[i * 2 + 1] = hex[value & 0x0f];
        }
        return new String(chars);
    }

    private static boolean allZero(byte[] bytes) {
        for (byte value : bytes) if (value != 0) return false;
        return true;
    }

    private static String safeMethod(String method) {
        if (method == null || method.isBlank()) return "OTHER";
        String upper = method.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (upper) {
            case "GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "HEAD" -> upper;
            default -> "OTHER";
        };
    }

    private static String safeRoute(String route) {
        if (route == null || route.isBlank() || route.length() > 256 || route.indexOf('?') >= 0) return "other";
        return route;
    }

    private static String boundedName(String name) {
        String value = name == null || name.isBlank() ? "operation" : name.trim();
        return value.length() <= 128 ? value : value.substring(0, 128);
    }

    @Override
    public void close() {
        current.remove();
        try {
            exporter.close();
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/observability/TelemetryTracer.java:219", ignored);
        }
    }

    public static final class SpanScope implements AutoCloseable {
        private static final SpanScope NOOP = new SpanScope();

        private final TelemetryTracer owner;
        private final TraceContext context;
        private final TraceContext previous;
        private final String parentSpanId;
        private final String name;
        private final int kind;
        private final long startedUnixNanos;
        private final long startedMonotonicNanos;
        private final Map<String, Object> attributes;
        private List<SpanEvent> events;
        private List<SpanLink> links;
        private boolean error;
        private boolean closed;

        private SpanScope() {
            owner = null;
            context = null;
            previous = null;
            parentSpanId = null;
            name = null;
            kind = 0;
            startedUnixNanos = 0;
            startedMonotonicNanos = 0;
            attributes = Map.of();
            closed = true;
        }

        private SpanScope(
                TelemetryTracer owner,
                TraceContext context,
                TraceContext previous,
                String parentSpanId,
                String name,
                int kind,
                long startedUnixNanos,
                long startedMonotonicNanos,
                Map<String, Object> attributes) {
            this.owner = owner;
            this.context = context;
            this.previous = previous;
            this.parentSpanId = parentSpanId;
            this.name = name;
            this.kind = kind;
            this.startedUnixNanos = startedUnixNanos;
            this.startedMonotonicNanos = startedMonotonicNanos;
            this.attributes = new LinkedHashMap<>(attributes);
        }

        static SpanScope noop() {
            return NOOP;
        }

        public String traceparent() {
            return context == null ? null : context.traceparent();
        }

        public String tracestate() {
            return context == null ? null : context.traceState();
        }

        public void setAttribute(String key, Object value) {
            if (owner == null || closed || key == null || value == null) return;
            Map<String, Object> safe = SpanData.sanitizeAttributes(Map.of(key, value));
            safe.forEach((safeKey, safeValue) -> {
                if (attributes.size() < 32 || attributes.containsKey(safeKey)) attributes.put(safeKey, safeValue);
            });
        }

        /** Adds a bounded event to sampled spans. Invalid attributes are filtered by SpanEvent. */
        public void addEvent(String name, Map<String, ?> eventAttributes) {
            if (owner == null || closed || !context.sampled()) return;
            if (events != null && events.size() >= 16) return;
            long elapsed = Math.max(0L, System.nanoTime() - startedMonotonicNanos);
            long eventTime = safeAdd(startedUnixNanos, elapsed);
            SpanEvent event = new SpanEvent(
                    eventTime, name, eventAttributes == null ? Map.of() : new LinkedHashMap<>(eventAttributes));
            if (events == null) events = new ArrayList<>(4);
            events.add(event);
        }

        /**
         * Adds a bounded link from a W3C traceparent/tracestate pair. Invalid remote context is ignored
         * because telemetry enrichment must never change the business request result.
         */
        public void addLink(String traceparent, String tracestate, Map<String, ?> linkAttributes) {
            if (owner == null || closed || !context.sampled()) return;
            if (links != null && links.size() >= 8) return;
            TraceContext linked = TraceContext.parse(traceparent, tracestate);
            if (linked == null) return;
            SpanLink link = new SpanLink(
                    linked.traceId(),
                    linked.spanId(),
                    linked.traceState(),
                    linkAttributes == null ? Map.of() : new LinkedHashMap<>(linkAttributes),
                    linked.traceFlags() & 0x01);
            if (links == null) links = new ArrayList<>(2);
            links.add(link);
        }

        public void setHttpStatus(int statusCode, boolean clientSpan) {
            if (owner == null || closed) return;
            if (statusCode > 0) setAttribute("http.response.status_code", statusCode);
            if (clientSpan ? statusCode >= 400 : statusCode >= 500) error = true;
        }

        public void markError() {
            if (owner != null && !closed) error = true;
        }

        @Override
        public void close() {
            if (owner == null || closed) return;
            closed = true;
            owner.finish(this);
        }
    }
}
