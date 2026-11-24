package icu.funkye.clever.subscriptions;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Direct Proxy subscriptions are opt-in and Task-ID only; an HTTP selector
 * must never turn a root/catalog stream into a different Gateway's stream.
 * The service is exercised before stream launch to isolate authorization
 * from scheduler/transport details.
 */
class DirectProxyTaskSubscriptionTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String SELECTOR = "X-Context-Forge-Gateway-Id";

    @Test
    void selectedGatewayCanListenOnlyToAnAuthorizedDurableDirectTask() throws Exception {
        try (Fixture fixture = new Fixture()) {
            GatewayResponse response = fixture.service.listen(
                    JSON.getNodeFactory().textNode("subscription-1"),
                    taskSubscription("local-task-1"),
                    fixture.request("direct-1"),
                    null);
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.streaming()).isTrue();
            response.abortStream();
            assertThat(fixture.service.activeSubscriptions()).isZero();
            assertThat(fixture.journalSnapshots).hasValue(1);

            ObjectNode catalog = taskSubscription("local-task-1");
            catalog.withObject("notifications").put("toolsListChanged", true);
            assertDenied(
                    fixture,
                    catalog,
                    fixture.request("direct-1"),
                    "Direct-proxy subscriptions require only non-empty taskIds");

            ObjectNode resources = taskSubscription("local-task-1");
            resources
                    .withObject("notifications")
                    .putArray("resourceSubscriptions")
                    .add("clever://private-resource");
            assertDenied(
                    fixture,
                    resources,
                    fixture.request("direct-1"),
                    "Direct-proxy subscriptions require only non-empty taskIds");

            ObjectNode emptyTaskList = taskSubscription("local-task-1");
            emptyTaskList.withObject("notifications").putArray("taskIds");
            assertDenied(
                    fixture,
                    emptyTaskList,
                    fixture.request("direct-1"),
                    "Direct-proxy subscriptions require only non-empty taskIds");

            assertDenied(fixture, taskSubscription("local-task-1"), fixture.request("other-gateway"), "Task not found");
            assertDenied(fixture, taskSubscription("missing-task"), fixture.request("direct-1"), "Task not found");
            assertThat(fixture.journalSnapshots).hasValue(1);
        }
    }

    @Test
    void currentGatewayModeVersionAndOriginalTaskContractRemainAuthoritative() throws Exception {
        try (Fixture fixture = new Fixture()) {
            GatewayRecord original = fixture.gateway.get();

            // Revoking the Gateway on another instance invalidates this
            // subscription even when an old event remains in the journal.
            fixture.gateway.set(changed(original, false, original.mode(), original.version() + 1));
            assertDenied(fixture, taskSubscription("local-task-1"), fixture.request("direct-1"), "Task not found");

            fixture.gateway.set(changed(original, true, GatewayMode.CATALOG, original.version() + 1));
            assertDenied(fixture, taskSubscription("local-task-1"), fixture.request("direct-1"), "Task not found");

            fixture.gateway.set(changed(original, true, original.mode(), original.version() + 1));
            assertDenied(fixture, taskSubscription("local-task-1"), fixture.request("direct-1"), "Task not found");

            // An older catalog Task with the same local Gateway ID must not
            // be interpreted as a Direct Proxy Task.
            fixture.gateway.set(original);
            TaskBinding previous = fixture.binding.get();
            fixture.binding.set(new TaskBinding(
                    previous.id(),
                    previous.providerType(),
                    previous.gatewayId(),
                    previous.upstreamTaskId(),
                    previous.creatorSubject(),
                    previous.creatorWorkloadId(),
                    previous.sourceMethod(),
                    previous.sourceName(),
                    previous.sourceEntityId(),
                    null,
                    previous.requiredPermission(),
                    previous.visibility(),
                    previous.teamId(),
                    previous.ownerId(),
                    previous.serverId(),
                    previous.createdAt(),
                    previous.expiresAt(),
                    previous.updatedAt(),
                    previous.pollIntervalMs(),
                    previous.nextPollAt(),
                    previous.statusFingerprint(),
                    previous.pollLeaseOwner(),
                    previous.pollLeaseUntil()));
            assertDenied(fixture, taskSubscription("local-task-1"), fixture.request("direct-1"), "Task not found");
            assertThat(fixture.journalSnapshots).hasValue(0);
        }
    }

    private static void assertDenied(Fixture fixture, ObjectNode params, GatewayRequest request, String expected) {
        assertThatThrownBy(() ->
                        fixture.service.listen(JSON.getNodeFactory().textNode("subscription-1"), params, request, null))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining(expected)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
    }

    private static ObjectNode taskSubscription(String taskId) {
        ObjectNode params = JSON.createObjectNode();
        params.putObject("notifications").putArray("taskIds").add(taskId);
        params.putObject("_meta")
                .putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions")
                .putObject("io.modelcontextprotocol/tasks");
        return params;
    }

    private static GatewayRecord changed(GatewayRecord original, boolean enabled, GatewayMode mode, long version) {
        return new GatewayRecord(
                original.id(),
                original.name(),
                original.url(),
                original.transport(),
                original.authType(),
                original.oauthConfig(),
                enabled,
                original.visibility(),
                original.teamId(),
                original.ownerId(),
                original.addHeaders(),
                original.removeHeaders(),
                original.createdAt(),
                original.updatedAt() + 1,
                version,
                original.toolCount(),
                original.promptCount(),
                original.resourceCount(),
                mode);
    }

    private static final class Fixture implements AutoCloseable {
        final AtomicReference<GatewayRecord> gateway = new AtomicReference<>(new GatewayRecord(
                "direct-1",
                "direct",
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
                5L,
                0,
                0,
                0,
                GatewayMode.DIRECT_PROXY));
        final AtomicReference<TaskBinding> binding = new AtomicReference<>(new TaskBinding(
                "local-task-1",
                TaskBinding.PROVIDER_MCP_GATEWAY,
                "direct-1",
                "upstream-private-task-1",
                Principal.bootstrap().subject(),
                null,
                "tools/call",
                "echo",
                null,
                5L,
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                null,
                System.currentTimeMillis(),
                null,
                System.currentTimeMillis(),
                null,
                null,
                null,
                null,
                null));
        final AtomicInteger journalSnapshots = new AtomicInteger();
        final SubscriptionService service;

        Fixture() {
            RegistryStore registry = (RegistryStore) Proxy.newProxyInstance(
                    RegistryStore.class.getClassLoader(),
                    new Class<?>[] {RegistryStore.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getGatewayPreviewMetadata" ->
                            Optional.ofNullable(gateway.get())
                                    .filter(value -> value.id().equals(args[0]))
                                    .map(GatewayPreviewMetadata::from);
                        case "getGateway" ->
                            Optional.ofNullable(gateway.get())
                                    .filter(value -> value.id().equals(args[0]));
                        default ->
                            throw new AssertionError(
                                    "Task subscription cannot query unrelated registry data: " + method.getName());
                    });
            TaskStore tasks = (TaskStore) Proxy.newProxyInstance(
                    TaskStore.class.getClassLoader(),
                    new Class<?>[] {TaskStore.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "available" -> true;
                        case "get" -> {
                            TaskBinding current = binding.get();
                            yield Optional.ofNullable(
                                    current != null && current.id().equals(args[0]) ? current : null);
                        }
                        default ->
                            throw new AssertionError(
                                    "Subscription preflight cannot modify Task rows: " + method.getName());
                    });
            NotificationJournal journal = (NotificationJournal) Proxy.newProxyInstance(
                    NotificationJournal.class.getClassLoader(),
                    new Class<?>[] {NotificationJournal.class},
                    (proxy, method, args) -> {
                        if ("latestSequence".equals(method.getName())) {
                            journalSnapshots.incrementAndGet();
                            return 0L;
                        }
                        throw new AssertionError("Journal cannot be consumed before stream start: " + method.getName());
                    });
            service = new SubscriptionService(
                    null, false, registry, null, tasks, null, journal, CleverConfig.fromSystem());
        }

        GatewayRequest request(String selector) {
            return new GatewayRequest("POST", "/mcp", null, Map.of(SELECTOR, List.of(selector)), new byte[0], null)
                    .withPrincipal(Principal.bootstrap());
        }

        @Override
        public void close() {
            service.close();
        }
    }
}
