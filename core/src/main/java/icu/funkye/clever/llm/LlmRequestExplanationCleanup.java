package icu.funkye.clever.llm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Purges expired request explanation metadata independently of usage accounting. */
public final class LlmRequestExplanationCleanup implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LlmRequestExplanationCleanup.class);
    private static final int MAX_BATCHES = 10;
    private final LlmUsageStore store;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
            .daemon(true)
            .name("clever-llm-explanation-cleanup")
            .factory());

    public LlmRequestExplanationCleanup(LlmUsageStore store) {
        this.store = store;
    }

    public void start() {
        worker.scheduleWithFixedDelay(this::purge, 5, 5, TimeUnit.SECONDS);
    }

    private void purge() {
        try {
            for (int i = 0; i < MAX_BATCHES && !Thread.currentThread().isInterrupted(); i++) {
                if (store.purgeExpiredExplanations() == 0) return;
            }
        } catch (SQLException | RuntimeException e) {
            LOG.warn("Expired LLM routing explanations could not be purged");
        }
    }

    @Override
    public void close() throws InterruptedException {
        worker.shutdownNow();
        worker.awaitTermination(5, TimeUnit.SECONDS);
    }
}
