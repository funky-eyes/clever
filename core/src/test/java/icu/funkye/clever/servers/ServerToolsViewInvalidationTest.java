package icu.funkye.clever.servers;

import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ServerToolsViewInvalidationTest {
    @Test
    void a2aOnlyAssociationChangesInvalidateToolsView() {
        ServerRecord before = server(Set.of(), Set.of(), Set.of());
        ServerRecord after = server(Set.of(), Set.of("agent-1"), Set.of());

        assertThat(ServerManagementApi.toolsViewChanged(before, after)).isTrue();
    }

    @Test
    void grpcAndNativeToolAssociationChangesInvalidateToolsView() {
        assertThat(ServerManagementApi.toolsViewChanged(
                        server(Set.of(), Set.of(), Set.of()), server(Set.of("tool-1"), Set.of(), Set.of())))
                .isTrue();
        assertThat(ServerManagementApi.toolsViewChanged(
                        server(Set.of(), Set.of(), Set.of()), server(Set.of(), Set.of(), Set.of("grpc-1"))))
                .isTrue();
    }

    @Test
    void unrelatedResourceAssociationDoesNotInvalidateToolsView() {
        ServerRecord before = server(Set.of(), Set.of(), Set.of());
        ServerRecord after = new ServerRecord(
                before.id(),
                before.name(),
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(),
                Set.of("resource-1"),
                Set.of(),
                Set.of(),
                Set.of(),
                1L,
                2L,
                0L);

        assertThat(ServerManagementApi.toolsViewChanged(before, after)).isFalse();
    }

    private static ServerRecord server(Set<String> toolIds, Set<String> a2aIds, Set<String> grpcIds) {
        return new ServerRecord(
                "server-1",
                "server",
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
                2L,
                0L);
    }
}
