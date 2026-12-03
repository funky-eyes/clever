package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Background-refreshed immutable prices used to quote an attempt at dispatch time. */
public final class LlmPriceSnapshot implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LlmPriceSnapshot.class);
    private final JdbcLlmUsageStore durable;
    private final java.util.concurrent.ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon(true).name("clever-llm-price-snapshot").factory());
    private volatile Map<JdbcLlmUsageStore.PriceKey, LlmSpendStore.Pricing> prices = Map.of();

    public LlmPriceSnapshot(JdbcLlmUsageStore durable) throws SQLException {
        this.durable = durable;
        prices = durable.loadPrices();
        worker.scheduleWithFixedDelay(this::refresh, 2, 2, TimeUnit.SECONDS);
    }

    public LlmSpendStore.Pricing get(LlmRegistry.Model model) {
        return prices.get(
                new JdbcLlmUsageStore.PriceKey(model.providerId(), StableKeyHash.sha256(model.providerModel())));
    }

    private void refresh() {
        try {
            prices = durable.loadPrices();
        } catch (SQLException | RuntimeException failure) {
            LOG.warn("LLM price snapshot refresh failed");
        }
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }
}
