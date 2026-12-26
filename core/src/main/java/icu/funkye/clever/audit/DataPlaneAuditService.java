package icu.funkye.clever.audit;

import icu.funkye.clever.routing.GatewayRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Best-effort asynchronous audit adapter for MCP and direct A2A data-plane operations.
 *
 * <p>Only low-cardinality operation metadata and bounded resource identifiers are recorded. MCP
 * arguments, task input responses, credentials, response bodies and raw Resource URIs are never
 * copied into audit context. User and Workload identity attribution comes from the authoritative
 * Principal already attached to the request by Clever authentication.</p>
 */
public final class DataPlaneAuditService implements AutoCloseable {
    private static final int MAX_NAME = 1024;
    private final AuditTrailService audit;
    private final boolean enabled;
    private final int capacity;
    private final int maxRetries;
    private final int retryIntervalMillis;

    private record Queued(AuditTrailService audit, AuditRecord record, boolean enrich) {}

    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
    private final AuditQueue operations;
    private final AuditQueue security;

    public DataPlaneAuditService(AuditTrailService audit, DataPlaneAuditSettings settings) {
        this(audit, settings, settings.queueCapacity());
    }

    DataPlaneAuditService(AuditTrailService audit, DataPlaneAuditSettings settings, int capacity) {
        this(audit, settings, capacity, false);
    }

    private DataPlaneAuditService(
            AuditTrailService audit, DataPlaneAuditSettings settings, int capacity, boolean shared) {
        this.audit = shared ? audit : Objects.requireNonNull(audit, "audit");
        this.enabled = Objects.requireNonNull(settings, "settings").enabled();
        if (capacity < 1) throw new IllegalArgumentException("audit queue capacity must be positive");
        this.capacity = capacity;
        this.maxRetries = settings.maxRetries();
        this.retryIntervalMillis = settings.retryIntervalMillis();
        this.operations = new AuditQueue(false);
        this.security = new AuditQueue(true);
    }

    /** One bounded process-wide worker for legacy A2A constructors, drained at JVM shutdown. */
    private static final class LegacyHolder {
        static final DataPlaneAuditService INSTANCE = create();

        private static DataPlaneAuditService create() {
            var settings = DataPlaneAuditSettings.fromSystem();
            var service = new DataPlaneAuditService(null, settings, settings.queueCapacity(), true);
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(service::close, "clever-legacy-a2a-audit-shutdown"));
            } catch (IllegalStateException shuttingDown) {
                // A request racing JVM shutdown must not fall back to a synchronous write.
                service.close();
            }
            return service;
        }
    }

    public static DataPlaneAuditService fromSystem(AuditTrailService audit) {
        return new DataPlaneAuditService(audit, DataPlaneAuditSettings.fromSystem());
    }

    public boolean enabled() {
        return enabled;
    }

    public void success(GatewayRequest request, String serverId, String mcpMethod, AuditTarget target) {
        record(request, serverId, mcpMethod, target, true, null);
    }

    public void failure(
            GatewayRequest request, String serverId, String mcpMethod, AuditTarget target, Throwable failure) {
        String error = failure == null
                ? "MCP operation failed"
                : "MCP operation failed: " + failure.getClass().getSimpleName();
        record(request, serverId, mcpMethod, target, false, error);
    }

    private void record(
            GatewayRequest request,
            String serverId,
            String mcpMethod,
            AuditTarget target,
            boolean success,
            String errorMessage) {
        if (!enabled || request == null || target == null) return;
        ObjectNode context = AuditTrailService.context();
        context.put("mcp_method", safeMethod(mcpMethod));
        if (serverId != null && !serverId.isBlank()) context.put("server_id", truncate(serverId, 64));
        context.put("data_plane", true);
        enqueue(
                audit,
                request,
                target.action(),
                target.resourceType(),
                target.resourceId(),
                target.resourceName(),
                success,
                errorMessage,
                context);
    }

    /** Direct A2A invocation audit stays enabled independently of optional MCP auditing. */
    public void directA2A(
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String resourceId,
            String resourceName,
            String permission,
            int status) {
        directA2A(audit, request, action, resourceType, resourceId, resourceName, permission, status);
    }

    public static void legacyDirectA2A(
            AuditTrailService audit,
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String resourceId,
            String resourceName,
            String permission,
            int status) {
        if (audit == null) return;
        LegacyHolder.INSTANCE.directA2A(
                audit, request, action, resourceType, resourceId, resourceName, permission, status);
    }

    private void directA2A(
            AuditTrailService destination,
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String resourceId,
            String resourceName,
            String permission,
            int status) {
        if (request == null || action == null || resourceType == null) return;
        ObjectNode context = AuditTrailService.context();
        context.put("permission", permission == null ? "" : permission);
        context.put("http_status", status);
        context.put("data_plane", true);
        boolean success = status < 400;
        enqueue(
                destination,
                request,
                action,
                resourceType,
                truncate(resourceId, 1024),
                truncate(resourceName, MAX_NAME),
                success,
                success ? null : "HTTP " + status,
                context);
    }

    private void enqueue(
            AuditTrailService destination,
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String resourceId,
            String resourceName,
            boolean success,
            String errorMessage,
            ObjectNode context) {
        operations.enqueue(
                destination,
                () -> destination.prepareDataPlane(
                        request, action, resourceType, resourceId, resourceName, success, errorMessage, context),
                true);
    }

    void enqueueSecurity(Supplier<AuditRecord> record) {
        security.enqueue(audit, record::get, false);
    }

    @FunctionalInterface
    private interface PrepareRecord {
        AuditRecord prepare() throws Exception;
    }

    /**
     * Reserves one queue slot.
     *
     * @param expected the caller's sampled pending count, which may already be stale
     * @return true when a slot was reserved; a refusal never changes the pending count
     */
    static boolean reserve(
            java.util.concurrent.atomic.AtomicInteger pending,
            int capacity,
            int expected,
            java.util.concurrent.atomic.AtomicBoolean closed) {
        for (; ; ) {
            if (closed.get()) return false;
            if (expected >= capacity) return false;
            // The exchange reports the count that was actually present, so a competing reservation is
            // re-checked against capacity on retry rather than read again.
            int witness = pending.compareAndExchange(expected, expected + 1);
            if (witness == expected) return true;
            expected = witness;
        }
    }

    /** Independent capacity and workers prevent credential floods from starving operation auditing. */
    private final class AuditQueue {
        private final boolean securityEvents;
        private final java.util.concurrent.ConcurrentLinkedQueue<Queued> queue =
                new java.util.concurrent.ConcurrentLinkedQueue<>();
        private final java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger();
        private final Thread worker;

        private AuditQueue(boolean securityEvents) {
            this.securityEvents = securityEvents;
            worker = Thread.ofPlatform()
                    .daemon(true)
                    .name(securityEvents ? "clever-security-audit" : "clever-data-plane-audit")
                    .start(this::runWorker);
        }

        private void dropped(AuditTrailService destination) {
            if (securityEvents) destination.securityDropped();
            else destination.dataPlaneDropped();
        }

        private void enqueue(AuditTrailService destination, PrepareRecord prepare, boolean enrich) {
            if (!reserve()) {
                dropped(destination);
                return;
            }
            try {
                AuditRecord record = prepare.prepare();
                if (closed.get()) {
                    pending.decrementAndGet();
                    dropped(destination);
                    return;
                }
                queue.offer(new Queued(destination, record, enrich));
                java.util.concurrent.locks.LockSupport.unpark(worker);
            } catch (Exception failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/audit/DataPlaneAuditService.java:138", failure);
                pending.decrementAndGet();
                dropped(destination);
            }
        }

        private boolean reserve() {
            return DataPlaneAuditService.reserve(pending, capacity, pending.get(), closed);
        }

        private void runWorker() {
            while (!closed.get() || pending.get() != 0) {
                Queued next = queue.poll();
                if (next == null) {
                    Thread.interrupted();
                    java.util.concurrent.locks.LockSupport.parkNanos(
                            java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(10));
                    continue;
                }
                pending.decrementAndGet();
                AuditRecord record;
                try {
                    record = next.enrich() ? next.audit().enrichDataPlane(next.record()) : next.record();
                } catch (RuntimeException failure) {
                    dropped(next.audit());
                    continue;
                }
                boolean written = false;
                for (int retries = 0; ; retries++) {
                    if (next.audit().persistDataPlane(record)) {
                        written = true;
                        break;
                    }
                    if (retries == maxRetries) break;
                    try {
                        Thread.sleep(retryIntervalMillis);
                    } catch (InterruptedException stopping) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                // Queue overflow, shutdown and exhausted retries are deliberately lossy.
                if (!written) dropped(next.audit());
                if (Thread.currentThread().isInterrupted()) return;
            }
        }

        private void awaitClose() {
            java.util.concurrent.locks.LockSupport.unpark(worker);
            try {
                worker.join(5_000);
            } catch (InterruptedException interrupted) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/audit/DataPlaneAuditService.java:175", interrupted);
                Thread.currentThread().interrupt();
            }
            if (worker.isAlive()) {
                worker.interrupt();
                Queued discarded;
                while ((discarded = queue.poll()) != null) {
                    pending.decrementAndGet();
                    dropped(discarded.audit());
                }
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        java.util.concurrent.locks.LockSupport.unpark(operations.worker);
        java.util.concurrent.locks.LockSupport.unpark(security.worker);
        operations.awaitClose();
        security.awaitClose();
    }

    public static AuditTarget toolsList() {
        return new AuditTarget(AuditAction.READ, "tool_catalog", null, "tools/list");
    }

    public static AuditTarget resourcesList() {
        return new AuditTarget(AuditAction.READ, "resource_catalog", null, "resources/list");
    }

    public static AuditTarget promptsList() {
        return new AuditTarget(AuditAction.READ, "prompt_catalog", null, "prompts/list");
    }

    public static AuditTarget tool(String name) {
        return new AuditTarget(AuditAction.EXECUTE, "tool", null, truncate(name, MAX_NAME));
    }

    public static AuditTarget resource(String uri) {
        return new AuditTarget(AuditAction.READ, "resource", fingerprint(uri), null);
    }

    public static AuditTarget prompt(String name) {
        return new AuditTarget(AuditAction.READ, "prompt", null, truncate(name, MAX_NAME));
    }

    public static AuditTarget task(String method, JsonNode params) {
        String id = params == null ? null : params.path("taskId").asText(null);
        AuditAction action =
                switch (method) {
                    case "tasks/get" -> AuditAction.READ;
                    case "tasks/update", "tasks/cancel" -> AuditAction.UPDATE;
                    default -> AuditAction.ACCESS;
                };
        return new AuditTarget(action, "task", truncate(id, 64), method);
    }

    private static String fingerprint(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return "sha256:" + HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/DataPlaneAuditService.java:229", e);
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String safeMethod(String method) {
        if (method == null || method.isBlank()) return "unknown";
        return truncate(method.trim().toLowerCase(Locale.ROOT), 128);
    }

    private static String truncate(String value, int max) {
        if (value == null) return null;
        String normalized = value.trim();
        if (normalized.isEmpty()) return null;
        return normalized.length() <= max ? normalized : normalized.substring(0, max);
    }

    public record AuditTarget(AuditAction action, String resourceType, String resourceId, String resourceName) {
        public AuditTarget {
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(resourceType, "resourceType");
        }
    }
}
