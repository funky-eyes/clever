package icu.funkye.clever.mcpapps;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeSessionCleanupServiceTest {
    @Test
    void cleanupIsDisabledWithTheFeatureAndBoundedWhenEnabled() throws Exception {
        RecordingStore store = new RecordingStore(3, 3, 1);
        McpAppsSettings disabled = new McpAppsSettings(false, Duration.ofMinutes(15), Duration.ofMinutes(5), 3, 4);
        try (AppBridgeSessionCleanupService service = new AppBridgeSessionCleanupService(store, disabled, () -> 100L)) {
            assertThat(service.runOnce()).isZero();
            assertThat(store.calls).isZero();
        }

        McpAppsSettings enabled = new McpAppsSettings(true, Duration.ofMinutes(15), Duration.ofMinutes(5), 3, 4);
        try (AppBridgeSessionCleanupService service = new AppBridgeSessionCleanupService(store, enabled, () -> 1234L)) {
            assertThat(service.runOnce()).isEqualTo(7);
            assertThat(store.calls).isEqualTo(3);
            assertThat(store.lastNow).isEqualTo(1234L);
        }
    }

    private static final class RecordingStore implements AppBridgeSessionStore {
        private final ArrayDeque<Integer> results = new ArrayDeque<>();
        private int calls;
        private long lastNow;

        private RecordingStore(Integer... values) {
            java.util.Collections.addAll(results, values);
        }

        @Override
        public AppBridgeSession create(AppBridgeSession session) {
            return session;
        }

        @Override
        public Optional<AppBridgeSession> findActive(String id, String subject, String host, long now) {
            return Optional.empty();
        }

        @Override
        public boolean transitionLifecycle(
                String id,
                String subject,
                String host,
                AppBridgeLifecycleState expected,
                AppBridgeLifecycleState target,
                long now) {
            return false;
        }

        @Override
        public boolean deleteOwned(String id, String subject) {
            return false;
        }

        @Override
        public int deleteExpired(long now, int limit) {
            calls++;
            lastNow = now;
            return results.isEmpty() ? 0 : results.removeFirst();
        }
    }
}
