package icu.funkye.clever.observability;

import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * Low-cardinality process-local platform metrics.
 *
 * <p>All labels are either fixed internal operation names or route templates registered at startup. Runtime entity
 * identifiers (user, gateway, task, token, audience, target URI, etc.) must never be passed as labels.</p>
 */
public final class PlatformRuntimeMetrics {
    private static final double[] LATENCY_BUCKETS_SECONDS = {
        0.001, 0.005, 0.010, 0.025, 0.050, 0.100, 0.250, 0.500, 1.0, 2.5, 5.0, 10.0
    };
    private static final Set<String> MCP_METHODS = Set.of(
            "server/discover",
            "tools/list",
            "tools/call",
            "resources/list",
            "resources/read",
            "prompts/list",
            "prompts/get",
            "tasks/get",
            "tasks/update",
            "tasks/cancel",
            "subscriptions/listen");
    private static final Set<String> A2A_METHODS = Set.of(
            "message/send",
            "tasks/get",
            "tasks/list",
            "tasks/cancel",
            "tasks/resubscribe",
            "agent/getauthenticatedextendedcard");
    private static final Set<String> TASK_OPERATIONS = Set.of("bind", "get", "update", "cancel", "poll");
    private static final Set<String> TASK_RUNTIME_SOURCES = Set.of("explicit", "poll");
    private static final Set<String> TASK_RUNTIME_REJECTION_REASONS =
            Set.of("stale_version", "active_lease", "lease_lost", "version_fence", "other");
    private static final Set<String> OUTCOMES =
            Set.of("success", "client_error", "upstream_error", "internal_error", "rejected", "cancelled", "closed");
    private static final Set<String> JDBC_OPERATIONS =
            Set.of("select", "insert", "update", "delete", "merge", "call", "ddl", "other");
    private static final Set<String> JDBC_OUTCOMES = Set.of("success", "error");
    private static final Set<String> NETTY_CHANNEL_KINDS =
            Set.of("tcp", "http2_stream", "quic", "http3_stream", "other");
    private static final Set<String> NETTY_EVENT_LOOP_GROUPS = Set.of("boss", "worker");

    private final boolean enabled;
    private final Map<HttpKey, LongAdder> httpRequests = new ConcurrentHashMap<>();
    private final Map<RouteKey, Histogram> httpLatency = new ConcurrentHashMap<>();
    private final Map<OperationKey, LongAdder> mcpRequests = new ConcurrentHashMap<>();
    private final Map<String, Histogram> mcpLatency = new ConcurrentHashMap<>();
    private final Map<UpstreamKey, LongAdder> upstreamRequests = new ConcurrentHashMap<>();
    private final Map<String, Histogram> upstreamLatency = new ConcurrentHashMap<>();
    private final Map<UpstreamKey, LongAdder> a2aRequests = new ConcurrentHashMap<>();
    private final Map<String, Histogram> a2aLatency = new ConcurrentHashMap<>();
    private final Map<UpstreamKey, LongAdder> restToolRequests = new ConcurrentHashMap<>();
    private final Map<String, Histogram> restToolLatency = new ConcurrentHashMap<>();
    private final Map<OperationKey, LongAdder> taskOperations = new ConcurrentHashMap<>();
    private final Map<String, Histogram> taskLatency = new ConcurrentHashMap<>();
    private final Map<TaskRuntimeRejectionKey, LongAdder> taskRuntimeObservationsRejected = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> taskCleanupRuns = new ConcurrentHashMap<>();
    private final LongAdder taskCleanupDeleted = new LongAdder();
    private final Histogram taskCleanupLatency = new Histogram();

    private final LongAdder restToolOutputSchemaFailures = new LongAdder();
    private final LongAdder restToolOauthCacheHits = new LongAdder();
    private final LongAdder restToolOauthCacheMisses = new LongAdder();
    private final LongAdder restToolOauthInvalidations = new LongAdder();
    private final LongAdder restToolOauth401Retries = new LongAdder();
    private final LongAdder restToolOauth401RetryFailures = new LongAdder();
    private final Map<String, LongAdder> restToolOauthTokenAcquisitions = new ConcurrentHashMap<>();
    private final Histogram restToolOauthTokenAcquisitionLatency = new Histogram();

    private final LongAdder subscriptionsOpened = new LongAdder();
    private final LongAdder subscriptionsRejected = new LongAdder();
    private final LongAdder subscriptionsCompleted = new LongAdder();
    private final LongAdder subscriptionEvents = new LongAdder();
    private final LongAdder subscriptionHeartbeats = new LongAdder();
    private final LongAdder subscriptionStaleTaskEventsSuppressed = new LongAdder();
    private final AtomicInteger activeSubscriptions = new AtomicInteger();
    private final Histogram subscriptionCursorSnapshotLatency = new Histogram();
    private final LongAdder subscriptionCursorSnapshotFailures = new LongAdder();
    private final LongAdder notificationOutboxDispatched = new LongAdder();
    private final LongAdder notificationOutboxDispatchFailures = new LongAdder();
    private final LongAdder notificationOutboxProcessed = new LongAdder();
    private final Histogram notificationOutboxDispatchLatency = new Histogram();
    private final Map<String, LongAdder> notificationOutboxDispatchAttempts = new ConcurrentHashMap<>();
    private final Map<String, Histogram> notificationOutboxDispatchAttemptLatency = new ConcurrentHashMap<>();
    private final Histogram notificationOutboxPublishFenceWaitLatency = new Histogram();
    private final Histogram notificationOutboxPublishFenceHoldLatency = new Histogram();
    private final Histogram notificationOutboxDispatchOutsideFenceLatency = new Histogram();
    private final Histogram notificationOutboxDispatchRunLatency = new Histogram();
    private final Histogram notificationOutboxDispatchScheduleLagLatency = new Histogram();
    private final Map<String, Histogram> notificationOutboxPublishFencePhaseLatency = new ConcurrentHashMap<>();
    private final LongAdder notificationOutboxPublishFenceBatches = new LongAdder();
    private final LongAdder notificationOutboxPublishFenceProcessedRows = new LongAdder();
    private final LongAdder notificationOutboxPublishFencePromotedRows = new LongAdder();
    private final Map<String, LongAdder> notificationOutboxPublishFenceOccupancy = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> notificationOutboxDispatchRuns = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> notificationOutboxDispatchBudgetExhaustions = new ConcurrentHashMap<>();
    private final AtomicLong notificationOutboxDispatchBatchSize = new AtomicLong();
    private final AtomicLong notificationOutboxMaxBatchesPerRun = new AtomicLong();
    private volatile double notificationOutboxDispatchIntervalSeconds;
    private volatile NotificationOutboxStatusSnapshot notificationOutboxStatus =
            NotificationOutboxStatusSnapshot.empty();
    private final LongAdder notificationOutboxStatusSampleFailures = new LongAdder();
    private final Map<String, Histogram> notificationOutboxStatusSampleLatency = new ConcurrentHashMap<>();
    private volatile double notificationOutboxStatusSampleIntervalSeconds;

    private final LongAdder executorSubmitted = new LongAdder();
    private final LongAdder executorCompleted = new LongAdder();
    private final LongAdder executorFailed = new LongAdder();
    private final LongAdder executorRejected = new LongAdder();
    private final AtomicInteger executorActive = new AtomicInteger();
    private final LongAdder auditWritesSucceeded = new LongAdder();
    private final LongAdder auditWritesFailed = new LongAdder();
    private final LongAdder telemetrySpansEnqueued = new LongAdder();
    private final LongAdder telemetrySpansDropped = new LongAdder();
    private final LongAdder telemetrySpansExported = new LongAdder();
    private final LongAdder telemetryExportFailures = new LongAdder();

    private final Map<String, LongAdder> jdbcConnectionAcquires = new ConcurrentHashMap<>();
    private final Histogram jdbcConnectionAcquireLatency = new Histogram();
    private final Map<OperationKey, LongAdder> jdbcStatements = new ConcurrentHashMap<>();
    private final Map<String, Histogram> jdbcStatementLatency = new ConcurrentHashMap<>();
    private volatile Supplier<JdbcPoolSnapshot> jdbcPoolSnapshotSupplier;

    private final Map<String, LongAdder> nettyChannelsOpened = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> nettyChannelsClosed = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> nettyChannelExceptions = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> nettyChannelsActive = new ConcurrentHashMap<>();
    private volatile Supplier<List<NettyEventLoopSnapshot>> nettyEventLoopSnapshotSupplier;

    public PlatformRuntimeMetrics() {
        this(true);
    }

    private PlatformRuntimeMetrics(boolean enabled) {
        this.enabled = enabled;
    }

    /** A reusable no-op instance for compatibility constructors and tests that do not care about metrics. */
    public static PlatformRuntimeMetrics disabled() {
        return new PlatformRuntimeMetrics(false);
    }

    public long startTimer() {
        return enabled ? System.nanoTime() : 0L;
    }

    public void observeHttp(String method, String routeTemplate, int status, long startedNanos) {
        if (!enabled) return;
        String safeMethod = normalizeHttpMethod(method);
        String safeRoute = normalizeRouteTemplate(routeTemplate);
        String statusClass = statusClass(status);
        httpRequests
                .computeIfAbsent(new HttpKey(safeMethod, safeRoute, statusClass), ignored -> new LongAdder())
                .increment();
        httpLatency
                .computeIfAbsent(new RouteKey(safeMethod, safeRoute), ignored -> new Histogram())
                .observe(elapsedSeconds(startedNanos));
    }

    public void observeMcp(String method, String outcome, long startedNanos) {
        if (!enabled) return;
        String safeMethod = normalizeMcpMethod(method);
        String safeOutcome = normalizeOutcome(outcome);
        mcpRequests
                .computeIfAbsent(new OperationKey(safeMethod, safeOutcome), ignored -> new LongAdder())
                .increment();
        mcpLatency.computeIfAbsent(safeMethod, ignored -> new Histogram()).observe(elapsedSeconds(startedNanos));
    }

    public void observeUpstreamMcp(String method, int status, String outcome, long startedNanos) {
        if (!enabled) return;
        String safeMethod = normalizeMcpMethod(method);
        String safeOutcome = normalizeOutcome(outcome);
        upstreamRequests
                .computeIfAbsent(
                        new UpstreamKey(safeMethod, safeOutcome, statusClass(status)), ignored -> new LongAdder())
                .increment();
        upstreamLatency.computeIfAbsent(safeMethod, ignored -> new Histogram()).observe(elapsedSeconds(startedNanos));
    }

    public void observeA2A(String method, int status, String outcome, long startedNanos) {
        if (!enabled) return;
        String safeMethod = normalizeA2AMethod(method);
        String safeOutcome = normalizeOutcome(outcome);
        a2aRequests
                .computeIfAbsent(
                        new UpstreamKey(safeMethod, safeOutcome, statusClass(status)), ignored -> new LongAdder())
                .increment();
        a2aLatency.computeIfAbsent(safeMethod, ignored -> new Histogram()).observe(elapsedSeconds(startedNanos));
    }

    public void observeRestTool(String method, int status, String outcome, long startedNanos) {
        if (!enabled) return;
        String safeMethod = normalizeHttpMethod(method);
        String safeOutcome = normalizeOutcome(outcome);
        restToolRequests
                .computeIfAbsent(
                        new UpstreamKey(safeMethod, safeOutcome, statusClass(status)), ignored -> new LongAdder())
                .increment();
        restToolLatency.computeIfAbsent(safeMethod, ignored -> new Histogram()).observe(elapsedSeconds(startedNanos));
    }

    public void restToolOutputSchemaFailed() {
        if (enabled) restToolOutputSchemaFailures.increment();
    }

    public void restToolOauthCacheHit() {
        if (enabled) restToolOauthCacheHits.increment();
    }

    public void restToolOauthCacheMiss() {
        if (enabled) restToolOauthCacheMisses.increment();
    }

    public void restToolOauthInvalidated() {
        if (enabled) restToolOauthInvalidations.increment();
    }

    public void restToolOauth401Retry() {
        if (enabled) restToolOauth401Retries.increment();
    }

    public void restToolOauth401RetryFailed() {
        if (enabled) restToolOauth401RetryFailures.increment();
    }

    public void observeRestToolOauthTokenAcquisition(String outcome, long startedNanos) {
        if (!enabled) return;
        String safeOutcome = JDBC_OUTCOMES.contains(outcome) ? outcome : "error";
        restToolOauthTokenAcquisitions
                .computeIfAbsent(safeOutcome, ignored -> new LongAdder())
                .increment();
        restToolOauthTokenAcquisitionLatency.observe(elapsedSeconds(startedNanos));
    }

    public void observeTask(String operation, String outcome, long startedNanos) {
        if (!enabled) return;
        String safeOperation = TASK_OPERATIONS.contains(operation) ? operation : "other";
        String safeOutcome = normalizeOutcome(outcome);
        taskOperations
                .computeIfAbsent(new OperationKey(safeOperation, safeOutcome), ignored -> new LongAdder())
                .increment();
        taskLatency.computeIfAbsent(safeOperation, ignored -> new Histogram()).observe(elapsedSeconds(startedNanos));
    }

    public void taskRuntimeObservationRejected(String source) {
        taskRuntimeObservationRejected(source, "other");
    }

    public void taskRuntimeObservationRejected(String source, String reason) {
        if (!enabled) return;
        String safeSource = TASK_RUNTIME_SOURCES.contains(source) ? source : "other";
        String safeReason = TASK_RUNTIME_REJECTION_REASONS.contains(reason) ? reason : "other";
        taskRuntimeObservationsRejected
                .computeIfAbsent(new TaskRuntimeRejectionKey(safeSource, safeReason), ignored -> new LongAdder())
                .increment();
    }

    public void observeTaskCleanup(boolean success, int deleted, long startedNanos) {
        if (!enabled) return;
        taskCleanupRuns
                .computeIfAbsent(success ? "success" : "failure", ignored -> new LongAdder())
                .increment();
        if (deleted > 0) taskCleanupDeleted.add(deleted);
        taskCleanupLatency.observe(elapsedSeconds(startedNanos));
    }

    public void subscriptionOpened() {
        if (!enabled) return;
        subscriptionsOpened.increment();
        activeSubscriptions.incrementAndGet();
    }

    public void subscriptionRejected() {
        if (enabled) subscriptionsRejected.increment();
    }

    public void subscriptionClosed() {
        if (!enabled) return;
        subscriptionsCompleted.increment();
        activeSubscriptions.updateAndGet(value -> Math.max(0, value - 1));
    }

    public void subscriptionEventDelivered() {
        if (enabled) subscriptionEvents.increment();
    }

    public void subscriptionHeartbeat() {
        if (enabled) subscriptionHeartbeats.increment();
    }

    public void subscriptionStaleTaskEventSuppressed() {
        if (enabled) subscriptionStaleTaskEventsSuppressed.increment();
    }

    public void observeSubscriptionCursorSnapshot(long startedNanos, boolean success) {
        if (!enabled) return;
        subscriptionCursorSnapshotLatency.observe(elapsedSeconds(startedNanos));
        if (!success) subscriptionCursorSnapshotFailures.increment();
    }

    public void notificationOutboxDispatched(int count) {
        if (enabled && count > 0) notificationOutboxDispatched.add(count);
    }

    public void notificationOutboxDispatchFailed() {
        if (enabled) notificationOutboxDispatchFailures.increment();
    }

    public void observeNotificationOutboxDispatch(long startedNanos) {
        if (enabled) notificationOutboxDispatchLatency.observe(elapsedSeconds(startedNanos));
    }

    public void observeNotificationOutboxDispatch(int dispatched, int processed, long startedNanos) {
        if (!enabled) return;
        observeNotificationOutboxDispatchElapsed(dispatched, processed, elapsedNanos(startedNanos));
    }

    public void observeNotificationOutboxDispatch(
            int dispatched,
            int processed,
            long startedNanos,
            boolean publishFenceAcquired,
            long publishFenceWaitNanos,
            long publishFenceHoldNanos) {
        if (!enabled) return;
        long elapsedNanos = elapsedNanos(startedNanos);
        observeNotificationOutboxDispatchElapsed(dispatched, processed, elapsedNanos);
        if (publishFenceAcquired) {
            observeNotificationOutboxDispatchOutsideFenceElapsed(
                    elapsedNanos, publishFenceWaitNanos, publishFenceHoldNanos);
        }
    }

    private void observeNotificationOutboxDispatchElapsed(int dispatched, int processed, long elapsedNanos) {
        double elapsed = nanosToSeconds(elapsedNanos);
        notificationOutboxDispatchLatency.observe(elapsed);
        if (processed > 0) notificationOutboxProcessed.add(processed);
        String outcome = notificationOutboxDispatchOutcome(dispatched, processed);
        notificationOutboxDispatchAttempts
                .computeIfAbsent(outcome, ignored -> new LongAdder())
                .increment();
        notificationOutboxDispatchAttemptLatency
                .computeIfAbsent(outcome, ignored -> new Histogram())
                .observe(elapsed);
    }

    public void observeNotificationOutboxDispatchFailure(long startedNanos) {
        if (!enabled) return;
        double elapsed = elapsedSeconds(startedNanos);
        notificationOutboxDispatchLatency.observe(elapsed);
        notificationOutboxDispatchAttempts
                .computeIfAbsent("failure", ignored -> new LongAdder())
                .increment();
        notificationOutboxDispatchAttemptLatency
                .computeIfAbsent("failure", ignored -> new Histogram())
                .observe(elapsed);
    }

    public void notificationOutboxDispatchSettings(int batchSize, int maxBatchesPerRun, double intervalSeconds) {
        if (!enabled) return;
        if (batchSize > 0) notificationOutboxDispatchBatchSize.set(batchSize);
        if (maxBatchesPerRun > 0) notificationOutboxMaxBatchesPerRun.set(maxBatchesPerRun);
        if (Double.isFinite(intervalSeconds) && intervalSeconds > 0.0d) {
            notificationOutboxDispatchIntervalSeconds = intervalSeconds;
        }
    }

    public void notificationOutboxStatusSampleInterval(double intervalSeconds) {
        if (enabled && Double.isFinite(intervalSeconds) && intervalSeconds > 0.0d) {
            notificationOutboxStatusSampleIntervalSeconds = intervalSeconds;
        }
    }

    public void notificationOutboxStatusSampleFailed() {
        if (enabled) notificationOutboxStatusSampleFailures.increment();
    }

    public void observeNotificationOutboxStatusSample(String outcome, long startedNanos) {
        if (!enabled) return;
        String safeOutcome = "success".equals(outcome) ? "success" : "failure";
        notificationOutboxStatusSampleLatency
                .computeIfAbsent(safeOutcome, ignored -> new Histogram())
                .observe(elapsedSeconds(startedNanos));
    }

    public void observeNotificationOutboxDispatchRunDuration(long elapsedNanos) {
        if (enabled) {
            notificationOutboxDispatchRunLatency.observe(nanosToSeconds(elapsedNanos));
        }
    }

    public void observeNotificationOutboxDispatchScheduleLag(long actualInterRunDelayNanos, long configuredDelayNanos) {
        if (!enabled) return;
        long safeActual = Math.max(0L, actualInterRunDelayNanos);
        long safeConfigured = Math.max(0L, configuredDelayNanos);
        long lagNanos = safeActual <= safeConfigured ? 0L : safeActual - safeConfigured;
        notificationOutboxDispatchScheduleLagLatency.observe(nanosToSeconds(lagNanos));
    }

    public void notificationOutboxDispatchRunCompleted(boolean batchBudgetExhausted) {
        if (!enabled) return;
        String outcome = batchBudgetExhausted ? "batch_budget_exhausted" : "drained";
        notificationOutboxDispatchRuns
                .computeIfAbsent(outcome, ignored -> new LongAdder())
                .increment();
    }

    public void notificationOutboxDispatchRunFailed() {
        if (enabled) {
            notificationOutboxDispatchRuns
                    .computeIfAbsent("failure", ignored -> new LongAdder())
                    .increment();
        }
    }

    public void notificationOutboxDispatchBudgetExhausted(int dispatched, int processed) {
        if (!enabled) return;
        String composition = notificationOutboxBudgetComposition(dispatched, processed);
        notificationOutboxDispatchBudgetExhaustions
                .computeIfAbsent(composition, ignored -> new LongAdder())
                .increment();
    }

    public void observeNotificationOutboxDispatchOutsideFence(long startedNanos, long waitNanos, long holdNanos) {
        if (!enabled) return;
        observeNotificationOutboxDispatchOutsideFenceElapsed(elapsedNanos(startedNanos), waitNanos, holdNanos);
    }

    private void observeNotificationOutboxDispatchOutsideFenceElapsed(
            long elapsedNanos, long waitNanos, long holdNanos) {
        long afterWaitNanos = waitNanos >= elapsedNanos ? 0L : elapsedNanos - Math.max(0L, waitNanos);
        long outsideNanos = holdNanos >= afterWaitNanos ? 0L : afterWaitNanos - Math.max(0L, holdNanos);
        notificationOutboxDispatchOutsideFenceLatency.observe(nanosToSeconds(outsideNanos));
    }

    public void observeNotificationOutboxPublishFence(
            int dispatched, int processed, int batchSize, long waitNanos, long holdNanos) {
        if (!enabled) return;
        notificationOutboxPublishFenceWaitLatency.observe(nanosToSeconds(waitNanos));
        notificationOutboxPublishFenceHoldLatency.observe(nanosToSeconds(holdNanos));
        notificationOutboxPublishFenceBatches.increment();
        if (processed > 0) notificationOutboxPublishFenceProcessedRows.add(processed);
        if (dispatched > 0) notificationOutboxPublishFencePromotedRows.add(dispatched);
        String occupancy = notificationOutboxFenceOccupancy(processed, batchSize);
        notificationOutboxPublishFenceOccupancy
                .computeIfAbsent(occupancy, ignored -> new LongAdder())
                .increment();
    }

    public void observeNotificationOutboxPublishFencePhases(
            long prepareNanos, long journalMutationNanos, long finalizeNanos) {
        if (!enabled) return;
        notificationOutboxPublishFencePhaseLatency
                .computeIfAbsent("prepare", ignored -> new Histogram())
                .observe(nanosToSeconds(prepareNanos));
        notificationOutboxPublishFencePhaseLatency
                .computeIfAbsent("journal_mutation", ignored -> new Histogram())
                .observe(nanosToSeconds(journalMutationNanos));
        notificationOutboxPublishFencePhaseLatency
                .computeIfAbsent("finalize", ignored -> new Histogram())
                .observe(nanosToSeconds(finalizeNanos));
    }

    public void notificationOutboxStatus(
            long pending, long deferred, long maxDispatchAttempts, Long oldestCreatedAt, long sampledAt) {
        notificationOutboxStatus(
                pending,
                deferred,
                maxDispatchAttempts,
                oldestCreatedAt,
                deferred == 0 ? oldestCreatedAt : null,
                sampledAt);
    }

    public void notificationOutboxStatus(
            long pending,
            long deferred,
            long maxDispatchAttempts,
            Long oldestCreatedAt,
            Long oldestReadySince,
            long sampledAt) {
        if (!enabled) return;
        long normalizedPending = Math.max(0L, pending);
        long normalizedDeferred = Math.max(0L, Math.min(normalizedPending, deferred));
        long ready = normalizedPending - normalizedDeferred;
        long normalizedMaxDispatchAttempts = normalizedPending == 0 ? 0L : Math.max(0L, maxDispatchAttempts);
        long ageMillis =
                normalizedPending <= 0 || oldestCreatedAt == null ? 0L : Math.max(0L, sampledAt - oldestCreatedAt);
        boolean oldestReadyAgeAvailable = ready == 0 || oldestReadySince != null;
        long readyAgeMillis = ready == 0 || oldestReadySince == null ? 0L : Math.max(0L, sampledAt - oldestReadySince);
        notificationOutboxStatus = new NotificationOutboxStatusSnapshot(
                normalizedPending,
                normalizedDeferred,
                ready,
                normalizedMaxDispatchAttempts,
                ageMillis,
                readyAgeMillis,
                oldestReadyAgeAvailable ? 1L : 0L,
                Math.max(0L, sampledAt));
    }

    public void executorSubmitted() {
        if (enabled) executorSubmitted.increment();
    }

    public void executorStarted() {
        if (enabled) executorActive.incrementAndGet();
    }

    public void executorCompleted() {
        if (!enabled) return;
        executorCompleted.increment();
        executorActive.updateAndGet(value -> Math.max(0, value - 1));
    }

    public void executorFailed() {
        if (!enabled) return;
        executorFailed.increment();
        executorActive.updateAndGet(value -> Math.max(0, value - 1));
    }

    public void executorRejected() {
        if (enabled) executorRejected.increment();
    }

    public void auditWriteSucceeded() {
        if (enabled) auditWritesSucceeded.increment();
    }

    public void auditWriteFailed() {
        if (enabled) auditWritesFailed.increment();
    }

    public void telemetrySpanEnqueued() {
        if (enabled) telemetrySpansEnqueued.increment();
    }

    public void telemetrySpanDropped() {
        if (enabled) telemetrySpansDropped.increment();
    }

    public void telemetrySpansDropped(int count) {
        if (enabled && count > 0) telemetrySpansDropped.add(count);
    }

    public void telemetrySpansExported(int count) {
        if (enabled && count > 0) telemetrySpansExported.add(count);
    }

    public void telemetryExportFailed() {
        if (enabled) telemetryExportFailures.increment();
    }

    public void observeJdbcConnectionAcquire(String outcome, long startedNanos) {
        if (!enabled) return;
        String safeOutcome = JDBC_OUTCOMES.contains(outcome) ? outcome : "error";
        jdbcConnectionAcquires
                .computeIfAbsent(safeOutcome, ignored -> new LongAdder())
                .increment();
        jdbcConnectionAcquireLatency.observe(elapsedSeconds(startedNanos));
    }

    public void observeJdbcStatement(String operation, String outcome, long startedNanos) {
        if (!enabled) return;
        String safeOperation = normalizeJdbcOperation(operation);
        String safeOutcome = JDBC_OUTCOMES.contains(outcome) ? outcome : "error";
        jdbcStatements
                .computeIfAbsent(new OperationKey(safeOperation, safeOutcome), ignored -> new LongAdder())
                .increment();
        jdbcStatementLatency
                .computeIfAbsent(safeOperation, ignored -> new Histogram())
                .observe(elapsedSeconds(startedNanos));
    }

    public void registerJdbcPoolSnapshotSupplier(Supplier<JdbcPoolSnapshot> supplier) {
        if (enabled) jdbcPoolSnapshotSupplier = supplier;
    }

    public void nettyChannelOpened(String kind) {
        if (!enabled) return;
        String safeKind = normalizeNettyChannelKind(kind);
        nettyChannelsOpened
                .computeIfAbsent(safeKind, ignored -> new LongAdder())
                .increment();
        nettyChannelsActive
                .computeIfAbsent(safeKind, ignored -> new AtomicInteger())
                .incrementAndGet();
    }

    public void nettyChannelClosed(String kind) {
        if (!enabled) return;
        String safeKind = normalizeNettyChannelKind(kind);
        nettyChannelsClosed
                .computeIfAbsent(safeKind, ignored -> new LongAdder())
                .increment();
        nettyChannelsActive
                .computeIfAbsent(safeKind, ignored -> new AtomicInteger())
                .updateAndGet(value -> Math.max(0, value - 1));
    }

    public void nettyChannelException(String kind) {
        if (!enabled) return;
        String safeKind = normalizeNettyChannelKind(kind);
        nettyChannelExceptions
                .computeIfAbsent(safeKind, ignored -> new LongAdder())
                .increment();
    }

    public void registerNettyEventLoopSnapshotSupplier(Supplier<List<NettyEventLoopSnapshot>> supplier) {
        if (enabled) nettyEventLoopSnapshotSupplier = supplier;
    }

    /** Prometheus text exposition format. */
    public String prometheus() {
        if (!enabled) return "";
        StringBuilder out = new StringBuilder(16 * 1024);
        appendHttp(out);
        appendMcp(out);
        appendUpstream(out, "clever_upstream_mcp", "Upstream MCP", upstreamRequests, upstreamLatency);
        appendUpstream(out, "clever_a2a", "A2A outbound", a2aRequests, a2aLatency);
        appendUpstream(out, "clever_rest_tool", "REST Tool outbound", restToolRequests, restToolLatency);
        scalarCounter(
                out,
                "clever_rest_tool_output_schema_failures_total",
                "Successful REST Tool responses rejected by outputSchema validation.",
                restToolOutputSchemaFailures.sum());
        appendRestToolOauth(out);
        appendTasks(out);
        appendSubscriptions(out);
        appendNotificationOutbox(out);
        appendExecutor(out);
        appendAudit(out);
        appendTelemetry(out);
        appendJdbc(out);
        appendNetty(out);
        appendJvm(out);
        return out.toString();
    }

    private void appendHttp(StringBuilder out) {
        helpType(out, "clever_http_requests_total", "HTTP requests handled by registered Clever routes.", "counter");
        sortedEntries(httpRequests).forEach(entry -> {
            HttpKey key = entry.getKey();
            out.append("clever_http_requests_total{method=\"")
                    .append(escapeLabel(key.method()))
                    .append("\",route=\"")
                    .append(escapeLabel(key.route()))
                    .append("\",status_class=\"")
                    .append(key.statusClass())
                    .append("\"} ")
                    .append(entry.getValue().sum())
                    .append('\n');
        });
        histogramFamily(
                out,
                "clever_http_request_duration_seconds",
                "HTTP route handler latency in seconds.",
                httpLatency,
                key -> "method=\"" + escapeLabel(key.method()) + "\",route=\"" + escapeLabel(key.route()) + "\"");
    }

    private void appendMcp(StringBuilder out) {
        helpType(
                out,
                "clever_mcp_requests_total",
                "MCP JSON-RPC requests by bounded protocol method and outcome.",
                "counter");
        sortedEntries(mcpRequests).forEach(entry -> {
            OperationKey key = entry.getKey();
            out.append("clever_mcp_requests_total{method=\"")
                    .append(escapeLabel(key.operation()))
                    .append("\",outcome=\"")
                    .append(key.outcome())
                    .append("\"} ")
                    .append(entry.getValue().sum())
                    .append('\n');
        });
        histogramFamily(
                out,
                "clever_mcp_request_duration_seconds",
                "MCP request latency in seconds.",
                mcpLatency,
                key -> "method=\"" + escapeLabel(key) + "\"");
    }

    private static void appendUpstream(
            StringBuilder out,
            String prefix,
            String helpPrefix,
            Map<UpstreamKey, LongAdder> requests,
            Map<String, Histogram> latency) {
        String counter = prefix + "_requests_total";
        helpType(out, counter, helpPrefix + " requests by bounded method, status class and outcome.", "counter");
        sortedEntries(requests).forEach(entry -> {
            UpstreamKey key = entry.getKey();
            out.append(counter)
                    .append("{method=\"")
                    .append(escapeLabel(key.method()))
                    .append("\",status_class=\"")
                    .append(key.statusClass())
                    .append("\",outcome=\"")
                    .append(key.outcome())
                    .append("\"} ")
                    .append(entry.getValue().sum())
                    .append('\n');
        });
        histogramFamily(
                out,
                prefix + "_request_duration_seconds",
                helpPrefix + " request latency in seconds.",
                latency,
                key -> "method=\"" + escapeLabel(key) + "\"");
    }

    private void appendTasks(StringBuilder out) {
        helpType(out, "clever_task_operations_total", "Task operations by bounded operation and outcome.", "counter");
        sortedEntries(taskOperations).forEach(entry -> {
            OperationKey key = entry.getKey();
            out.append("clever_task_operations_total{operation=\"")
                    .append(key.operation())
                    .append("\",outcome=\"")
                    .append(key.outcome())
                    .append("\"} ")
                    .append(entry.getValue().sum())
                    .append('\n');
        });
        histogramFamily(
                out,
                "clever_task_operation_duration_seconds",
                "Task operation latency in seconds.",
                taskLatency,
                key -> "operation=\"" + key + "\"");
        helpType(
                out,
                "clever_task_runtime_observations_rejected_total",
                "Task runtime snapshots rejected by the upstream-version or poll-lease fence.",
                "counter");
        sortedEntries(taskRuntimeObservationsRejected).forEach(entry -> {
            TaskRuntimeRejectionKey key = entry.getKey();
            out.append("clever_task_runtime_observations_rejected_total{source=\"")
                    .append(key.source())
                    .append("\",reason=\"")
                    .append(key.reason())
                    .append("\"} ")
                    .append(entry.getValue().sum())
                    .append('\n');
        });
        helpType(out, "clever_task_cleanup_runs_total", "Task cleanup runs by outcome.", "counter");
        sortedEntries(taskCleanupRuns).forEach(entry -> out.append("clever_task_cleanup_runs_total{outcome=\"")
                .append(entry.getKey())
                .append("\"} ")
                .append(entry.getValue().sum())
                .append('\n'));
        scalarCounter(
                out,
                "clever_task_cleanup_deleted_total",
                "Expired durable Task bindings deleted by cleanup runs.",
                taskCleanupDeleted.sum());
        histogram(
                out,
                "clever_task_cleanup_duration_seconds",
                "Task cleanup run latency in seconds.",
                taskCleanupLatency);
    }

    private void appendRestToolOauth(StringBuilder out) {
        scalarCounter(
                out,
                "clever_rest_tool_oauth_cache_hits_total",
                "REST Tool OAuth client-credentials cache hits.",
                restToolOauthCacheHits.sum());
        scalarCounter(
                out,
                "clever_rest_tool_oauth_cache_misses_total",
                "REST Tool OAuth client-credentials cache misses.",
                restToolOauthCacheMisses.sum());
        scalarCounter(
                out,
                "clever_rest_tool_oauth_invalidations_total",
                "Cached REST Tool OAuth credentials invalidated after rejection.",
                restToolOauthInvalidations.sum());
        scalarCounter(
                out,
                "clever_rest_tool_oauth_401_retries_total",
                "REST Tool requests retried once after an OAuth-authenticated upstream 401.",
                restToolOauth401Retries.sum());
        scalarCounter(
                out,
                "clever_rest_tool_oauth_401_retry_failures_total",
                "REST Tool OAuth 401 retries that were rejected with a second 401.",
                restToolOauth401RetryFailures.sum());
        helpType(
                out,
                "clever_rest_tool_oauth_token_acquisitions_total",
                "Logical REST Tool OAuth token acquisitions by outcome.",
                "counter");
        sortedEntries(restToolOauthTokenAcquisitions)
                .forEach(entry -> out.append("clever_rest_tool_oauth_token_acquisitions_total{outcome=\"")
                        .append(entry.getKey())
                        .append("\"} ")
                        .append(entry.getValue().sum())
                        .append('\n'));
        histogram(
                out,
                "clever_rest_tool_oauth_token_acquisition_duration_seconds",
                "REST Tool OAuth logical token acquisition latency in seconds.",
                restToolOauthTokenAcquisitionLatency);
    }

    private void appendSubscriptions(StringBuilder out) {
        scalarCounter(
                out, "clever_subscriptions_opened_total", "Subscription streams accepted.", subscriptionsOpened.sum());
        scalarCounter(
                out,
                "clever_subscriptions_rejected_total",
                "Subscription streams rejected at admission.",
                subscriptionsRejected.sum());
        scalarCounter(
                out,
                "clever_subscriptions_completed_total",
                "Subscription streams released or completed.",
                subscriptionsCompleted.sum());
        scalarCounter(
                out,
                "clever_subscription_events_delivered_total",
                "Subscription notification events delivered.",
                subscriptionEvents.sum());
        scalarCounter(
                out,
                "clever_subscription_heartbeats_total",
                "Subscription keepalive heartbeats emitted.",
                subscriptionHeartbeats.sum());
        scalarCounter(
                out,
                "clever_subscription_stale_task_events_suppressed_total",
                "Durable Task events suppressed because their upstream lastUpdatedAt is older than persisted Task state.",
                subscriptionStaleTaskEventsSuppressed.sum());
        scalarGauge(
                out,
                "clever_subscriptions_active",
                "Currently active subscription streams.",
                activeSubscriptions.get());
        histogram(
                out,
                "clever_subscription_cursor_snapshot_duration_seconds",
                "Time spent establishing the durable notification cursor boundary, including JDBC connection, publication-fence wait, cursor query, and commit.",
                subscriptionCursorSnapshotLatency);
        scalarCounter(
                out,
                "clever_subscription_cursor_snapshot_failures_total",
                "Subscription cursor snapshot attempts that failed before a stream was admitted.",
                subscriptionCursorSnapshotFailures.sum());
    }

    private void appendNotificationOutbox(StringBuilder out) {
        scalarCounter(
                out,
                "clever_notification_outbox_dispatched_total",
                "Durable notification outbox rows promoted into the ordered journal.",
                notificationOutboxDispatched.sum());
        scalarCounter(
                out,
                "clever_notification_outbox_dispatch_failures_total",
                "Notification outbox dispatch cycles that failed before successful completion.",
                notificationOutboxDispatchFailures.sum());
        histogram(
                out,
                "clever_notification_outbox_dispatch_duration_seconds",
                "Notification outbox promotion batch attempt latency in seconds.",
                notificationOutboxDispatchLatency);
        scalarCounter(
                out,
                "clever_notification_outbox_processed_total",
                "Due notification outbox rows processed by dispatch attempts, including durably deferred poison rows.",
                notificationOutboxProcessed.sum());
        helpType(
                out,
                "clever_notification_outbox_dispatch_attempts_total",
                "Notification outbox dispatch attempts by bounded result class.",
                "counter");
        sortedEntries(notificationOutboxDispatchAttempts)
                .forEach(entry -> out.append("clever_notification_outbox_dispatch_attempts_total{outcome=\"")
                        .append(entry.getKey())
                        .append("\"} ")
                        .append(entry.getValue().sum())
                        .append('\n'));
        histogramFamily(
                out,
                "clever_notification_outbox_dispatch_attempt_duration_seconds",
                "Notification outbox dispatch attempt latency by bounded result class.",
                notificationOutboxDispatchAttemptLatency,
                outcome -> "outcome=\"" + outcome + "\"");
        histogram(
                out,
                "clever_notification_outbox_dispatch_outside_fence_duration_seconds",
                "Notification outbox fenced dispatch-attempt time spent outside publication-fence wait/hold.",
                notificationOutboxDispatchOutsideFenceLatency);
        histogram(
                out,
                "clever_notification_outbox_dispatch_run_duration_seconds",
                "Wall-clock duration of one notification outbox dispatcher run, including best-effort status sampling.",
                notificationOutboxDispatchRunLatency);
        histogram(
                out,
                "clever_notification_outbox_dispatch_schedule_lag_seconds",
                "Delay beyond the configured fixed-delay interval between one completed dispatcher run and the next start.",
                notificationOutboxDispatchScheduleLagLatency);
        histogram(
                out,
                "clever_notification_outbox_publish_fence_wait_duration_seconds",
                "Time notification outbox promotion waits to acquire the global publication fence.",
                notificationOutboxPublishFenceWaitLatency);
        histogram(
                out,
                "clever_notification_outbox_publish_fence_hold_duration_seconds",
                "Time notification outbox promotion holds the global publication fence through commit.",
                notificationOutboxPublishFenceHoldLatency);
        histogramFamily(
                out,
                "clever_notification_outbox_publish_fence_phase_duration_seconds",
                "Notification outbox publication-fence hold time by bounded critical-section phase.",
                notificationOutboxPublishFencePhaseLatency,
                phase -> "phase=\"" + phase + "\"");
        scalarCounter(
                out,
                "clever_notification_outbox_publish_fence_batches_total",
                "Notification outbox dispatch attempts that acquired the global publication fence.",
                notificationOutboxPublishFenceBatches.sum());
        scalarCounter(
                out,
                "clever_notification_outbox_publish_fence_processed_rows_total",
                "Due notification outbox rows processed while holding the global publication fence.",
                notificationOutboxPublishFenceProcessedRows.sum());
        scalarCounter(
                out,
                "clever_notification_outbox_publish_fence_promoted_rows_total",
                "Notification outbox rows promoted into the journal while holding the global publication fence.",
                notificationOutboxPublishFencePromotedRows.sum());
        helpType(
                out,
                "clever_notification_outbox_publish_fence_batch_occupancy_total",
                "Notification outbox fenced dispatch batches by bounded occupancy class.",
                "counter");
        sortedEntries(notificationOutboxPublishFenceOccupancy).forEach(entry -> out.append(
                        "clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=\"")
                .append(entry.getKey())
                .append("\"} ")
                .append(entry.getValue().sum())
                .append('\n'));
        scalarGauge(
                out,
                "clever_notification_outbox_dispatch_batch_size",
                "Configured maximum notification outbox rows processed by one bounded dispatch attempt.",
                notificationOutboxDispatchBatchSize.get());
        scalarGauge(
                out,
                "clever_notification_outbox_dispatch_max_batches_per_run",
                "Configured maximum notification outbox batches processed by one dispatcher run.",
                notificationOutboxMaxBatchesPerRun.get());
        scalarGauge(
                out,
                "clever_notification_outbox_dispatch_interval_seconds",
                "Configured delay between completed notification outbox dispatcher runs.",
                notificationOutboxDispatchIntervalSeconds);
        helpType(
                out,
                "clever_notification_outbox_dispatch_runs_total",
                "Notification outbox dispatcher runs by bounded completion outcome.",
                "counter");
        sortedEntries(notificationOutboxDispatchRuns)
                .forEach(entry -> out.append("clever_notification_outbox_dispatch_runs_total{outcome=\"")
                        .append(entry.getKey())
                        .append("\"} ")
                        .append(entry.getValue().sum())
                        .append('\n'));
        helpType(
                out,
                "clever_notification_outbox_dispatch_budget_exhaustions_total",
                "Notification outbox batch-budget exhaustion by rows processed across the whole run.",
                "counter");
        sortedEntries(notificationOutboxDispatchBudgetExhaustions).forEach(entry -> out.append(
                        "clever_notification_outbox_dispatch_budget_exhaustions_total{composition=\"")
                .append(entry.getKey())
                .append("\"} ")
                .append(entry.getValue().sum())
                .append('\n'));
        NotificationOutboxStatusSnapshot status = notificationOutboxStatus;
        scalarGauge(
                out,
                "clever_notification_outbox_pending",
                "Durable notification outbox rows pending journal promotion.",
                status.pending());
        scalarGauge(
                out,
                "clever_notification_outbox_deferred",
                "Pending notification outbox rows currently deferred after a decode failure.",
                status.deferred());
        scalarGauge(
                out,
                "clever_notification_outbox_ready",
                "Due notification outbox rows eligible for immediate dispatch.",
                status.ready());
        scalarGauge(
                out,
                "clever_notification_outbox_max_dispatch_attempts",
                "Highest dispatch attempt count among currently pending notification outbox rows.",
                status.maxDispatchAttempts());
        scalarGauge(
                out,
                "clever_notification_outbox_oldest_age_seconds",
                "Age in seconds of the oldest pending durable notification outbox row, including deferred rows.",
                status.oldestAgeMillis() / 1000.0d);
        scalarGauge(
                out,
                "clever_notification_outbox_oldest_ready_age_seconds",
                "Time in seconds that the oldest due notification outbox row has been continuously eligible for immediate dispatch.",
                status.oldestReadyAgeMillis() / 1000.0d);
        scalarGauge(
                out,
                "clever_notification_outbox_oldest_ready_age_available",
                "Whether oldest-ready notification outbox age is known exactly for the latest status sample.",
                status.oldestReadyAgeAvailable());
        scalarGauge(
                out,
                "clever_notification_outbox_status_sample_interval_seconds",
                "Configured interval between notification outbox status samples.",
                notificationOutboxStatusSampleIntervalSeconds);
        scalarCounter(
                out,
                "clever_notification_outbox_status_sample_failures_total",
                "Best-effort notification outbox status samples that failed.",
                notificationOutboxStatusSampleFailures.sum());
        histogramFamily(
                out,
                "clever_notification_outbox_status_sample_duration_seconds",
                "Notification outbox status-sample query latency by bounded outcome.",
                notificationOutboxStatusSampleLatency,
                outcome -> "outcome=\"" + outcome + "\"");
        scalarGauge(
                out,
                "clever_notification_outbox_status_last_success_unixtime_seconds",
                "Unix time of the latest successful notification outbox status sample, or zero before the first success.",
                status.lastSuccessMillis() / 1000.0d);
    }

    private void appendExecutor(StringBuilder out) {
        scalarCounter(
                out,
                "clever_business_executor_submitted_total",
                "Business executor tasks submitted.",
                executorSubmitted.sum());
        scalarCounter(
                out,
                "clever_business_executor_completed_total",
                "Business executor tasks completed successfully.",
                executorCompleted.sum());
        scalarCounter(
                out,
                "clever_business_executor_failed_total",
                "Business executor tasks completed exceptionally.",
                executorFailed.sum());
        scalarCounter(
                out,
                "clever_business_executor_rejected_total",
                "Business executor submissions rejected during shutdown.",
                executorRejected.sum());
        scalarGauge(
                out, "clever_business_executor_active", "Currently executing business tasks.", executorActive.get());
    }

    private void appendAudit(StringBuilder out) {
        scalarCounter(
                out,
                "clever_audit_writes_succeeded_total",
                "Audit records persisted successfully.",
                auditWritesSucceeded.sum());
        scalarCounter(
                out,
                "clever_audit_writes_failed_total",
                "Best-effort audit persistence failures.",
                auditWritesFailed.sum());
    }

    private void appendTelemetry(StringBuilder out) {
        scalarCounter(
                out,
                "clever_telemetry_spans_enqueued_total",
                "Sampled spans accepted by the asynchronous trace exporter.",
                telemetrySpansEnqueued.sum());
        scalarCounter(
                out,
                "clever_telemetry_spans_dropped_total",
                "Sampled spans dropped because the bounded exporter queue was full.",
                telemetrySpansDropped.sum());
        scalarCounter(
                out,
                "clever_telemetry_spans_exported_total",
                "Spans accepted by the OTLP collector.",
                telemetrySpansExported.sum());
        scalarCounter(
                out,
                "clever_telemetry_export_failures_total",
                "OTLP trace batches that permanently failed export.",
                telemetryExportFailures.sum());
    }

    private void appendJdbc(StringBuilder out) {
        helpType(
                out,
                "clever_jdbc_connection_acquires_total",
                "JDBC connection acquisition attempts by outcome.",
                "counter");
        sortedEntries(jdbcConnectionAcquires)
                .forEach(entry -> out.append("clever_jdbc_connection_acquires_total{outcome=\"")
                        .append(entry.getKey())
                        .append("\"} ")
                        .append(entry.getValue().sum())
                        .append('\n'));
        histogram(
                out,
                "clever_jdbc_connection_acquire_duration_seconds",
                "JDBC connection acquisition latency in seconds.",
                jdbcConnectionAcquireLatency);

        helpType(
                out,
                "clever_jdbc_statements_total",
                "JDBC statements executed by bounded SQL operation and outcome.",
                "counter");
        sortedEntries(jdbcStatements).forEach(entry -> {
            OperationKey key = entry.getKey();
            out.append("clever_jdbc_statements_total{operation=\"")
                    .append(key.operation())
                    .append("\",outcome=\"")
                    .append(key.outcome())
                    .append("\"} ")
                    .append(entry.getValue().sum())
                    .append('\n');
        });
        histogramFamily(
                out,
                "clever_jdbc_statement_duration_seconds",
                "JDBC statement latency in seconds.",
                jdbcStatementLatency,
                key -> "operation=\"" + key + "\"");

        JdbcPoolSnapshot pool = safeJdbcPoolSnapshot();
        if (pool != null) {
            scalarGauge(
                    out,
                    "clever_jdbc_pool_active_connections",
                    "Active connections in the JDBC pool.",
                    Math.max(0, pool.active()));
            scalarGauge(
                    out,
                    "clever_jdbc_pool_idle_connections",
                    "Idle connections in the JDBC pool.",
                    Math.max(0, pool.idle()));
            scalarGauge(
                    out,
                    "clever_jdbc_pool_total_connections",
                    "Total connections in the JDBC pool.",
                    Math.max(0, pool.total()));
            scalarGauge(
                    out,
                    "clever_jdbc_pool_pending_threads",
                    "Threads currently waiting for a JDBC connection.",
                    Math.max(0, pool.pending()));
        }
    }

    private void appendNetty(StringBuilder out) {
        appendNettyCounter(
                out,
                "clever_netty_channels_opened_total",
                "Netty channels opened by bounded kind.",
                nettyChannelsOpened);
        appendNettyCounter(
                out,
                "clever_netty_channels_closed_total",
                "Netty channels closed by bounded kind.",
                nettyChannelsClosed);
        appendNettyCounter(
                out,
                "clever_netty_channel_exceptions_total",
                "Netty channel exceptions observed by bounded kind.",
                nettyChannelExceptions);
        helpType(out, "clever_netty_channels_active", "Currently active Netty channels by bounded kind.", "gauge");
        sortedEntries(nettyChannelsActive).forEach(entry -> out.append("clever_netty_channels_active{kind=\"")
                .append(entry.getKey())
                .append("\"} ")
                .append(entry.getValue().get())
                .append('\n'));

        List<NettyEventLoopSnapshot> snapshots = safeNettyEventLoopSnapshots();
        if (!snapshots.isEmpty()) {
            helpType(
                    out, "clever_netty_event_loop_threads", "Configured Netty event-loop executors by group.", "gauge");
            helpType(out, "clever_netty_event_loop_pending_tasks", "Pending Netty event-loop tasks by group.", "gauge");
            for (NettyEventLoopSnapshot snapshot : snapshots) {
                String group = normalizeNettyEventLoopGroup(snapshot.group());
                out.append("clever_netty_event_loop_threads{group=\"")
                        .append(group)
                        .append("\"} ")
                        .append(Math.max(0, snapshot.executors()))
                        .append('\n');
                out.append("clever_netty_event_loop_pending_tasks{group=\"")
                        .append(group)
                        .append("\"} ")
                        .append(Math.max(0L, snapshot.pendingTasks()))
                        .append('\n');
            }
        }
    }

    private static String notificationOutboxDispatchOutcome(int dispatched, int processed) {
        if (processed == 0) return "empty";
        if (dispatched == 0) return "poison_only";
        return dispatched == processed ? "promoted" : "mixed";
    }

    private static String notificationOutboxBudgetComposition(int dispatched, int processed) {
        if (processed <= 0 || dispatched < 0 || dispatched > processed) return "mixed";
        if (dispatched == 0) return "poison_only";
        return dispatched == processed ? "promoted_only" : "mixed";
    }

    private static String notificationOutboxFenceOccupancy(int processed, int batchSize) {
        if (processed <= 0) return "empty";
        if (processed == 1) return "singleton";
        if (batchSize > 0 && processed >= batchSize) return "full";
        return "partial";
    }

    private static void appendNettyCounter(StringBuilder out, String name, String help, Map<String, LongAdder> values) {
        helpType(out, name, help, "counter");
        sortedEntries(values).forEach(entry -> out.append(name)
                .append("{kind=\"")
                .append(entry.getKey())
                .append("\"} ")
                .append(entry.getValue().sum())
                .append('\n'));
    }

    private JdbcPoolSnapshot safeJdbcPoolSnapshot() {
        Supplier<JdbcPoolSnapshot> supplier = jdbcPoolSnapshotSupplier;
        if (supplier == null) return null;
        try {
            return supplier.get();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private List<NettyEventLoopSnapshot> safeNettyEventLoopSnapshots() {
        Supplier<List<NettyEventLoopSnapshot>> supplier = nettyEventLoopSnapshotSupplier;
        if (supplier == null) return List.of();
        try {
            List<NettyEventLoopSnapshot> snapshots = supplier.get();
            if (snapshots == null || snapshots.isEmpty()) return List.of();
            List<NettyEventLoopSnapshot> safe = new ArrayList<>(snapshots.size());
            for (NettyEventLoopSnapshot snapshot : snapshots) {
                if (snapshot != null && NETTY_EVENT_LOOP_GROUPS.contains(snapshot.group())) safe.add(snapshot);
            }
            safe.sort(Comparator.comparing(NettyEventLoopSnapshot::group));
            return List.copyOf(safe);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    private static void histogram(StringBuilder out, String name, String help, Histogram histogram) {
        helpType(out, name, help, "histogram");
        Histogram.Snapshot snapshot = histogram.snapshot();
        long cumulative = 0L;
        for (int i = 0; i < LATENCY_BUCKETS_SECONDS.length; i++) {
            cumulative += snapshot.bucketCounts()[i];
            out.append(name)
                    .append("_bucket{le=\"")
                    .append(formatBucket(LATENCY_BUCKETS_SECONDS[i]))
                    .append("\"} ")
                    .append(cumulative)
                    .append('\n');
        }
        out.append(name)
                .append("_bucket{le=\"+Inf\"} ")
                .append(snapshot.count())
                .append('\n');
        out.append(name)
                .append("_sum ")
                .append(formatDouble(snapshot.sumSeconds()))
                .append('\n');
        out.append(name).append("_count ").append(snapshot.count()).append('\n');
    }

    private static void appendJvm(StringBuilder out) {
        Runtime runtime = Runtime.getRuntime();
        RuntimeMXBean runtimeMx = ManagementFactory.getRuntimeMXBean();
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        long used = runtime.totalMemory() - runtime.freeMemory();
        scalarGauge(out, "clever_jvm_memory_used_bytes", "Approximate JVM heap memory currently used.", used);
        scalarGauge(
                out,
                "clever_jvm_memory_committed_bytes",
                "JVM heap memory currently committed.",
                runtime.totalMemory());
        scalarGauge(out, "clever_jvm_memory_max_bytes", "Maximum JVM heap memory.", runtime.maxMemory());
        scalarGauge(
                out,
                "clever_jvm_threads_live",
                "Live JVM platform threads reported by ThreadMXBean.",
                threads.getThreadCount());
        scalarGauge(
                out, "clever_jvm_threads_daemon", "Live daemon JVM platform threads.", threads.getDaemonThreadCount());
        scalarGauge(out, "clever_jvm_threads_peak", "Peak live JVM platform threads.", threads.getPeakThreadCount());
        scalarGauge(
                out,
                "clever_jvm_available_processors",
                "Processors visible to the JVM.",
                runtime.availableProcessors());
        scalarGauge(
                out, "clever_process_uptime_seconds", "JVM process uptime in seconds.", runtimeMx.getUptime() / 1000.0);
        scalarGauge(
                out,
                "clever_process_start_time_seconds",
                "JVM process start time as Unix seconds.",
                runtimeMx.getStartTime() / 1000.0);
    }

    private static <K> void histogramFamily(
            StringBuilder out, String name, String help, Map<K, Histogram> histograms, LabelRenderer<K> labels) {
        helpType(out, name, help, "histogram");
        sortedEntries(histograms).forEach(entry -> {
            String renderedLabels = labels.render(entry.getKey());
            Histogram.Snapshot snapshot = entry.getValue().snapshot();
            long cumulative = 0L;
            for (int i = 0; i < LATENCY_BUCKETS_SECONDS.length; i++) {
                cumulative += snapshot.bucketCounts()[i];
                out.append(name)
                        .append("_bucket{")
                        .append(renderedLabels)
                        .append(",le=\"")
                        .append(formatBucket(LATENCY_BUCKETS_SECONDS[i]))
                        .append("\"} ")
                        .append(cumulative)
                        .append('\n');
            }
            out.append(name)
                    .append("_bucket{")
                    .append(renderedLabels)
                    .append(",le=\"+Inf\"} ")
                    .append(snapshot.count())
                    .append('\n');
            out.append(name)
                    .append("_sum{")
                    .append(renderedLabels)
                    .append("} ")
                    .append(formatDouble(snapshot.sumSeconds()))
                    .append('\n');
            out.append(name)
                    .append("_count{")
                    .append(renderedLabels)
                    .append("} ")
                    .append(snapshot.count())
                    .append('\n');
        });
    }

    private static void scalarCounter(StringBuilder out, String name, String help, long value) {
        helpType(out, name, help, "counter");
        out.append(name).append(' ').append(value).append('\n');
    }

    private static void scalarGauge(StringBuilder out, String name, String help, long value) {
        helpType(out, name, help, "gauge");
        out.append(name).append(' ').append(value).append('\n');
    }

    private static void scalarGauge(StringBuilder out, String name, String help, double value) {
        helpType(out, name, help, "gauge");
        out.append(name).append(' ').append(formatDouble(value)).append('\n');
    }

    private static void helpType(StringBuilder out, String name, String help, String type) {
        out.append("# HELP ").append(name).append(' ').append(help).append('\n');
        out.append("# TYPE ").append(name).append(' ').append(type).append('\n');
    }

    private static String normalizeHttpMethod(String method) {
        if (method == null) return "OTHER";
        String upper = method.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "HEAD" -> upper;
            default -> "OTHER";
        };
    }

    private static String normalizeRouteTemplate(String route) {
        if (route == null || route.isBlank()) return "unmatched";
        String value = route.length() > 256 ? route.substring(0, 256) : route;
        // Templates originate only from Router registration. Strip line/control characters defensively before
        // exposition.
        return value.replace('\n', '_').replace('\r', '_').replace('\0', '_');
    }

    public static String normalizeMcpMethod(String method) {
        if (method == null) return "other";
        String normalized = method.trim().toLowerCase(Locale.ROOT);
        return MCP_METHODS.contains(normalized) ? normalized : "other";
    }

    public static String normalizeA2AMethod(String method) {
        if (method == null) return "other";
        String normalized = method.trim().toLowerCase(Locale.ROOT);
        return A2A_METHODS.contains(normalized) ? normalized : "other";
    }

    private static String normalizeJdbcOperation(String operation) {
        if (operation == null) return "other";
        String normalized = operation.trim().toLowerCase(Locale.ROOT);
        return JDBC_OPERATIONS.contains(normalized) ? normalized : "other";
    }

    private static String normalizeNettyChannelKind(String kind) {
        if (kind == null) return "tcp";
        String normalized = kind.trim().toLowerCase(Locale.ROOT);
        return NETTY_CHANNEL_KINDS.contains(normalized) ? normalized : "other";
    }

    private static String normalizeNettyEventLoopGroup(String group) {
        return NETTY_EVENT_LOOP_GROUPS.contains(group) ? group : "worker";
    }

    private static String normalizeOutcome(String outcome) {
        if (outcome == null) return "internal_error";
        String normalized = outcome.trim().toLowerCase(Locale.ROOT);
        return OUTCOMES.contains(normalized) ? normalized : "internal_error";
    }

    public static String outcomeForHttpStatus(int status) {
        if (status >= 200 && status < 400) return "success";
        if (status >= 400 && status < 500) return "client_error";
        if (status >= 500 && status < 600) return "upstream_error";
        return "internal_error";
    }

    private static String statusClass(int status) {
        return status >= 100 && status <= 999 ? (status / 100) + "xx" : "other";
    }

    private static long elapsedNanos(long startedNanos) {
        if (startedNanos <= 0) return 0L;
        return Math.max(0L, System.nanoTime() - startedNanos);
    }

    private static double elapsedSeconds(long startedNanos) {
        return nanosToSeconds(elapsedNanos(startedNanos));
    }

    private static double nanosToSeconds(long nanos) {
        return Math.max(0L, nanos) / 1_000_000_000.0;
    }

    private static String escapeLabel(String value) {
        return value.replace("\\", "\\\\")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\"", "\\\"");
    }

    private static String formatBucket(double value) {
        if (value < 1.0) return String.format(Locale.ROOT, "%.3f", value);
        return value == Math.rint(value) ? Long.toString((long) value) : String.format(Locale.ROOT, "%.1f", value);
    }

    private static String formatDouble(double value) {
        if (!Double.isFinite(value)) return "0";
        return Double.toString(value);
    }

    private static <K, V> List<Map.Entry<K, V>> sortedEntries(Map<K, V> map) {
        List<Map.Entry<K, V>> entries = new ArrayList<>(map.entrySet());
        entries.sort(Comparator.comparing(entry -> entry.getKey().toString()));
        return entries;
    }

    private record NotificationOutboxStatusSnapshot(
            long pending,
            long deferred,
            long ready,
            long maxDispatchAttempts,
            long oldestAgeMillis,
            long oldestReadyAgeMillis,
            long oldestReadyAgeAvailable,
            long lastSuccessMillis) {
        private static NotificationOutboxStatusSnapshot empty() {
            return new NotificationOutboxStatusSnapshot(0L, 0L, 0L, 0L, 0L, 0L, 1L, 0L);
        }
    }

    private record HttpKey(String method, String route, String statusClass) {}

    private record RouteKey(String method, String route) {}

    private record OperationKey(String operation, String outcome) {}

    private record UpstreamKey(String method, String outcome, String statusClass) {}

    private record TaskRuntimeRejectionKey(String source, String reason) {}

    public record JdbcPoolSnapshot(int active, int idle, int total, int pending) {}

    public record NettyEventLoopSnapshot(String group, int executors, long pendingTasks) {
        public NettyEventLoopSnapshot {
            group = normalizeNettyEventLoopGroup(group);
        }
    }

    @FunctionalInterface
    private interface LabelRenderer<K> {
        String render(K key);
    }

    private static final class Histogram {
        private final LongAdder[] buckets = new LongAdder[LATENCY_BUCKETS_SECONDS.length];
        private final LongAdder count = new LongAdder();
        private final DoubleAdder sum = new DoubleAdder();

        private Histogram() {
            for (int i = 0; i < buckets.length; i++) buckets[i] = new LongAdder();
        }

        private void observe(double seconds) {
            double safe = Double.isFinite(seconds) && seconds >= 0.0 ? seconds : 0.0;
            boolean recorded = false;
            for (int i = 0; i < LATENCY_BUCKETS_SECONDS.length; i++) {
                if (!recorded && safe <= LATENCY_BUCKETS_SECONDS[i]) {
                    buckets[i].increment();
                    recorded = true;
                }
            }
            count.increment();
            sum.add(safe);
        }

        private Snapshot snapshot() {
            long[] values = new long[buckets.length];
            for (int i = 0; i < buckets.length; i++) values[i] = buckets[i].sum();
            return new Snapshot(values, count.sum(), sum.sum());
        }

        private record Snapshot(long[] bucketCounts, long count, double sumSeconds) {}
    }
}
