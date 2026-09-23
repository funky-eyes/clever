package icu.funkye.clever.subscriptions;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Replica-safe background promotion of transactional notification outbox rows into the ordered journal.
 *
 * <p>The JDBC journal owns cross-replica exclusion through its database publish fence. This worker is deliberately
 * bounded per run so a large backlog cannot monopolize one process or hold the publish fence indefinitely.</p>
 */
public final class NotificationOutboxDispatcher implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(NotificationOutboxDispatcher.class);

    private final NotificationJournal journal;
    private final NotificationOutboxDispatcherSettings settings;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();

    public NotificationOutboxDispatcher(
            NotificationJournal journal, NotificationOutboxDispatcherSettings settings) {
        this.journal = Objects.requireNonNull(journal, "journal");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.scheduler = Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                .daemon(true).name("clever-notification-outbox").unstarted(task));
    }

    public void start() {
        if (!started.compareAndSet(false, true)) return;
        long delayMillis = settings.interval().toMillis();
        scheduler.scheduleWithFixedDelay(this::runSafely, 0L, delayMillis, TimeUnit.MILLISECONDS);
        LOG.info("Notification outbox dispatcher enabled: interval={}, batchSize={}, maxBatchesPerRun={}",
                settings.interval(), settings.batchSize(), settings.maxBatchesPerRun());
    }

    int runOnce() throws Exception {
        int total = 0;
        for (int batch = 0; batch < settings.maxBatchesPerRun(); batch++) {
            int dispatched = journal.dispatchPending(settings.batchSize());
            if (dispatched < 0 || dispatched > settings.batchSize()) {
                throw new IllegalStateException(
                        "Notification journal returned invalid dispatch count: " + dispatched);
            }
            total += dispatched;
            if (dispatched < settings.batchSize()) break;
        }
        return total;
    }

    private void runSafely() {
        try {
            int dispatched = runOnce();
            if (dispatched > 0) {
                LOG.debug("Dispatched {} notification outbox events", dispatched);
            }
        } catch (Exception e) {
            // Outbox rows are durable. Any failed transaction remains pending for the next scheduled attempt.
            LOG.warn("Notification outbox dispatch failed; the next scheduled run will retry", e);
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("Notification outbox dispatcher did not stop within 5 seconds");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while waiting for notification outbox dispatcher to stop");
        }
    }
}
