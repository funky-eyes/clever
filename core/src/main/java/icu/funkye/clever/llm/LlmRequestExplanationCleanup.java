package icu.funkye.clever.llm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Purges expired LLM metadata and shared Chat responses on a background worker. */
public final class LlmRequestExplanationCleanup implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LlmRequestExplanationCleanup.class);
    private static final int MAX_BATCHES = 10;
    private final LlmUsageStore store;
    private final LlmJdbcChatCache chatCache;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
            .daemon(true)
            .name("clever-llm-explanation-cleanup")
            .factory());

    public LlmRequestExplanationCleanup(LlmUsageStore store) {
        this(store, null);
    }

    public LlmRequestExplanationCleanup(LlmUsageStore store, LlmJdbcChatCache chatCache) {
        this.store = store;
        this.chatCache = chatCache;
    }

    public void start() {
        worker.scheduleWithFixedDelay(this::purge, 5, 5, TimeUnit.SECONDS);
        if (chatCache != null) worker.scheduleWithFixedDelay(this::purgeCache, 60, 60, TimeUnit.SECONDS);
    }

    private void purgeCache() {
        try {
            chatCache.purgeExpired();
        } catch (SQLException | RuntimeException e) {
            LOG.warn("Expired LLM Chat cache rows could not be purged");
        }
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
