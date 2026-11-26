package icu.funkye.clever.subscriptions;

import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryChangePublisherGrpcTest {
    @Test
    void grpcServiceChangesPublishToolInvalidationForGlobalAndAssociatedViews() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        ServerRecord associated = new ServerRecord(
                "server-1",
                "server",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of("grpc-1"),
                1L,
                1L,
                0L);
        ServerStore servers = proxy(ServerStore.class, (method, args) -> {
            if ("list".equals(method)) return List.of(associated);
            throw new UnsupportedOperationException(method);
        });
        RegistryStore registry = proxy(RegistryStore.class, (method, args) -> {
            throw new UnsupportedOperationException(method);
        });

        RegistryChangePublisher publisher = new RegistryChangePublisher(journal, registry, servers);
        GrpcServiceRecord service = new GrpcServiceRecord(
                "grpc-1",
                "orders",
                "orders.internal:443",
                null,
                true,
                true,
                null,
                null,
                null,
                List.of(),
                30_000L,
                4L * 1024 * 1024,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                2L,
                3L);

        publisher.grpcServiceChanged(service);

        NotificationEventDraft event = journal.event;
        assertThat(event).isNotNull();
        assertThat(event.type()).isEqualTo(NotificationEventType.TOOLS_LIST_CHANGED);
        assertThat(event.requiredPermission()).isEqualTo("tools.read");
        assertThat(event.visibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(event.gatewayId()).isNull();
        assertThat(event.entityId()).isEqualTo("grpc-1");
        assertThat(event.entityKey()).isEqualTo("orders");
        assertThat(event.serverIds()).containsExactly("server-1");
    }

    @Test
    void gatewayImpactExcludesInactiveTombstonesAndTheirServerAssociations() throws Exception {
        ToolRecord activeTool = new ToolRecord(
                "tool-active",
                "gateway-1",
                "active",
                null,
                null,
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        ToolRecord tombstoneTool = new ToolRecord(
                "tool-tombstone",
                "gateway-1",
                "tombstone",
                null,
                null,
                null,
                null,
                null,
                false,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                1L);
        ResourceRecord activeResource = new ResourceRecord(
                "resource-active",
                "gateway-1",
                "demo://active",
                "active",
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        ResourceRecord tombstoneResource = new ResourceRecord(
                "resource-tombstone",
                "gateway-1",
                "demo://tombstone",
                "tombstone",
                null,
                null,
                null,
                false,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                1L);
        PromptRecord activePrompt = new PromptRecord(
                "prompt-active",
                "gateway-1",
                "active",
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                0L);
        PromptRecord tombstonePrompt = new PromptRecord(
                "prompt-tombstone",
                "gateway-1",
                "tombstone",
                null,
                null,
                null,
                false,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                1L);

        ServerRecord activeServer = new ServerRecord(
                "server-active",
                "active",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(activeTool.id()),
                Set.of(activeResource.id()),
                Set.of(activePrompt.id()),
                Set.of(),
                Set.of(),
                1L,
                1L,
                0L);
        ServerRecord tombstoneOnlyServer = new ServerRecord(
                "server-tombstone",
                "tombstone",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(tombstoneTool.id()),
                Set.of(tombstoneResource.id()),
                Set.of(tombstonePrompt.id()),
                Set.of(),
                Set.of(),
                1L,
                1L,
                0L);

        RegistryStore registry = proxy(RegistryStore.class, (method, args) -> switch (method) {
            case "listTools" -> List.of(activeTool, tombstoneTool);
            case "listResources" -> List.of(activeResource, tombstoneResource);
            case "listPrompts" -> List.of(activePrompt, tombstonePrompt);
            default -> throw new UnsupportedOperationException(method);
        });
        ServerStore servers = proxy(ServerStore.class, (method, args) -> {
            if ("list".equals(method)) return List.of(activeServer, tombstoneOnlyServer);
            throw new UnsupportedOperationException(method);
        });

        RegistryChangePublisher.GatewayImpact impact = new RegistryChangePublisher(
                        new RecordingJournal(), registry, servers)
                .captureGatewayImpact("gateway-1");

        assertThat(impact.toolIds()).containsExactly(activeTool.id());
        assertThat(impact.resourceIds()).containsExactly(activeResource.id());
        assertThat(impact.promptIds()).containsExactly(activePrompt.id());
        assertThat(impact.toolServerIds()).containsExactly(activeServer.id());
        assertThat(impact.resourceServerIds()).containsExactly(activeServer.id());
        assertThat(impact.promptServerIds()).containsExactly(activeServer.id());
    }

    @Test
    void tombstoneOnlyGatewayImpactPublishesNoListChange() throws Exception {
        ToolRecord tool = new ToolRecord(
                "tool-tombstone-only",
                "gateway-tombstone",
                "tool",
                null,
                null,
                null,
                null,
                null,
                false,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                1L);
        ResourceRecord resource = new ResourceRecord(
                "resource-tombstone-only",
                "gateway-tombstone",
                "demo://tombstone",
                "resource",
                null,
                null,
                null,
                false,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                1L);
        PromptRecord prompt = new PromptRecord(
                "prompt-tombstone-only",
                "gateway-tombstone",
                "prompt",
                null,
                null,
                null,
                false,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                1L);
        ServerRecord associated = new ServerRecord(
                "server-tombstone-only",
                "server",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(tool.id()),
                Set.of(resource.id()),
                Set.of(prompt.id()),
                Set.of(),
                Set.of(),
                1L,
                1L,
                0L);

        RegistryStore registry = proxy(RegistryStore.class, (method, args) -> switch (method) {
            case "listTools" -> List.of(tool);
            case "listResources" -> List.of(resource);
            case "listPrompts" -> List.of(prompt);
            default -> throw new UnsupportedOperationException(method);
        });
        ServerStore servers = proxy(ServerStore.class, (method, args) -> {
            if ("list".equals(method)) return List.of(associated);
            throw new UnsupportedOperationException(method);
        });
        RecordingJournal journal = new RecordingJournal();
        RegistryChangePublisher publisher = new RegistryChangePublisher(journal, registry, servers);

        RegistryChangePublisher.GatewayImpact impact = publisher.captureGatewayImpact("gateway-tombstone");
        publisher.publishGatewayImpact(
                new GatewayRecord(
                        "gateway-tombstone",
                        "gateway-tombstone",
                        "https://example.com/mcp",
                        "streamable_http",
                        "open",
                        null,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        java.util.Map.of(),
                        List.of(),
                        1L,
                        1L,
                        0L,
                        0,
                        0,
                        0),
                impact);

        assertThat(impact.toolIds()).isEmpty();
        assertThat(impact.resourceIds()).isEmpty();
        assertThat(impact.promptIds()).isEmpty();
        assertThat(journal.event).isNull();
    }

    @Test
    void gatewayRemovalPublishesFinalInvalidationForEveryFederatedCatalogKind() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        RegistryStore registry = proxy(RegistryStore.class, (method, args) -> {
            throw new UnsupportedOperationException(method);
        });
        ServerStore servers = proxy(ServerStore.class, (method, args) -> {
            throw new UnsupportedOperationException(method);
        });
        RegistryChangePublisher publisher = new RegistryChangePublisher(journal, registry, servers);
        GatewayRecord gateway = new GatewayRecord(
                "gateway-delete",
                "gateway-delete",
                "https://example.com/mcp",
                "streamable_http",
                "open",
                null,
                true,
                Visibility.TEAM,
                "team-a",
                null,
                java.util.Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);

        publisher.publishGatewayRemoval(gateway);

        assertThat(journal.events)
                .extracting(NotificationEventDraft::type)
                .containsExactly(
                        NotificationEventType.TOOLS_LIST_CHANGED,
                        NotificationEventType.RESOURCES_LIST_CHANGED,
                        NotificationEventType.PROMPTS_LIST_CHANGED);
        assertThat(journal.events).allSatisfy(event -> {
            assertThat(event.gatewayId()).isEqualTo(gateway.id());
            assertThat(event.visibility()).isEqualTo(Visibility.TEAM);
            assertThat(event.teamId()).isEqualTo("team-a");
            assertThat(event.serverIds()).isEmpty();
        });
    }

    @Test
    void gatewayRemovalAttemptsAllCatalogInvalidationsAfterOneJournalFailure() {
        RecordingJournal journal = new RecordingJournal(NotificationEventType.TOOLS_LIST_CHANGED);
        RegistryStore registry = proxy(RegistryStore.class, (method, args) -> {
            throw new UnsupportedOperationException(method);
        });
        ServerStore servers = proxy(ServerStore.class, (method, args) -> {
            throw new UnsupportedOperationException(method);
        });
        RegistryChangePublisher publisher = new RegistryChangePublisher(journal, registry, servers);
        GatewayRecord gateway = new GatewayRecord(
                "gateway-delete-failure",
                "gateway-delete-failure",
                "https://example.com/mcp",
                "streamable_http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                java.util.Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);

        assertThatThrownBy(() -> publisher.publishGatewayRemoval(gateway))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("synthetic journal failure");

        assertThat(journal.events)
                .extracting(NotificationEventDraft::type)
                .containsExactly(
                        NotificationEventType.TOOLS_LIST_CHANGED,
                        NotificationEventType.RESOURCES_LIST_CHANGED,
                        NotificationEventType.PROMPTS_LIST_CHANGED);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Invocation invocation) {
        return (T) Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[] {type},
                (proxy, method, args) -> invocation.call(method.getName(), args));
    }

    @FunctionalInterface
    private interface Invocation {
        Object call(String method, Object[] args) throws Throwable;
    }

    private static final class RecordingJournal implements NotificationJournal {
        private final List<NotificationEventDraft> events = new ArrayList<>();
        private final NotificationEventType failType;
        private NotificationEventDraft event;

        private RecordingJournal() {
            this(null);
        }

        private RecordingJournal(NotificationEventType failType) {
            this.failType = failType;
        }

        @Override
        public long publish(NotificationEventDraft event) {
            this.event = event;
            events.add(event);
            if (event.type() == failType) {
                throw new IllegalStateException("synthetic journal failure");
            }
            return events.size();
        }

        @Override
        public List<NotificationEvent> readAfter(long sequence, int limit) {
            return List.of();
        }

        @Override
        public long latestSequence() {
            return 0L;
        }

        @Override
        public int deleteOlderThan(long createdAtExclusive) {
            return 0;
        }
    }
}
