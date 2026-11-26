package icu.funkye.clever.mcp;

import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskCapability;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class RegistryMcpTaskCapabilityLifecycleTest {

    @Test
    void tasksCapabilityIsIndependentOfCurrentToolCatalog() {
        ServerRecord emptyServer = new ServerRecord(
                "s1",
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
                Set.of(),
                1L,
                1L,
                0L);

        RegistryMcpGatewayService service =
                new RegistryMcpGatewayService(null, null, availableTaskStore(), null, emptyServer);

        var capabilities = service.capabilities();

        assertThat(capabilities.has("tools")).isFalse();
        assertThat(capabilities
                        .path("extensions")
                        .path(TaskCapability.EXTENSION_ID)
                        .isObject())
                .isTrue();
        assertThat(capabilities
                        .path("extensions")
                        .path(TaskCapability.EXTENSION_ID)
                        .isEmpty())
                .isTrue();
        assertThat(McpGatewayHandler.methodAdvertised("tasks/get", capabilities))
                .isTrue();
        assertThat(McpGatewayHandler.methodAdvertised("tasks/update", capabilities))
                .isTrue();
        assertThat(McpGatewayHandler.methodAdvertised("tasks/cancel", capabilities))
                .isTrue();
    }

    @Test
    void tasksCapabilityDisappearsWhenTaskPersistenceIsUnavailable() {
        ServerRecord emptyServer = new ServerRecord(
                "s1",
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
                Set.of(),
                1L,
                1L,
                0L);

        TaskStore disabled = new TaskStore() {
            @Override
            public boolean available() {
                return false;
            }

            @Override
            public TaskBinding create(TaskBinding binding) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            @Override
            public boolean delete(String id) {
                return false;
            }

            @Override
            public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) {
                return false;
            }

            @Override
            public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}

            @Override
            public void completePoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void failPoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void updateStatusFingerprint(String id, String fingerprint, long now) {}
        };

        RegistryMcpGatewayService service = new RegistryMcpGatewayService(null, null, disabled, null, emptyServer);
        var capabilities = service.capabilities();

        assertThat(capabilities.path("extensions").has(TaskCapability.EXTENSION_ID))
                .isFalse();
        assertThat(McpGatewayHandler.methodAdvertised("tasks/get", capabilities))
                .isFalse();
        assertThat(McpGatewayHandler.methodAdvertised("tasks/update", capabilities))
                .isFalse();
        assertThat(McpGatewayHandler.methodAdvertised("tasks/cancel", capabilities))
                .isFalse();
    }

    private static TaskStore availableTaskStore() {
        return new TaskStore() {
            @Override
            public TaskBinding create(TaskBinding binding) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            @Override
            public boolean delete(String id) {
                return false;
            }

            @Override
            public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) {
                return false;
            }

            @Override
            public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}

            @Override
            public void completePoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void failPoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void updateStatusFingerprint(String id, String fingerprint, long now) {}
        };
    }
}
