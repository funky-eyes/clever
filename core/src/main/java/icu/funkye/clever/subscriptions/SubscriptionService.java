package icu.funkye.clever.subscriptions;

import icu.funkye.clever.CleverVersion;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcp.McpResultSemantics;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.registry.GatewayDirectProxySelector;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskCapability;
import icu.funkye.clever.tasks.TaskProxyService;
import icu.funkye.clever.tasks.TaskStatusFingerprint;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.McpUpstreamClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** MCP 2026-07-28 subscriptions/listen served over one request-scoped SSE response stream. */
public final class SubscriptionService implements AutoCloseable {
    public static final String SUBSCRIPTION_ID_META_KEY = "io.modelcontextprotocol/subscriptionId";
    private static final Logger LOG = LoggerFactory.getLogger(SubscriptionService.class);
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final int JOURNAL_BATCH = 256;

    private final AuthService auth;
    private final boolean authRequired;
    private final RegistryStore registry;
    private final ServerStore servers;
    private final TaskStore tasks;
    private final TaskProxyService taskProxy;
    private final NotificationJournal journal;
    private final CleverConfig config;
    private final PlatformRuntimeMetrics metrics;
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicBoolean closing = new AtomicBoolean();

    public SubscriptionService(
            AuthService auth,
            boolean authRequired,
            RegistryStore registry,
            ServerStore servers,
            TaskStore tasks,
            McpUpstreamClient upstream,
            NotificationJournal journal,
            CleverConfig config) {
        this(
                auth,
                authRequired,
                registry,
                servers,
                tasks,
                upstream,
                journal,
                config,
                PlatformRuntimeMetrics.disabled());
    }

    public SubscriptionService(
            AuthService auth,
            boolean authRequired,
            RegistryStore registry,
            ServerStore servers,
            TaskStore tasks,
            McpUpstreamClient upstream,
            NotificationJournal journal,
            CleverConfig config,
            PlatformRuntimeMetrics metrics) {
        this.auth = auth;
        this.authRequired = authRequired;
        this.registry = registry;
        this.servers = servers;
        this.tasks = tasks;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.taskProxy = new TaskProxyService(registry, tasks, upstream, servers, metrics);
        this.journal = journal;
        this.config = config;
    }

    public GatewayResponse listen(JsonNode requestId, JsonNode params, GatewayRequest request, String serverId)
            throws Exception {
        if (requestId == null || requestId.isNull()) {
            throw new McpServiceException(-32602, "subscriptions/listen requires a JSON-RPC request id");
        }
        if (closing.get()) throw new McpServiceException(-32603, "Subscription service is shutting down");

        ServerRecord server = requireServerScope(request.principal(), serverId);
        SubscriptionFilter filter = validateAndAuthorizeFilter(params, request, server);
        // Start the lifetime fence before taking the journal cursor snapshot. Any delay in latestSequence() or in
        // starting the response stream must consume, not extend, the configured retention-protected lifetime.
        long lifetimeStartedNanos = System.nanoTime();
        long cursorSnapshotStartedNanos = metrics.startTimer();
        long cursor;
        try {
            cursor = journal.latestSequence();
            metrics.observeSubscriptionCursorSnapshot(cursorSnapshotStartedNanos, true);
        } catch (Exception | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/SubscriptionService.java:126", failure);
            metrics.observeSubscriptionCursorSnapshot(cursorSnapshotStartedNanos, false);
            throw failure;
        }

        if (active.incrementAndGet() > config.maxSubscriptions()) {
            active.decrementAndGet();
            metrics.subscriptionRejected();
            throw new McpServiceException(-32603, "Subscription capacity exceeded");
        }
        metrics.subscriptionOpened();
        AtomicBoolean released = new AtomicBoolean();
        Runnable release = () -> {
            if (released.compareAndSet(false, true)) {
                active.decrementAndGet();
                metrics.subscriptionClosed();
            }
        };
        JsonNode idCopy = requestId.deepCopy();
        JsonNode metaCopy =
                params.path("_meta").isObject() ? params.path("_meta").deepCopy() : JSON.createObjectNode();
        Principal initialPrincipal = request.principal();
        String leaseOwner = UUID.randomUUID().toString();
        ObjectNode acknowledgement = acknowledgement(idCopy, filter);

        try {
            return GatewayResponse.stream(
                    200,
                    Map.of(
                            "content-type", "text/event-stream; charset=utf-8",
                            "cache-control", "no-cache, no-transform",
                            "x-accel-buffering", "no"),
                    sink -> {
                        try {
                            runStream(
                                    sink,
                                    idCopy,
                                    metaCopy,
                                    acknowledgement,
                                    filter,
                                    request,
                                    initialPrincipal,
                                    serverId,
                                    cursor,
                                    lifetimeStartedNanos,
                                    leaseOwner);
                        } finally {
                            release.run();
                        }
                    },
                    release);
        } catch (Throwable t) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/SubscriptionService.java:179", t);
            release.run();
            throw t;
        }
    }

    private void runStream(
            GatewayStreamSink sink,
            JsonNode requestId,
            JsonNode requestMeta,
            ObjectNode acknowledgement,
            SubscriptionFilter filter,
            GatewayRequest originalRequest,
            Principal initialPrincipal,
            String serverId,
            long initialCursor,
            long lifetimeStartedNanos,
            String leaseOwner)
            throws Exception {
        sink.write(sse(acknowledgement));
        long cursor = initialCursor;
        LinkedHashSet<String> activeTaskIds = new LinkedHashSet<>(filter.taskIds());
        // Bounded by this stream's accepted Task IDs. This suppresses duplicate
        // journal publications from the crash window between publish and
        // durable fingerprint update, without claiming global exactly-once.
        TaskEventStreamDeduplicator deliveredTaskStates = new TaskEventStreamDeduplicator();
        long lastHeartbeatNanos = System.nanoTime();

        while (sink.isOpen()) {
            long loopNanos = System.nanoTime();
            if (closing.get() || elapsedAtLeast(lifetimeStartedNanos, loopNanos, config.subscriptionMaxLifetime())) {
                sink.write(sse(gracefulResult(requestId)));
                return;
            }
            GatewayRequest currentRequest = reauthenticate(originalRequest, initialPrincipal);
            requireServerScope(currentRequest.principal(), serverId);
            pollTasks(activeTaskIds, requestMeta, currentRequest, serverId, leaseOwner);

            List<NotificationEvent> events = journal.readAfter(cursor, JOURNAL_BATCH);
            for (NotificationEvent event : events) {
                cursor = Math.max(cursor, event.sequence());
                if (matches(event, filter, currentRequest.principal(), serverId, activeTaskIds)) {
                    try {
                        // Journal rows are delivery hints, not authorization grants. An independently
                        // running replica can delete a Task or revoke its Gateway after our earlier
                        // poll/authorization check but before this event is read from the journal.
                        if (!stillAuthorizedTaskEvent(event, requestMeta, currentRequest, serverId, taskProxy)) {
                            activeTaskIds.remove(event.entityId());
                            continue;
                        }
                        if (staleTaskEvent(event)) continue;
                        ObjectNode rendered = notification(event, requestId, requestMeta);
                        // Validate the protocol result before hashing. Only a
                        // successfully written event is remembered, so a failed
                        // SSE write never falsely records delivery.
                        String fingerprint = deliveredTaskStates.fingerprint(event);
                        if (deliveredTaskStates.alreadySent(event, fingerprint)) continue;
                        sink.write(sse(rendered));
                        deliveredTaskStates.markSent(event, fingerprint);
                        metrics.subscriptionEventDelivered();
                        if (terminalTaskEvent(event)) {
                            activeTaskIds.remove(event.entityId());
                        }
                    } catch (McpServiceException invalidEvent) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/subscriptions/SubscriptionService.java:244",
                                invalidEvent);
                        // Durable journal rows are not trusted protocol output. A malformed/stale Task event must not
                        // poison the stream or cross the task identity boundary. A per-subscriber capability mismatch
                        // is different: this stream's capabilities are immutable, so the Task can never become
                        // deliverable here. Retire it now to prevent later polling from manufacturing repeated local
                        // failures or shared upstream/governance side effects.
                        if (retireTaskAfterInvalidNotification(event, invalidEvent)) {
                            activeTaskIds.remove(event.entityId());
                        }
                    }
                }
            }

            long heartbeatNowNanos = System.nanoTime();
            if (elapsedAtLeast(lastHeartbeatNanos, heartbeatNowNanos, config.subscriptionHeartbeatInterval())
                    && sink.isOpen()) {
                sink.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                metrics.subscriptionHeartbeat();
                lastHeartbeatNanos = heartbeatNowNanos;
            }
            if (events.size() < JOURNAL_BATCH) {
                long sleepNanos = boundedPollSleepNanos(
                        lifetimeStartedNanos,
                        System.nanoTime(),
                        config.subscriptionMaxLifetime(),
                        config.subscriptionPollInterval());
                if (sleepNanos > 0L) {
                    TimeUnit.NANOSECONDS.sleep(sleepNanos);
                }
            }
        }
    }

    private SubscriptionFilter validateAndAuthorizeFilter(JsonNode params, GatewayRequest request, ServerRecord server)
            throws Exception {
        JsonNode notifications = params.get("notifications");
        if (notifications == null || !notifications.isObject()) {
            throw new McpServiceException(-32602, "subscriptions/listen requires object params.notifications");
        }
        // Preserve selector ownership across all replicas without reading secrets.
        String directGatewayId;
        try {
            directGatewayId = GatewayDirectProxySelector.selectorId(request);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/SubscriptionService.java:290", invalid);
            throw new McpServiceException(-32602, "Invalid direct-proxy Gateway selector");
        }
        boolean tools = requestedBoolean(notifications, "toolsListChanged") && supportsTools(server);
        boolean prompts = requestedBoolean(notifications, "promptsListChanged") && supportsPrompts(server);
        boolean resources = requestedBoolean(notifications, "resourcesListChanged") && supportsResources(server);

        // Resource-update relay is deliberately not advertised/honored until Clever has an upstream update source.
        List<String> requestedResourceSubscriptions =
                validateStringArray(notifications.get("resourceSubscriptions"), "resourceSubscriptions");
        List<String> resourceSubscriptions = List.of();

        LinkedHashSet<String> taskIds = new LinkedHashSet<>();
        JsonNode requestedTasks = notifications.get("taskIds");
        // Enforce the raw entry budget again at the service boundary because
        // internal tests/providers may bypass HTTP validation. Duplicate IDs
        // also consume budget: otherwise 10,000 repeats could cause 10,000
        // authorization queries before the LinkedHashSet deduplicates them.
        if (requestedTasks != null
                && requestedTasks.isArray()
                && requestedTasks.size() > SubscriptionFilter.MAX_TASK_IDS) {
            throw new McpServiceException(-32602, "taskIds exceeds " + SubscriptionFilter.MAX_TASK_IDS + " entries");
        }
        if (directGatewayId != null) {
            // Direct Proxy is a root-only Task-ID-scoped stream; never inherit
            // global list-change or resource subscription visibility.
            if (server != null
                    || tools
                    || prompts
                    || resources
                    || !requestedResourceSubscriptions.isEmpty()
                    || requestedTasks == null
                    || !requestedTasks.isArray()
                    || requestedTasks.isEmpty()) {
                throw new McpServiceException(-32602, "Direct-proxy subscriptions require only non-empty taskIds");
            }
            // Check current secret-free Gateway authority before touching any
            // Task binding. The raw Task ID budget above remains authoritative.
            if (registry == null
                    || GatewayDirectProxySelector.authorized(
                                    registry, request, request.principal(), "tools.execute", false)
                            .isEmpty()) {
                throw new McpServiceException(-32602, "Task not found");
            }
        }
        if (requestedTasks != null && !requestedTasks.isNull()) {
            if (!requestedTasks.isArray()) {
                throw new McpServiceException(-32602, "taskIds must be an array of strings");
            }
            // Internal callers can bypass the HTTP validator: reject huge
            // opaque handles before checking encryption availability, reading
            // a Gateway or issuing per-Task authorization database queries.
            for (JsonNode item : requestedTasks) {
                if (item.isTextual() && item.asText().length() > SubscriptionFilter.MAX_TASK_ID_CHARS) {
                    throw new McpServiceException(
                            -32602, "taskIds entry exceeds " + SubscriptionFilter.MAX_TASK_ID_CHARS + " characters");
                }
            }
            if (!requestedTasks.isEmpty()) {
                if (!tasks.available()) {
                    throw new McpServiceException(
                            -32602, "taskIds subscriptions are unavailable until CLEVER_ENCRYPTION_KEY is configured");
                }
                TaskCapability.require(params);
                for (JsonNode item : requestedTasks) {
                    if (!item.isTextual() || item.asText().isBlank()) {
                        throw new McpServiceException(-32602, "taskIds must contain non-empty strings");
                    }
                    String id = item.asText();
                    ObjectNode taskParams = taskParams(id, params.path("_meta"));
                    TaskBinding binding =
                            taskProxy.requireAuthorized(taskParams, request, server == null ? null : server.id());
                    if (directGatewayId != null
                            && (!directGatewayId.equals(binding.gatewayId())
                                    || binding.sourceEntityId() != null
                                    || binding.sourceEntityVersion() == null
                                    || !TaskBinding.PROVIDER_MCP_GATEWAY.equals(binding.providerType()))) {
                        // A previous catalog-mode Task with the same Gateway id
                        // cannot be misinterpreted as a direct Task.
                        throw new McpServiceException(-32602, "Task not found");
                    }
                    taskIds.add(id);
                }
            }
        }
        return new SubscriptionFilter(tools, prompts, resources, resourceSubscriptions, taskIds);
    }

    private void pollTasks(
            Set<String> taskIds, JsonNode requestMeta, GatewayRequest request, String serverId, String leaseOwner)
            throws Exception {
        long defaultPollDelayMillis = toMillisCeilSaturated(config.subscriptionPollInterval());
        long requestLeaseMillis = saturatingAdd(toMillisCeilSaturated(config.upstreamRequestTimeout()), 5_000L);
        long leaseDurationMillis = Math.max(toMillisCeilSaturated(config.taskPollLease()), requestLeaseMillis);
        for (String taskId : List.copyOf(taskIds)) {
            ObjectNode params = taskParams(taskId, requestMeta);
            try {
                // Reauthorization reads the current Task binding even when another replica currently owns the poll
                // lease, so a separate pre-lease tasks.get would only duplicate the JDBC lookup.
                taskProxy.requireAuthorized(params, request, serverId);
            } catch (McpServiceException invalidTask) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/subscriptions/SubscriptionService.java:392", invalidTask);
                if (invalidTask.code() == -32602) {
                    taskIds.remove(taskId);
                    continue;
                }
                throw invalidTask;
            }

            // Lease time is sampled after per-task lookup/reauthorization. Reusing a loop-level wall-clock snapshot
            // can shorten a later task's lease by time spent polling earlier tasks and can even make it expire before
            // the upstream request finishes.
            long leaseStartedAt = System.currentTimeMillis();
            if (!tasks.acquirePollLease(
                    taskId, leaseOwner, saturatingAdd(leaseStartedAt, leaseDurationMillis), leaseStartedAt)) {
                continue;
            }
            // Re-read after acquiring the lease. An explicit tasks/get may have refreshed runtime hints between the
            // pre-authorization read above and this lease claim; once the lease is owned, fenced runtime updates make
            // this snapshot stable for retry cadence and prior fingerprint comparisons.
            TaskBinding leased = tasks.get(taskId).orElseThrow(() -> new McpServiceException(-32602, "Task not found"));

            long pollStarted = metrics.startTimer();
            try {
                TaskProxyService.TaskObservation observation =
                        taskProxy.getObservation(params, request, serverId, leaseOwner);
                JsonNode current = observation.task();
                long observedAt = System.currentTimeMillis();
                String fingerprint = TaskStatusFingerprint.of(current);
                TaskBinding latest =
                        tasks.get(taskId).orElseThrow(() -> new McpServiceException(-32602, "Task not found"));
                if (observation.runtimeStateAccepted()
                        && !Objects.equals(fingerprint, leased.statusFingerprint())
                        && !Objects.equals(fingerprint, latest.statusFingerprint())) {
                    NotificationEventDraft event = new NotificationEventDraft(
                            NotificationEventType.TASK_UPDATED,
                            latest.requiredPermission(),
                            latest.visibility(),
                            latest.teamId(),
                            latest.ownerId(),
                            latest.creatorSubject(),
                            latest.gatewayId(),
                            latest.id(),
                            null,
                            latest.serverId() == null ? Set.of() : Set.of(latest.serverId()),
                            current,
                            observedAt);
                    // JDBC installations use a single lease/version-fenced transaction
                    // for the Task fingerprint and its durable encrypted outbox row.
                    // The existing dispatcher later publishes ordered journal events.
                    // Non-JDBC stores retain the original publish-first behavior.
                    long fingerprintAt = System.currentTimeMillis();
                    java.util.Optional<Boolean> atomic = journal.commitTaskStateWithOutbox(
                            tasks,
                            taskId,
                            leaseOwner,
                            observation.upstreamUpdatedAt(),
                            fingerprint,
                            fingerprintAt,
                            event);
                    if (atomic.isPresent()) {
                        if (!atomic.orElseThrow()) {
                            // A newer upstream observation or another replica's
                            // poll lease already won. Never publish its stale row.
                            metrics.observeTask("poll", "success", pollStarted);
                            continue;
                        }
                    } else {
                        journal.publish(event);
                        // For non-transactional journals, publish before updating
                        // the fingerprint: a crash may duplicate but must not lose
                        // a notification. Never fall back after an atomic failure.
                        fingerprintAt = System.currentTimeMillis();
                        if (!tasks.updateStatusFingerprint(
                                taskId, leaseOwner, observation.upstreamUpdatedAt(), fingerprint, fingerprintAt)) {
                            metrics.observeTask("poll", "success", pollStarted);
                            continue;
                        }
                    }
                }
                Long pollIntervalMs = latest.pollIntervalMs();
                long delay = pollIntervalMs == null ? defaultPollDelayMillis : pollIntervalMs;
                boolean terminal = terminalForScheduling(observation, latest.statusFingerprint());
                long scheduleAt = System.currentTimeMillis();
                Long nextPollAt = terminal ? null : saturatingAdd(scheduleAt, delay);
                tasks.completePoll(taskId, leaseOwner, nextPollAt, scheduleAt);
                metrics.observeTask("poll", "success", pollStarted);
            } catch (Exception | Error pollFailure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/subscriptions/SubscriptionService.java:480", pollFailure);
                metrics.observeTask("poll", taskPollOutcome(pollFailure), pollStarted);
                long failedAt = System.currentTimeMillis();
                long retryDelay = leased.pollIntervalMs() == null
                        ? defaultPollDelayMillis
                        : Math.max(leased.pollIntervalMs(), defaultPollDelayMillis);
                try {
                    if (taskSubscriptionCapabilityMismatch(pollFailure)) {
                        // The upstream Task is healthy; only this subscription lacks a capability required by its
                        // current input request. Release the shared lease immediately so another subscriber/replica
                        // with the required capability can observe and service the Task without inheriting backoff.
                        tasks.completePoll(taskId, leaseOwner, failedAt, failedAt);
                    } else {
                        tasks.failPoll(taskId, leaseOwner, saturatingAdd(failedAt, retryDelay), failedAt);
                    }
                } catch (Exception releaseFailure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/subscriptions/SubscriptionService.java:497",
                            releaseFailure);
                    pollFailure.addSuppressed(releaseFailure);
                }

                if (pollFailure instanceof McpServiceException service) {
                    if (retiresTaskSubscription(service)) {
                        // Authorization/not-found and per-request capability mismatches cannot recover within this
                        // subscription: its identity and declared capabilities are fixed for the stream lifetime.
                        // Retire only this Task so unrelated catalog/task notifications continue flowing.
                        taskIds.remove(taskId);
                        continue;
                    }
                    if (service.code() == -32001 || service.code() == -32603) {
                        // This task already has a durable retry backoff. Do not let one upstream/malformed task
                        // terminate unrelated task and catalog notifications on the same subscriptions/listen stream.
                        continue;
                    }
                }
                throw pollFailure;
            }
        }
    }

    static boolean terminalForScheduling(TaskProxyService.TaskObservation observation, String persistedFingerprint) {
        return observation.runtimeStateAccepted()
                ? TaskStatusFingerprint.terminal(
                        observation.task().path("status").asText())
                : TaskStatusFingerprint.terminalFingerprint(persistedFingerprint);
    }

    static boolean retireTaskAfterInvalidNotification(NotificationEvent event, Throwable failure) {
        return event != null
                && event.type() == NotificationEventType.TASK_UPDATED
                && event.entityId() != null
                && !event.entityId().isBlank()
                && taskSubscriptionCapabilityMismatch(failure);
    }

    static String taskPollOutcome(Throwable failure) {
        if (retiresTaskSubscription(failure)) return "client_error";
        if (failure instanceof McpServiceException service && (service.code() == -32001 || service.code() == -32603)) {
            return "upstream_error";
        }
        return "internal_error";
    }

    static boolean retiresTaskSubscription(Throwable failure) {
        if (!(failure instanceof McpServiceException service)) return false;
        return service.code() == -32602 || taskSubscriptionCapabilityMismatch(service);
    }

    static boolean taskSubscriptionCapabilityMismatch(Throwable failure) {
        return failure instanceof McpServiceException service
                && service.code() == McpResultSemantics.MISSING_REQUIRED_CLIENT_CAPABILITY;
    }

    private GatewayRequest reauthenticate(GatewayRequest request, Principal expected) throws IOException {
        Principal current;
        try {
            current = auth.authenticate(request);
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/SubscriptionService.java:560", e);
            throw new IOException("subscription authentication expired", e);
        }
        if (authRequired && !current.authenticated()) throw new IOException("subscription authentication expired");
        if (!sameSubscriptionIdentity(expected, current)) {
            throw new IOException("subscription identity changed");
        }
        return request.withPrincipal(current);
    }

    private ServerRecord requireServerScope(Principal principal, String serverId) throws Exception {
        if (serverId == null) return null;
        ServerRecord server =
                servers.get(serverId).orElseThrow(() -> new IOException("Virtual Server no longer exists"));
        if (!server.enabled()
                || !workloadAllowsServer(principal, server.id())
                || !PermissionPolicy.can(
                        principal, "servers.use", server.visibility(), server.teamId(), server.ownerId())) {
            throw new IOException("Virtual Server authorization no longer valid");
        }
        return server;
    }

    static boolean sameSubscriptionIdentity(Principal expected, Principal current) {
        if (expected == null || current == null) return expected == current;
        return Objects.equals(expected.subject(), current.subject())
                && expected.credentialType() == current.credentialType()
                && Objects.equals(workloadId(expected), workloadId(current));
    }

    static boolean workloadAllowsServer(Principal principal, String serverId) {
        return principal == null
                || principal.workloadIdentity() == null
                || principal.workloadIdentity().allowsServer(serverId);
    }

    private static String workloadId(Principal principal) {
        return principal == null || principal.workloadIdentity() == null
                ? null
                : principal.workloadIdentity().id();
    }

    static boolean terminalTaskEvent(NotificationEvent event) {
        if (event.type() != NotificationEventType.TASK_UPDATED || event.payload() == null) return false;
        return TaskStatusFingerprint.terminal(event.payload().path("status").asText());
    }

    /**
     * Re-authorize every durable Task notification at the final delivery boundary.
     * The authoritative Task row and current Gateway/Tool/Server scope, not a
     * potentially stale journal ACL snapshot, determine whether the event is visible.
     * An ownerless/deleted Task or mismatched journal routing metadata is never emitted.
     */
    static boolean stillAuthorizedTaskEvent(
            NotificationEvent event,
            JsonNode requestMeta,
            GatewayRequest request,
            String serverId,
            TaskProxyService taskProxy)
            throws Exception {
        if (event.type() != NotificationEventType.TASK_UPDATED) return true;
        if (event.entityId() == null || event.entityId().isBlank()) return false;
        TaskBinding binding;
        try {
            binding = taskProxy.requireAuthorized(taskParams(event.entityId(), requestMeta), request, serverId);
        } catch (McpServiceException denied) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/SubscriptionService.java:627", denied);
            if (denied.code() == -32602) return false;
            throw denied;
        }
        // Refuse replay of an event from an unrelated or obsolete routing identity,
        // even if its UUID happens to match a currently authorized Task.
        return Objects.equals(event.gatewayId(), binding.gatewayId())
                && Objects.equals(event.subjectId(), binding.creatorSubject())
                && Objects.equals(event.requiredPermission(), binding.requiredPermission())
                && event.visibility() == binding.visibility()
                && Objects.equals(event.teamId(), binding.teamId())
                && Objects.equals(event.ownerId(), binding.ownerId())
                && event.serverIds().equals(binding.serverId() == null ? Set.of() : Set.of(binding.serverId()));
    }

    private boolean staleTaskEvent(NotificationEvent event) throws Exception {
        if (event.type() != NotificationEventType.TASK_UPDATED || event.entityId() == null) return false;
        JsonNode payload = event.payload();
        if (payload == null || !payload.isObject()) return false;
        java.time.Instant upstreamUpdatedAt =
                TaskProxyService.parseTaskInstant(payload.path("lastUpdatedAt").asText());
        boolean stale = tasks.runtimeObservationIsStale(event.entityId(), upstreamUpdatedAt);
        if (stale) metrics.subscriptionStaleTaskEventSuppressed();
        return stale;
    }

    static boolean matches(NotificationEvent event, SubscriptionFilter filter, Principal principal, String serverId) {
        return matches(event, filter, principal, serverId, filter.taskIds());
    }

    static boolean matches(
            NotificationEvent event,
            SubscriptionFilter filter,
            Principal principal,
            String serverId,
            Set<String> activeTaskIds) {
        if (event.subjectId() != null && !Objects.equals(event.subjectId(), principal.subject())) return false;
        if (!PermissionPolicy.can(
                principal, event.requiredPermission(), event.visibility(), event.teamId(), event.ownerId())) {
            return false;
        }
        if (serverId != null) {
            if (!event.serverIds().contains(serverId)) return false;
        } else if (event.gatewayId() == null
                && event.entityId() == null
                && !event.serverIds().isEmpty()
                && isListChange(event.type())) {
            // Only association/scope-only events are Virtual-Server-local. An entity change may affect both
            // the global catalog and every associated Virtual Server, so it must remain visible globally too.
            return false;
        }
        return switch (event.type()) {
            case TOOLS_LIST_CHANGED -> filter.toolsListChanged();
            case PROMPTS_LIST_CHANGED -> filter.promptsListChanged();
            case RESOURCES_LIST_CHANGED -> filter.resourcesListChanged();
            case RESOURCE_UPDATED -> filter.resourceSubscriptions().contains(event.entityKey());
            case TASK_UPDATED -> activeTaskIds.contains(event.entityId());
        };
    }

    private static ObjectNode acknowledgement(JsonNode requestId, SubscriptionFilter filter) {
        ObjectNode message = JSON.createObjectNode();
        message.put("jsonrpc", "2.0");
        message.put("method", "notifications/subscriptions/acknowledged");
        ObjectNode params = message.putObject("params");
        ObjectNode notifications = params.putObject("notifications");
        if (filter.toolsListChanged()) notifications.put("toolsListChanged", true);
        if (filter.promptsListChanged()) notifications.put("promptsListChanged", true);
        if (filter.resourcesListChanged()) notifications.put("resourcesListChanged", true);
        if (!filter.resourceSubscriptions().isEmpty()) {
            ArrayNode values = notifications.putArray("resourceSubscriptions");
            filter.resourceSubscriptions().forEach(values::add);
        }
        if (!filter.taskIds().isEmpty()) {
            ArrayNode values = notifications.putArray("taskIds");
            filter.taskIds().forEach(values::add);
        }
        params.putObject("_meta").set(SUBSCRIPTION_ID_META_KEY, requestId.deepCopy());
        return message;
    }

    static ObjectNode notification(NotificationEvent event, JsonNode requestId, JsonNode requestMeta)
            throws McpServiceException {
        ObjectNode message = JSON.createObjectNode();
        message.put("jsonrpc", "2.0");
        message.put("method", event.type().method());
        ObjectNode params;
        if (event.type() == NotificationEventType.TASK_UPDATED) {
            JsonNode payload = event.payload();
            if (!(payload instanceof ObjectNode object)) {
                throw new McpServiceException(-32603, "Durable Task notification payload must be an object");
            }
            McpResultSemantics.validateResultMeta(payload);
            McpResultSemantics.validateTaskState(payload, false);
            if (event.entityId() == null
                    || !event.entityId().equals(payload.path("taskId").asText())) {
                throw new McpServiceException(-32603, "Durable Task notification identity mismatch");
            }
            ObjectNode subscriberParams = JSON.createObjectNode();
            subscriberParams.set(
                    "_meta",
                    requestMeta != null && requestMeta.isObject() ? requestMeta.deepCopy() : JSON.createObjectNode());
            McpResultSemantics.requireResultCapabilities("tasks/get", subscriberParams, payload);

            params = object.deepCopy();
            params.remove("resultType");
            JsonNode existingMeta = params.get("_meta");
            ObjectNode meta = existingMeta instanceof ObjectNode metaObject ? metaObject : params.putObject("_meta");
            meta.remove("io.modelcontextprotocol/serverInfo");
            meta.set(SUBSCRIPTION_ID_META_KEY, requestId.deepCopy());
        } else {
            params = message.putObject("params");
            if (event.type() == NotificationEventType.RESOURCE_UPDATED && event.entityKey() != null) {
                params.put("uri", event.entityKey());
            }
            params.putObject("_meta").set(SUBSCRIPTION_ID_META_KEY, requestId.deepCopy());
            return message;
        }
        message.set("params", params);
        return message;
    }

    private static ObjectNode gracefulResult(JsonNode requestId) {
        ObjectNode response = JSON.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", requestId.deepCopy());
        ObjectNode result = response.putObject("result");
        result.put("resultType", "complete");
        ObjectNode meta = result.putObject("_meta");
        meta.set(SUBSCRIPTION_ID_META_KEY, requestId.deepCopy());
        ObjectNode serverInfo = meta.putObject("io.modelcontextprotocol/serverInfo");
        serverInfo.put("name", "clever");
        serverInfo.put("version", CleverVersion.VERSION);
        return response;
    }

    private static ObjectNode taskParams(String taskId, JsonNode meta) {
        ObjectNode params = JSON.createObjectNode();
        params.put("taskId", taskId);
        if (meta != null && meta.isObject()) params.set("_meta", meta.deepCopy());
        return params;
    }

    private static boolean requestedBoolean(JsonNode notifications, String field) throws McpServiceException {
        JsonNode value = notifications.get(field);
        if (value == null || value.isNull()) return false;
        if (!value.isBoolean()) throw new McpServiceException(-32602, field + " must be boolean");
        return value.asBoolean();
    }

    private static List<String> validateStringArray(JsonNode value, String field) throws McpServiceException {
        if (value == null || value.isNull()) return List.of();
        if (!value.isArray()) throw new McpServiceException(-32602, field + " must be an array of strings");
        List<String> result = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw new McpServiceException(-32602, field + " must contain non-empty strings");
            }
            result.add(item.asText());
        }
        return List.copyOf(result);
    }

    static boolean supportsTools(ServerRecord server) {
        return server == null
                || !server.toolIds().isEmpty()
                || !server.a2aAgentIds().isEmpty()
                || !server.grpcServiceIds().isEmpty();
    }

    private static boolean supportsResources(ServerRecord server) {
        return server == null || !server.resourceIds().isEmpty();
    }

    private static boolean supportsPrompts(ServerRecord server) {
        return server == null || !server.promptIds().isEmpty();
    }

    private static boolean isListChange(NotificationEventType type) {
        return type == NotificationEventType.TOOLS_LIST_CHANGED
                || type == NotificationEventType.PROMPTS_LIST_CHANGED
                || type == NotificationEventType.RESOURCES_LIST_CHANGED;
    }

    private static byte[] sse(JsonNode message) {
        return ("data: " + message.toString() + "\n\n").getBytes(StandardCharsets.UTF_8);
    }

    static boolean elapsedAtLeast(long startedNanos, long nowNanos, Duration duration) {
        long elapsedNanos = nowNanos - startedNanos;
        if (elapsedNanos < 0L) return false;
        return elapsedNanos >= toNanosSaturated(duration);
    }

    static long boundedPollSleepNanos(
            long lifetimeStartedNanos, long nowNanos, Duration maxLifetime, Duration pollInterval) {
        long lifetimeNanos = toNanosSaturated(maxLifetime);
        long elapsedNanos = nowNanos - lifetimeStartedNanos;
        if (elapsedNanos < 0L) {
            return Math.min(lifetimeNanos, toNanosSaturated(pollInterval));
        }
        if (elapsedNanos >= lifetimeNanos) return 0L;
        return Math.min(lifetimeNanos - elapsedNanos, toNanosSaturated(pollInterval));
    }

    static long toMillisCeilSaturated(Duration duration) {
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration must be non-negative");
        }
        long seconds = duration.getSeconds();
        int nanos = duration.getNano();
        long maxSeconds = Long.MAX_VALUE / 1_000L;
        if (seconds > maxSeconds) return Long.MAX_VALUE;
        long base = seconds * 1_000L;
        long fractionalMillis = nanos / 1_000_000L;
        if (nanos % 1_000_000 != 0) fractionalMillis++;
        return fractionalMillis > Long.MAX_VALUE - base ? Long.MAX_VALUE : base + fractionalMillis;
    }

    private static long toNanosSaturated(Duration duration) {
        long seconds = duration.getSeconds();
        int nanos = duration.getNano();
        long maxSeconds = Long.MAX_VALUE / 1_000_000_000L;
        if (seconds > maxSeconds) return Long.MAX_VALUE;
        long base = seconds * 1_000_000_000L;
        return nanos > Long.MAX_VALUE - base ? Long.MAX_VALUE : base + nanos;
    }

    private static long saturatingAdd(long left, long right) {
        if (right > 0 && left > Long.MAX_VALUE - right) return Long.MAX_VALUE;
        return left + right;
    }

    @Override
    public void close() {
        closing.set(true);
    }

    public int activeSubscriptions() {
        return active.get();
    }
}
