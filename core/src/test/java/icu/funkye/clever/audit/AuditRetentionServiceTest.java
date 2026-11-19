package icu.funkye.clever.audit;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class AuditRetentionServiceTest {
    @Test
    void capsTheAmountOfDeletionWorkPerRun() throws Exception {
        RecordingStore store = new RecordingStore(100, 100, 100, 100);
        AuditRetentionSettings settings =
                new AuditRetentionSettings(true, Duration.ofSeconds(60), Duration.ofMinutes(5), 100, 3);
        try (AuditRetentionService service = new AuditRetentionService(store, settings, () -> 1_000_000L)) {
            assertThat(service.runOnce()).isEqualTo(300);
        }
        assertThat(store.cutoffs).containsExactly(940_000L, 940_000L, 940_000L);
        assertThat(store.limits).containsExactly(100, 100, 100);
    }

    @Test
    void stopsWhenAStoreReturnsAPartialBatch() throws Exception {
        RecordingStore store = new RecordingStore(100, 20, 100);
        AuditRetentionSettings settings =
                new AuditRetentionSettings(true, Duration.ofSeconds(60), Duration.ofMinutes(5), 100, 10);
        try (AuditRetentionService service = new AuditRetentionService(store, settings, () -> 1_000_000L)) {
            assertThat(service.runOnce()).isEqualTo(120);
        }
        assertThat(store.cutoffs).hasSize(2);
    }

    @Test
    void usesReceiptGatedDeletionWhenAnArchiveDestinationIsRequired() throws Exception {
        RecordingStore store = new RecordingStore(50, 0);
        AuditRetentionSettings settings = new AuditRetentionSettings(
                true, Duration.ofSeconds(60), Duration.ofMinutes(5), 50, 3, "compliance-primary");
        try (AuditRetentionService service = new AuditRetentionService(store, settings, () -> 1_000_000L)) {
            assertThat(service.runOnce()).isEqualTo(50);
        }
        assertThat(store.cutoffs).isEmpty();
        assertThat(store.archivedCutoffs).containsExactly(940_000L, 940_000L);
        assertThat(store.archiveDestinations).containsExactly("compliance-primary", "compliance-primary");
        assertThat(store.limits).containsExactly(50, 50);
    }

    @Test
    void closeInterruptsAndWaitsForAnActiveCleanup() throws Exception {
        BlockingStore store = new BlockingStore();
        AuditRetentionSettings settings =
                new AuditRetentionSettings(true, Duration.ofSeconds(60), Duration.ofSeconds(1), 1, 1);
        AuditRetentionService service = new AuditRetentionService(store, settings, () -> 1_000_000L);
        service.start();
        try {
            assertThat(store.started.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            service.close();
        }
        assertThat(store.interrupted.await(1, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void disabledRetentionPerformsNoStoreDeletes() throws Exception {
        RecordingStore store = new RecordingStore(100);
        try (AuditRetentionService service =
                new AuditRetentionService(store, AuditRetentionSettings.disabled(), () -> 1_000_000L)) {
            assertThat(service.runOnce()).isZero();
        }
        assertThat(store.cutoffs).isEmpty();
    }

    private static final class BlockingStore implements AuditTrailStore {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch interrupted = new CountDownLatch(1);
        private final CountDownLatch block = new CountDownLatch(1);

        @Override
        public void append(AuditRecord record) {}

        @Override
        public Optional<AuditRecord> get(String id) {
            return Optional.empty();
        }

        @Override
        public List<AuditRecord> search(AuditQuery query) {
            return List.of();
        }

        @Override
        public int deleteOlderThan(long cutoffExclusive, int limit) {
            started.countDown();
            try {
                block.await();
            } catch (InterruptedException e) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return 0;
        }
    }

    private static final class RecordingStore implements AuditTrailStore {
        private final int[] responses;
        private int next;
        private final List<Long> cutoffs = new ArrayList<>();
        private final List<Long> archivedCutoffs = new ArrayList<>();
        private final List<String> archiveDestinations = new ArrayList<>();
        private final List<Integer> limits = new ArrayList<>();

        private RecordingStore(int... responses) {
            this.responses = responses;
        }

        @Override
        public void append(AuditRecord record) {}

        @Override
        public Optional<AuditRecord> get(String id) {
            return Optional.empty();
        }

        @Override
        public List<AuditRecord> search(AuditQuery query) {
            return List.of();
        }

        @Override
        public int deleteOlderThan(long cutoffExclusive, int limit) {
            cutoffs.add(cutoffExclusive);
            limits.add(limit);
            return next < responses.length ? responses[next++] : 0;
        }

        @Override
        public int deleteArchivedOlderThan(long cutoffExclusive, String destination, int limit) {
            archivedCutoffs.add(cutoffExclusive);
            archiveDestinations.add(destination);
            limits.add(limit);
            return next < responses.length ? responses[next++] : 0;
        }
    }
}
