package icu.funkye.clever.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerRecord;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SubscriptionEventRoutingTest {
    private static final Principal PRINCIPAL = Principal.bootstrap();
    private static final SubscriptionFilter TOOLS =
            new SubscriptionFilter(true, false, false, List.of(), Set.of());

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
        assertThat(SubscriptionService.matches(change, TOOLS, PRINCIPAL, "server-1")).isTrue();
        assertThat(SubscriptionService.matches(change, TOOLS, PRINCIPAL, "server-2")).isFalse();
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
        SubscriptionFilter mixed = new SubscriptionFilter(
                true, false, false, List.of(), Set.of("task-1", "task-2"));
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

        assertThat(SubscriptionService.matches(
                taskUpdate, mixed, PRINCIPAL, null, Set.of("task-2"))).isFalse();
        assertThat(SubscriptionService.matches(
                taskUpdate, mixed, PRINCIPAL, null, Set.of("task-1", "task-2"))).isTrue();
        assertThat(SubscriptionService.matches(
                toolChange, mixed, PRINCIPAL, null, Set.of("task-2"))).isTrue();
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

        assertThat(SubscriptionService.matches(associationChange, TOOLS, PRINCIPAL, null)).isFalse();
        assertThat(SubscriptionService.matches(associationChange, TOOLS, PRINCIPAL, "server-1")).isTrue();
    }
    private static ServerRecord server(
            String id, Set<String> toolIds, Set<String> a2aIds, Set<String> grpcIds) {
        return new ServerRecord(
                id, id, null, null, List.of(), true,
                Visibility.PUBLIC, null, null,
                toolIds, Set.of(), Set.of(), a2aIds, grpcIds,
                1L, 1L, 0L);
    }

}
