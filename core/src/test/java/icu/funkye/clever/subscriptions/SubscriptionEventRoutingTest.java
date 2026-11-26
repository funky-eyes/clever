package icu.funkye.clever.subscriptions;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskProxyService;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SubscriptionEventRoutingTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Principal PRINCIPAL = Principal.bootstrap();
    private static final SubscriptionFilter TOOLS = new SubscriptionFilter(true, false, false, List.of(), Set.of());

    @Test
    void subscriptionDurationFenceUsesMonotonicElapsedTime() {
        long startedNanos = 1_000_000L;
        Duration lifetime = Duration.ofNanos(500L);

        assertThat(SubscriptionService.elapsedAtLeast(startedNanos, startedNanos + 499L, lifetime))
                .isFalse();
        assertThat(SubscriptionService.elapsedAtLeast(startedNanos, startedNanos + 500L, lifetime))
                .isTrue();
        assertThat(SubscriptionService.elapsedAtLeast(
                        startedNanos, startedNanos + 1_000L, Duration.ofSeconds(Long.MAX_VALUE)))
                .isFalse();

        assertThat(SubscriptionService.boundedPollSleepNanos(
                        startedNanos, startedNanos + 200L, lifetime, Duration.ofHours(1)))
                .isEqualTo(300L);
        assertThat(SubscriptionService.boundedPollSleepNanos(
                        startedNanos, startedNanos + 200L, lifetime, Duration.ofNanos(75L)))
                .isEqualTo(75L);
        assertThat(SubscriptionService.boundedPollSleepNanos(
                        startedNanos, startedNanos + 500L, lifetime, Duration.ofNanos(75L)))
                .isZero();
    }

    @Test
    void persistedTaskTimingRoundsFractionalMillisecondsUpAndSaturates() {
        assertThat(SubscriptionService.toMillisCeilSaturated(Duration.ZERO)).isZero();
        assertThat(SubscriptionService.toMillisCeilSaturated(Duration.ofNanos(1L)))
                .isEqualTo(1L);
        assertThat(SubscriptionService.toMillisCeilSaturated(Duration.ofNanos(999_999L)))
                .isEqualTo(1L);
        assertThat(SubscriptionService.toMillisCeilSaturated(Duration.ofNanos(1_000_001L)))
                .isEqualTo(2L);
        assertThat(SubscriptionService.toMillisCeilSaturated(Duration.ofSeconds(Long.MAX_VALUE)))
                .isEqualTo(Long.MAX_VALUE);
        assertThatThrownBy(() -> SubscriptionService.toMillisCeilSaturated(Duration.ofNanos(-1L)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deliveredTerminalTaskEventRetiresFurtherPolling() {
        assertThat(SubscriptionService.terminalTaskEvent(taskEvent(baseTask("completed"))))
                .isTrue();
        assertThat(SubscriptionService.terminalTaskEvent(taskEvent(baseTask("failed"))))
                .isTrue();
        assertThat(SubscriptionService.terminalTaskEvent(taskEvent(baseTask("cancelled"))))
                .isTrue();
        assertThat(SubscriptionService.terminalTaskEvent(taskEvent(baseTask("working"))))
                .isFalse();

        NotificationEvent listChange = new NotificationEvent(
                13L,
                NotificationEventType.TOOLS_LIST_CHANGED,
                "tools.read",
                Visibility.PUBLIC,
                null,
                null,
                null,
                "gateway-1",
                "tool-1",
                null,
                Set.of(),
                null,
                13L);
        assertThat(SubscriptionService.terminalTaskEvent(listChange)).isFalse();
    }

    @Test
    void staleTaskObservationCannotOverridePersistedTerminalStateForScheduling() {
        ObjectNode staleCompleted = JSON.createObjectNode().put("status", "completed");
        TaskProxyService.TaskObservation rejectedCompleted =
                new TaskProxyService.TaskObservation(staleCompleted, false, Instant.EPOCH);
        assertThat(SubscriptionService.terminalForScheduling(rejectedCompleted, "A:newer"))
                .isFalse();

        ObjectNode staleWorking = JSON.createObjectNode().put("status", "working");
        TaskProxyService.TaskObservation rejectedWorking =
                new TaskProxyService.TaskObservation(staleWorking, false, Instant.EPOCH);
        assertThat(SubscriptionService.terminalForScheduling(rejectedWorking, "T:newer"))
                .isTrue();

        TaskProxyService.TaskObservation acceptedCompleted =
                new TaskProxyService.TaskObservation(staleCompleted, true, Instant.EPOCH.plusNanos(1L));
        assertThat(SubscriptionService.terminalForScheduling(acceptedCompleted, "A:older"))
                .isTrue();
    }

    @Test
    void workloadServerRevocationIsRecheckedWithoutChangingWorkloadIdentity() {
        Principal initiallyAllowed = workloadPrincipal("alice", "workload-a", Set.of("server-1"));
        Principal sameWorkloadRevoked = workloadPrincipal("alice", "workload-a", Set.of());

        assertThat(SubscriptionService.sameSubscriptionIdentity(initiallyAllowed, sameWorkloadRevoked))
                .isTrue();
        assertThat(SubscriptionService.workloadAllowsServer(initiallyAllowed, "server-1"))
                .isTrue();
        assertThat(SubscriptionService.workloadAllowsServer(sameWorkloadRevoked, "server-1"))
                .isFalse();
    }

    @Test
    void subscriptionIdentityCannotSwitchWorkloadsUnderSameHumanSubject() {
        Principal workloadA = workloadPrincipal("alice", "workload-a", Set.of("server-1"));
        Principal workloadB = workloadPrincipal("alice", "workload-b", Set.of("server-1"));

        assertThat(SubscriptionService.sameSubscriptionIdentity(workloadA, workloadB))
                .isFalse();
        assertThat(SubscriptionService.sameSubscriptionIdentity(PRINCIPAL, PRINCIPAL))
                .isTrue();
        assertThat(SubscriptionService.workloadAllowsServer(PRINCIPAL, "server-1"))
                .isTrue();
    }

    @Test
    void entityChangesReachGlobalAndAssociatedServerViews() {
        NotificationEvent change = new NotificationEvent(
                1L,
                NotificationEventType.TOOLS_LIST_CHANGED,
                "tools.read",
                Visibility.PUBLIC,
                null,
                null,
                null,
                null,
                "grpc-1",
                "grpc-service",
                Set.of("server-1"),
                null,
                1L);

        assertThat(SubscriptionService.matches(change, TOOLS, PRINCIPAL, null)).isTrue();
        assertThat(SubscriptionService.matches(change, TOOLS, PRINCIPAL, "server-1"))
                .isTrue();
        assertThat(SubscriptionService.matches(change, TOOLS, PRINCIPAL, "server-2"))
                .isFalse();
    }

    @Test
    void toolSubscriptionCapabilityIncludesA2AAndGrpcProjectedTools() {
        ServerRecord grpcOnly = server("grpc-only", Set.of(), Set.of(), Set.of("grpc-1"));
        ServerRecord a2aOnly = server("a2a-only", Set.of(), Set.of("agent-1"), Set.of());
        ServerRecord nativeOnly = server("native-only", Set.of("tool-1"), Set.of(), Set.of());
        ServerRecord empty = server("empty", Set.of(), Set.of(), Set.of());

        assertThat(SubscriptionService.supportsTools(grpcOnly)).isTrue();
        assertThat(SubscriptionService.supportsTools(a2aOnly)).isTrue();
        assertThat(SubscriptionService.supportsTools(nativeOnly)).isTrue();
        assertThat(SubscriptionService.supportsTools(empty)).isFalse();
        assertThat(SubscriptionService.supportsTools(null)).isTrue();
    }

    @Test
    void inactiveTaskIdsStopReceivingJournalEventsWithoutAffectingOtherSubscriptions() {
        SubscriptionFilter mixed = new SubscriptionFilter(true, false, false, List.of(), Set.of("task-1", "task-2"));
        NotificationEvent taskUpdate = new NotificationEvent(
                3L,
                NotificationEventType.TASK_UPDATED,
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                null,
                "gateway-1",
                "task-1",
                null,
                Set.of(),
                null,
                3L);
        NotificationEvent toolChange = new NotificationEvent(
                4L,
                NotificationEventType.TOOLS_LIST_CHANGED,
                "tools.read",
                Visibility.PUBLIC,
                null,
                null,
                null,
                "gateway-1",
                "tool-1",
                null,
                Set.of(),
                null,
                4L);

        assertThat(SubscriptionService.matches(taskUpdate, mixed, PRINCIPAL, null, Set.of("task-2")))
                .isFalse();
        assertThat(SubscriptionService.matches(taskUpdate, mixed, PRINCIPAL, null, Set.of("task-1", "task-2")))
                .isTrue();
        assertThat(SubscriptionService.matches(toolChange, mixed, PRINCIPAL, null, Set.of("task-2")))
                .isTrue();
    }

    @Test
    void completedTaskNotificationPreservesDetailedTaskAndReplacesEnvelopeMetadata() throws Exception {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("resultType", "complete");
        payload.put("taskId", "clever-task-1");
        payload.put("status", "completed");
        payload.put("createdAt", "2026-09-21T00:00:00Z");
        payload.put("lastUpdatedAt", "2026-09-21T00:00:01Z");
        payload.put("ttlMs", 60_000L);
        payload.put("pollIntervalMs", 1_000L);
        ObjectNode result = payload.putObject("result");
        result.putArray("content").addObject().put("type", "text").put("text", "done");
        result.putObject("structuredContent").put("answer", 42);
        ObjectNode meta = payload.putObject("_meta");
        meta.put("vendor", "keep");
        meta.putObject("io.modelcontextprotocol/serverInfo")
                .put("name", "upstream")
                .put("version", "1.0");

        ObjectNode message = SubscriptionService.notification(
                taskEvent(payload), JSON.getNodeFactory().textNode("sub-1"), taskRequestMeta(false));
        JsonNode params = message.path("params");

        assertThat(message.path("method").asText()).isEqualTo("notifications/tasks");
        assertThat(params.has("resultType")).isFalse();
        assertThat(params.path("taskId").asText()).isEqualTo("clever-task-1");
        assertThat(params.path("status").asText()).isEqualTo("completed");
        assertThat(params.path("ttlMs").asLong()).isEqualTo(60_000L);
        assertThat(params.path("pollIntervalMs").asLong()).isEqualTo(1_000L);
        assertThat(params.path("result")
                        .path("structuredContent")
                        .path("answer")
                        .asInt())
                .isEqualTo(42);
        assertThat(params.path("_meta").path("vendor").asText()).isEqualTo("keep");
        assertThat(params.path("_meta").has("io.modelcontextprotocol/serverInfo"))
                .isFalse();
        assertThat(params.path("_meta")
                        .path(SubscriptionService.SUBSCRIPTION_ID_META_KEY)
                        .asText())
                .isEqualTo("sub-1");

        // Notification rendering must not mutate the journal snapshot shared with other subscribers.
        assertThat(payload.path("resultType").asText()).isEqualTo("complete");
        assertThat(payload.path("_meta").has("io.modelcontextprotocol/serverInfo"))
                .isTrue();
    }

    @Test
    void failedAndInputRequiredTaskNotificationsKeepStatusSpecificPayloads() throws Exception {
        ObjectNode failed = baseTask("failed");
        failed.putObject("error").put("code", -32603).put("message", "boom");
        JsonNode failedParams = SubscriptionService.notification(
                        taskEvent(failed), JSON.getNodeFactory().textNode("sub-failed"), taskRequestMeta(false))
                .path("params");
        assertThat(failedParams.path("error").path("code").asInt()).isEqualTo(-32603);
        assertThat(failedParams.path("error").path("message").asText()).isEqualTo("boom");

        ObjectNode inputRequired = baseTask("input_required");
        inputRequired.put("pollIntervalMs", 750L);
        ObjectNode elicitationParams = inputRequired
                .putObject("inputRequests")
                .putObject("confirm")
                .put("method", "elicitation/create")
                .putObject("params");
        elicitationParams.put("message", "Continue?");
        elicitationParams.putObject("requestedSchema").put("type", "object").putObject("properties");
        JsonNode inputParams = SubscriptionService.notification(
                        taskEvent(inputRequired), JSON.getNodeFactory().textNode("sub-input"), taskRequestMeta(true))
                .path("params");
        assertThat(inputParams
                        .path("inputRequests")
                        .path("confirm")
                        .path("method")
                        .asText())
                .isEqualTo("elicitation/create");
        assertThat(inputParams.path("pollIntervalMs").asLong()).isEqualTo(750L);
        assertThat(inputParams
                        .path("_meta")
                        .path(SubscriptionService.SUBSCRIPTION_ID_META_KEY)
                        .asText())
                .isEqualTo("sub-input");
    }

    @Test
    void taskNotificationRejectsDurableIdentityMismatch() {
        ObjectNode payload = baseTask("working");
        NotificationEvent mismatched = new NotificationEvent(
                11L,
                NotificationEventType.TASK_UPDATED,
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                null,
                "gateway-1",
                "different-task-id",
                null,
                Set.of(),
                payload,
                11L);

        assertThatThrownBy(() -> SubscriptionService.notification(
                        mismatched, JSON.getNodeFactory().textNode("sub-mismatch"), taskRequestMeta(false)))
                .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class)
                .hasMessageContaining("identity mismatch");
    }

    @Test
    void taskNotificationRechecksInputRequestCapabilitiesPerSubscriber() throws Exception {
        ObjectNode inputRequired = baseTask("input_required");
        ObjectNode elicitationParams = inputRequired
                .putObject("inputRequests")
                .putObject("confirm")
                .put("method", "elicitation/create")
                .putObject("params");
        elicitationParams.put("message", "Continue?");
        elicitationParams.putObject("requestedSchema").put("type", "object").putObject("properties");

        NotificationEvent event = taskEvent(inputRequired);
        assertThatThrownBy(() -> SubscriptionService.notification(
                        event, JSON.getNodeFactory().textNode("sub-tasks-only"), taskRequestMeta(false)))
                .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class)
                .satisfies(error -> assertThat(((icu.funkye.clever.mcp.McpServiceException) error).code())
                        .isEqualTo(-32021));

        JsonNode allowed = SubscriptionService.notification(
                event, JSON.getNodeFactory().textNode("sub-elicitation"), taskRequestMeta(true));
        assertThat(allowed.path("params")
                        .path("inputRequests")
                        .path("confirm")
                        .path("method")
                        .asText())
                .isEqualTo("elicitation/create");
    }

    @Test
    void durableTaskCapabilityMismatchRetiresOnlyThatTaskWhileMalformedRowsDoNot() {
        ObjectNode payload = baseTask("working");
        NotificationEvent taskEvent = taskEvent(payload);
        icu.funkye.clever.mcp.McpServiceException capabilityMismatch =
                new icu.funkye.clever.mcp.McpServiceException(-32021, "missing capability");

        assertThat(SubscriptionService.retireTaskAfterInvalidNotification(taskEvent, capabilityMismatch))
                .isTrue();
        assertThat(SubscriptionService.retireTaskAfterInvalidNotification(
                        taskEvent, new icu.funkye.clever.mcp.McpServiceException(-32603, "malformed row")))
                .isFalse();

        NotificationEvent listChange = new NotificationEvent(
                12L,
                NotificationEventType.TOOLS_LIST_CHANGED,
                "tools.read",
                Visibility.PUBLIC,
                null,
                null,
                null,
                "gateway-1",
                "tool-1",
                null,
                Set.of(),
                null,
                12L);
        assertThat(SubscriptionService.retireTaskAfterInvalidNotification(listChange, capabilityMismatch))
                .isFalse();
    }

    @Test
    void taskPollOutcomeSeparatesUpstreamAndLocalFailures() {
        assertThat(SubscriptionService.taskPollOutcome(
                        new icu.funkye.clever.mcp.McpServiceException(-32021, "missing capability")))
                .isEqualTo("client_error");
        assertThat(SubscriptionService.taskPollOutcome(
                        new icu.funkye.clever.mcp.McpServiceException(-32602, "Task not found")))
                .isEqualTo("client_error");
        assertThat(SubscriptionService.taskPollOutcome(
                        new icu.funkye.clever.mcp.McpServiceException(-32001, "upstream unavailable")))
                .isEqualTo("upstream_error");
        assertThat(SubscriptionService.taskPollOutcome(
                        new icu.funkye.clever.mcp.McpServiceException(-32603, "malformed upstream task")))
                .isEqualTo("upstream_error");
        assertThat(SubscriptionService.taskPollOutcome(new IllegalStateException("journal failed")))
                .isEqualTo("internal_error");
    }

    @Test
    void taskPollCapabilityMismatchRetiresOnlyThatTaskSubscription() {
        assertThat(SubscriptionService.retiresTaskSubscription(
                        new icu.funkye.clever.mcp.McpServiceException(-32602, "Task not found")))
                .isTrue();
        icu.funkye.clever.mcp.McpServiceException capabilityMismatch =
                new icu.funkye.clever.mcp.McpServiceException(-32021, "missing capability");
        assertThat(SubscriptionService.retiresTaskSubscription(capabilityMismatch))
                .isTrue();
        assertThat(SubscriptionService.taskSubscriptionCapabilityMismatch(capabilityMismatch))
                .isTrue();
        assertThat(SubscriptionService.taskSubscriptionCapabilityMismatch(
                        new icu.funkye.clever.mcp.McpServiceException(-32602, "Task not found")))
                .isFalse();
        assertThat(SubscriptionService.retiresTaskSubscription(
                        new icu.funkye.clever.mcp.McpServiceException(-32603, "malformed upstream task")))
                .isFalse();
        assertThat(SubscriptionService.retiresTaskSubscription(
                        new icu.funkye.clever.mcp.McpServiceException(-32001, "upstream unavailable")))
                .isFalse();
    }

    @Test
    void journalTaskNotificationRechecksLiveBindingAndGatewayAtDelivery() throws Exception {
        long now = System.currentTimeMillis();
        TaskBinding bound = new TaskBinding(
                "clever-task-1",
                "gateway-1",
                "private-upstream-task",
                PRINCIPAL.subject(),
                "tools/call",
                "echo",
                null,
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                null,
                now,
                null,
                now,
                null,
                null,
                null,
                null,
                null);
        AtomicReference<TaskBinding> stored = new AtomicReference<>(bound);
        TaskStore taskStore = (TaskStore) Proxy.newProxyInstance(
                TaskStore.class.getClassLoader(), new Class<?>[] {TaskStore.class}, (proxy, method, args) -> {
                    if ("get".equals(method.getName())) {
                        return Optional.ofNullable(stored.get());
                    }
                    throw new AssertionError("Delivery authorization must not mutate Task rows: " + method.getName());
                });
        GatewayRecord gateway = new GatewayRecord(
                "gateway-1",
                "gateway",
                "http://127.0.0.1:1/mcp",
                "streamable-http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                1L,
                1L,
                1L,
                1,
                0,
                0);
        AtomicReference<GatewayRecord> current = new AtomicReference<>(gateway);
        RegistryStore registry = (RegistryStore) Proxy.newProxyInstance(
                RegistryStore.class.getClassLoader(), new Class<?>[] {RegistryStore.class}, (proxy, method, args) -> {
                    if ("getGateway".equals(method.getName())) {
                        return Optional.ofNullable(current.get());
                    }
                    throw new AssertionError("Delivery authorization must not enumerate catalog: " + method.getName());
                });
        TaskProxyService proxy = new TaskProxyService(registry, taskStore, null);
        GatewayRequest viewer =
                new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(PRINCIPAL);
        ObjectNode payload = baseTask("working");
        NotificationEvent valid = new NotificationEvent(
                11L,
                NotificationEventType.TASK_UPDATED,
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                PRINCIPAL.subject(),
                "gateway-1",
                bound.id(),
                null,
                Set.of(),
                payload,
                now);
        assertThat(SubscriptionService.stillAuthorizedTaskEvent(valid, taskRequestMeta(false), viewer, null, proxy))
                .isTrue();

        // Replica B deletes the task while replica A is consuming an already
        // published journal row. A's old ACL snapshot must not authorize delivery.
        stored.set(null);
        assertThat(SubscriptionService.stillAuthorizedTaskEvent(valid, taskRequestMeta(false), viewer, null, proxy))
                .isFalse();

        stored.set(bound);
        current.set(new GatewayRecord(
                gateway.id(),
                gateway.name(),
                gateway.url(),
                gateway.transport(),
                gateway.authType(),
                gateway.oauthConfig(),
                false,
                gateway.visibility(),
                gateway.teamId(),
                gateway.ownerId(),
                gateway.addHeaders(),
                gateway.removeHeaders(),
                gateway.createdAt(),
                gateway.updatedAt() + 1,
                gateway.version() + 1,
                gateway.toolCount(),
                gateway.promptCount(),
                gateway.resourceCount(),
                gateway.mode()));
        assertThat(SubscriptionService.stillAuthorizedTaskEvent(valid, taskRequestMeta(false), viewer, null, proxy))
                .isFalse();

        current.set(gateway);
        GatewayRequest anotherUser = viewer.withPrincipal(
                new Principal("another-user", CredentialType.SESSION, Set.of("tools.execute"), Set.of(), false));
        assertThat(SubscriptionService.stillAuthorizedTaskEvent(
                        valid, taskRequestMeta(false), anotherUser, null, proxy))
                .isFalse();
        assertThat(SubscriptionService.stillAuthorizedTaskEvent(
                        valid, taskRequestMeta(false), viewer, "other-server", proxy))
                .isFalse();

        NotificationEvent forgedRouting = new NotificationEvent(
                valid.sequence() + 1,
                NotificationEventType.TASK_UPDATED,
                valid.requiredPermission(),
                valid.visibility(),
                valid.teamId(),
                valid.ownerId(),
                valid.subjectId(),
                "other-gateway",
                valid.entityId(),
                null,
                Set.of(),
                payload,
                now);
        assertThat(SubscriptionService.stillAuthorizedTaskEvent(
                        forgedRouting, taskRequestMeta(false), viewer, null, proxy))
                .isFalse();
        NotificationEvent forgedSubject = new NotificationEvent(
                valid.sequence() + 2,
                NotificationEventType.TASK_UPDATED,
                valid.requiredPermission(),
                valid.visibility(),
                valid.teamId(),
                valid.ownerId(),
                "other-user",
                valid.gatewayId(),
                valid.entityId(),
                null,
                Set.of(),
                payload,
                now);
        assertThat(SubscriptionService.stillAuthorizedTaskEvent(
                        forgedSubject, taskRequestMeta(false), viewer, null, proxy))
                .isFalse();
    }

    @Test
    void associationOnlyChangesRemainVirtualServerLocal() {
        NotificationEvent associationChange = new NotificationEvent(
                2L,
                NotificationEventType.TOOLS_LIST_CHANGED,
                "tools.read",
                Visibility.PUBLIC,
                null,
                null,
                null,
                null,
                null,
                null,
                Set.of("server-1"),
                null,
                2L);

        assertThat(SubscriptionService.matches(associationChange, TOOLS, PRINCIPAL, null))
                .isFalse();
        assertThat(SubscriptionService.matches(associationChange, TOOLS, PRINCIPAL, "server-1"))
                .isTrue();
    }

    private static Principal workloadPrincipal(String subject, String workloadId, Set<String> serverIds) {
        return new Principal(
                subject,
                CredentialType.SESSION,
                Set.of("*"),
                Map.of(),
                null,
                true,
                null,
                new WorkloadIdentity(workloadId, WorkloadKind.AGENT, workloadId, serverIds));
    }

    private static ObjectNode taskRequestMeta(boolean elicitation) {
        ObjectNode meta = JSON.createObjectNode();
        ObjectNode capabilities = meta.putObject("io.modelcontextprotocol/clientCapabilities");
        capabilities.putObject("extensions").putObject("io.modelcontextprotocol/tasks");
        if (elicitation) capabilities.putObject("elicitation").putObject("form");
        return meta;
    }

    private static NotificationEvent taskEvent(ObjectNode payload) {
        return new NotificationEvent(
                10L,
                NotificationEventType.TASK_UPDATED,
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                null,
                "gateway-1",
                payload.path("taskId").asText(),
                null,
                Set.of(),
                payload,
                10L);
    }

    private static ObjectNode baseTask(String status) {
        ObjectNode task = JSON.createObjectNode();
        task.put("resultType", "complete");
        task.put("taskId", "clever-task-1");
        task.put("status", status);
        task.put("createdAt", "2026-09-21T00:00:00Z");
        task.put("lastUpdatedAt", "2026-09-21T00:00:01Z");
        task.putNull("ttlMs");
        return task;
    }

    private static ServerRecord server(String id, Set<String> toolIds, Set<String> a2aIds, Set<String> grpcIds) {
        return new ServerRecord(
                id,
                id,
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                toolIds,
                Set.of(),
                Set.of(),
                a2aIds,
                grpcIds,
                1L,
                1L,
                0L);
    }
}
