package icu.funkye.clever.audit;

import icu.funkye.clever.routing.GatewayRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;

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
    private static final int DEFAULT_QUEUE_CAPACITY = 4096;
    private final AuditTrailService audit;
    private final boolean enabled;
    private final int capacity;
    private final java.util.concurrent.ConcurrentLinkedQueue<AuditRecord> queue =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicInteger pending = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
    private final Thread worker;

    public DataPlaneAuditService(AuditTrailService audit, DataPlaneAuditSettings settings) {
        this(audit, settings, DEFAULT_QUEUE_CAPACITY);
    }

    DataPlaneAuditService(AuditTrailService audit, DataPlaneAuditSettings settings, int capacity) {
        this.audit = Objects.requireNonNull(audit, "audit");
        this.enabled = Objects.requireNonNull(settings, "settings").enabled();
        if (capacity < 1) throw new IllegalArgumentException("audit queue capacity must be positive");
        this.capacity = capacity;
        this.worker =
                Thread.ofPlatform().daemon(true).name("clever-data-plane-audit").start(this::runWorker);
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
        if (request == null || action == null || resourceType == null) return;
        ObjectNode context = AuditTrailService.context();
        context.put("permission", permission == null ? "" : permission);
        context.put("http_status", status);
        context.put("data_plane", true);
        boolean success = status < 400;
        enqueue(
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
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String resourceId,
            String resourceName,
            boolean success,
            String errorMessage,
            ObjectNode context) {
        if (!reserve()) {
            audit.dataPlaneDropped();
            return;
        }
        try {
            AuditRecord record = audit.prepareDataPlane(
                    request, action, resourceType, resourceId, resourceName, success, errorMessage, context);
            if (closed.get()) {
                pending.decrementAndGet();
                audit.dataPlaneDropped();
                return;
            }
            queue.offer(record);
            java.util.concurrent.locks.LockSupport.unpark(worker);
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/DataPlaneAuditService.java:138", failure);
            pending.decrementAndGet();
            audit.dataPlaneDropped();
        }
    }

    private boolean reserve() {
        for (; ; ) {
            if (closed.get()) return false;
            int value = pending.get();
            if (value >= capacity) return false;
            if (pending.compareAndSet(value, value + 1)) return true;
        }
    }

    private void runWorker() {
        while (!closed.get() || pending.get() != 0) {
            AuditRecord record = queue.poll();
            if (record == null) {
                Thread.interrupted();
                java.util.concurrent.locks.LockSupport.parkNanos(
                        java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(10));
                continue;
            }
            pending.decrementAndGet();
            audit.persistDataPlane(record);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true) || worker == null) return;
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
            while (queue.poll() != null) {
                pending.decrementAndGet();
                audit.dataPlaneDropped();
            }
        }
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
