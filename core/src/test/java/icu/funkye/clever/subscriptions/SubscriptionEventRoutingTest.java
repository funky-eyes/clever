package icu.funkye.clever.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.Visibility;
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
}
