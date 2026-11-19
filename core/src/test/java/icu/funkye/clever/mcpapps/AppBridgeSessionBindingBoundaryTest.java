package icu.funkye.clever.mcpapps;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppBridgeSessionBindingBoundaryTest {

    @Test
    void createAcceptsExactJdbcColumnBoundaries() throws Exception {
        RecordingStore store = new RecordingStore();
        AppBridgeSessionService service = service(store);
        String subject = "s".repeat(512);
        String hostSession = "h".repeat(512);
        String serverId = "v".repeat(36);
        String resourceUri = "ui://" + "r".repeat(2043);

        AppBridgeSession created = service.create(subject, hostSession, serverId, resourceUri, 1_000L);

        assertThat(store.creates).isEqualTo(1);
        assertThat(created.principalSubject()).isEqualTo(subject);
        assertThat(created.mcpSessionId()).isEqualTo(hostSession);
        assertThat(created.serverId()).isEqualTo(serverId);
        assertThat(created.resourceUri()).isEqualTo(resourceUri);
    }

    @Test
    void createRejectsOversizedBindingsBeforePersistence() {
        assertCreateRejected("s".repeat(513), "host", "server", "ui://app", "principal subject");
        assertCreateRejected("subject", "h".repeat(513), "server", "ui://app", "Mcp-Session-Id");
        assertCreateRejected("subject", "host", "v".repeat(37), "ui://app", "server id");
        assertCreateRejected("subject", "host", "server", "ui://" + "r".repeat(2044), "resource URI");
    }

    @Test
    void resolveRejectsOversizedLookupBindingsBeforeJdbcQuery() {
        RecordingStore store = new RecordingStore();
        AppBridgeSessionService service = service(store);

        assertThatThrownBy(() -> service.resolve("i".repeat(65), "subject", "host", 1_000L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bridge session id");
        assertThatThrownBy(() -> service.resolve("id", "s".repeat(513), "host", 1_000L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("principal subject");
        assertThatThrownBy(() -> service.resolve("id", "subject", "h".repeat(513), 1_000L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Mcp-Session-Id");

        assertThat(store.finds).isZero();
    }

    private static void assertCreateRejected(
            String subject, String hostSession, String serverId, String resourceUri, String field) {
        RecordingStore store = new RecordingStore();
        AppBridgeSessionService service = service(store);

        assertThatThrownBy(() -> service.create(subject, hostSession, serverId, resourceUri, 1_000L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(field)
                .hasMessageContaining("too long");
        assertThat(store.creates).isZero();
    }

    private static AppBridgeSessionService service(RecordingStore store) {
        return new AppBridgeSessionService(new McpAppsPolicy(true), store, Duration.ofMinutes(15));
    }

    private static final class RecordingStore implements AppBridgeSessionStore {
        int creates;
        int finds;

        @Override
        public AppBridgeSession create(AppBridgeSession session) {
            creates++;
            return session;
        }

        @Override
        public Optional<AppBridgeSession> findActive(
                String id, String principalSubject, String mcpSessionId, long now) {
            finds++;
            return Optional.empty();
        }

        @Override
        public boolean transitionLifecycle(
                String id,
                String principalSubject,
                String mcpSessionId,
                AppBridgeLifecycleState expected,
                AppBridgeLifecycleState target,
                long now) {
            return false;
        }

        @Override
        public boolean deleteOwned(String id, String principalSubject) {
            return false;
        }

        @Override
        public int deleteExpired(long now, int limit) {
            return 0;
        }
    }
}
