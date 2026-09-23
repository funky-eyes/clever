package icu.funkye.clever.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import org.junit.jupiter.api.Test;

class NotificationJournalRetentionServiceTest {
    @Test
    void deletesInBoundedBatchesUntilPartialBatch() throws Exception {
        RecordingJournal journal = new RecordingJournal(4, 4, 2, 4);
        NotificationJournalRetentionService service = new NotificationJournalRetentionService(
                journal, Duration.ofSeconds(30), Duration.ofSeconds(1),
                4, 8, () -> 100_000L);

        assertThat(service.runOnce()).isEqualTo(10);
        assertThat(journal.calls).isEqualTo(3);
        assertThat(journal.lastCutoff).isEqualTo(70_000L);
        assertThat(journal.lastLimit).isEqualTo(4);
        service.close();
    }

    @Test
    void fullBacklogIsBoundedPerRun() throws Exception {
        RecordingJournal journal = new RecordingJournal(3, 3, 3, 3);
        NotificationJournalRetentionService service = new NotificationJournalRetentionService(
                journal, Duration.ofSeconds(30), Duration.ofSeconds(1),
                3, 2, () -> 100_000L);

        assertThat(service.runOnce()).isEqualTo(6);
        assertThat(journal.calls).isEqualTo(2);
        service.close();
    }

    @Test
    void invalidDeleteCountFailsClosed() {
        RecordingJournal journal = new RecordingJournal(5);
        NotificationJournalRetentionService service = new NotificationJournalRetentionService(
                journal, Duration.ofSeconds(30), Duration.ofSeconds(1),
                4, 1, () -> 100_000L);

        assertThatThrownBy(service::runOnce)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("invalid retention delete count");
        service.close();
    }

    private static final class RecordingJournal implements NotificationJournal {
        private final Queue<Integer> deletes = new ArrayDeque<>();
        private int calls;
        private long lastCutoff;
        private int lastLimit;

        private RecordingJournal(Integer... deletes) {
            this.deletes.addAll(List.of(deletes));
        }

        @Override
        public int deleteOlderThan(long publishedAtExclusive, int limit) {
            calls++;
            lastCutoff = publishedAtExclusive;
            lastLimit = limit;
            return deletes.isEmpty() ? 0 : deletes.remove();
        }

        @Override public long publish(NotificationEventDraft event) { return 0L; }
        @Override public List<NotificationEvent> readAfter(long sequence, int limit) { return List.of(); }
        @Override public long latestSequence() { return 0L; }
        @Override public int deleteOlderThan(long publishedAtExclusive) { return 0; }
    }
}
