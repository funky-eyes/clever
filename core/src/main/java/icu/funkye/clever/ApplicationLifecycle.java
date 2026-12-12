package icu.funkye.clever;

import java.util.Objects;

/** Owns startup resources and closes all acquired resources in dependency order. */
final class ApplicationLifecycle implements AutoCloseable {
    enum Resource {
        // Stop request admission and let admitted handlers finish before closing their dependencies.
        SERVER,
        MCP_WARMUP,
        SUBSCRIPTIONS,
        LLM_BACKGROUND_HEALTH,
        LLM_STREAMS,
        LLM_REMOTE_IMAGES,
        LLM_REALTIME,
        LLM_ROUTE_SNAPSHOT,
        LLM_VIDEO_SNAPSHOT,
        LLM_FILE_SNAPSHOT,
        SHADOW_SNAPSHOT,
        PRODUCTION_SNAPSHOT,
        RESOURCE_LIST_SNAPSHOT,
        OUTBOX,
        JOURNAL_RETENTION,
        TASK_CLEANUP,
        OAUTH_EXCHANGE_CLEANUP,
        AUDIT_RETENTION,
        APP_BRIDGE_CLEANUP,
        DIRECT_PROXY_CLEANUP,
        LOCAL_TOOLS,
        MCP_UPSTREAM,
        OAUTH_PROVIDER,
        GOVERNANCE_CACHE,
        PLUGINS,
        TOOL_CIRCUIT_CACHE,
        RATE_LIMIT_CACHE,
        LLM_BUDGET_NOTIFIER,
        LLM_EXPLANATION_CLEANUP,
        LLM_EXPLANATION_LOOKUP,
        LLM_USAGE_QUEUE,
        LLM_RESOURCE_WRITES,
        LLM_PRICE_SNAPSHOT,
        LLM_DATADOG_USAGE,
        LLM_SLS_USAGE,
        LLM_S3_USAGE,
        LLM_S3_COMPAT_USAGE,
        LLM_GCS_USAGE,
        LLM_AZURE_BLOB_USAGE,
        LLM_HTTP,
        DATA_PLANE_AUDIT,
        TELEMETRY,
        APACHE_HTTP,
        STORAGE
    }

    private final AutoCloseable[] resources = new AutoCloseable[Resource.values().length];
    private boolean closed;

    synchronized <T extends AutoCloseable> T own(Resource slot, T resource) throws Exception {
        Objects.requireNonNull(slot, "slot");
        Objects.requireNonNull(resource, "resource");
        if (closed || resources[slot.ordinal()] != null) {
            IllegalStateException rejection = new IllegalStateException(
                    closed ? "application is closing" : "resource already registered: " + slot);
            try {
                resource.close();
            } catch (Throwable failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/ApplicationLifecycle.java:42", failure);
                rejection.addSuppressed(failure);
            }
            throw rejection;
        }
        resources[slot.ordinal()] = resource;
        return resource;
    }

    @Override
    public synchronized void close() throws Exception {
        if (closed) return;
        closed = true;
        Throwable failure = null;
        for (AutoCloseable resource : resources) {
            if (resource == null) continue;
            try {
                resource.close();
            } catch (Throwable error) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/ApplicationLifecycle.java:62", error);
                if (failure == null) failure = error;
                else if (failure != error) failure.addSuppressed(error);
            }
        }
        if (failure instanceof Exception exception) throw exception;
        if (failure instanceof Error error) throw error;
    }
}
