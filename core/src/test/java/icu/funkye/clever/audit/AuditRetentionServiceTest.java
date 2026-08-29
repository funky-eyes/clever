package icu.funkye.clever.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AuditRetentionServiceTest {
    @Test
    void capsTheAmountOfDeletionWorkPerRun() throws Exception {
        RecordingStore store = new RecordingStore(100, 100, 100, 100);
        AuditRetentionSettings settings = new AuditRetentionSettings(
                true, Duration.ofSeconds(60), Duration.ofMinutes(5), 100, 3);
        try (AuditRetentionService service = new AuditRetentionService(store, settings, () -> 1_000_000L)) {
            assertThat(service.runOnce()).isEqualTo(300);
        }
        assertThat(store.cutoffs).containsExactly(940_000L, 940_000L, 940_000L);
        assertThat(store.limits).containsExactly(100, 100, 100);
    }

    @Test
    void stopsWhenAStoreReturnsAPartialBatch() throws Exception {
        RecordingStore store = new RecordingStore(100, 20, 100);
        AuditRetentionSettings settings = new AuditRetentionSettings(
                true, Duration.ofSeconds(60), Duration.ofMinutes(5), 100, 10);
        try (AuditRetentionService service = new AuditRetentionService(store, settings, () -> 1_000_000L)) {
            assertThat(service.runOnce()).isEqualTo(120);
        }
        assertThat(store.cutoffs).hasSize(2);
    }

    @Test
    void disabledRetentionPerformsNoStoreDeletes() throws Exception {
        RecordingStore store = new RecordingStore(100);
        try (AuditRetentionService service = new AuditRetentionService(
                store, AuditRetentionSettings.disabled(), () -> 1_000_000L)) {
            assertThat(service.runOnce()).isZero();
        }
        assertThat(store.cutoffs).isEmpty();
    }

    private static final class RecordingStore implements AuditTrailStore {
        private final int[] responses;
        private int next;
        private final List<Long> cutoffs = new ArrayList<>();
        private final List<Integer> limits = new ArrayList<>();

        private RecordingStore(int... responses) {
            this.responses = responses;
        }

        @Override public void append(AuditRecord record) {}
        @Override public Optional<AuditRecord> get(String id) { return Optional.empty(); }
        @Override public List<AuditRecord> search(AuditQuery query) { return List.of(); }

        @Override
        public int deleteOlderThan(long cutoffExclusive, int limit) {
            cutoffs.add(cutoffExclusive);
            limits.add(limit);
            return next < responses.length ? responses[next++] : 0;
        }
    }
}
