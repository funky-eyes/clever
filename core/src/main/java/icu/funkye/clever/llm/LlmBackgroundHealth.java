package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static icu.funkye.clever.llm.LlmHealthStore.BackgroundOutcome.*;

/** Periodically checks explicitly configured model primaries without admitting caller requests. */
public final class LlmBackgroundHealth implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LlmBackgroundHealth.class);
    private static final String ENABLED = "CLEVER_LLM_BACKGROUND_HEALTH_ENABLED";
    private static final int MAX_BATCH = 4;
    private final LlmRegistry registry;
    private final LlmHealthStore health;
    private final OpenAiChatAdapter adapter;
    private final UpstreamTargetPolicy targets;
    private final AtomicBoolean started = new AtomicBoolean();
    private final ScheduledExecutorService coordinator = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
            .daemon(true)
            .name("clever-llm-background-health")
            .factory());
    private final java.util.concurrent.ExecutorService workers = Executors.newFixedThreadPool(
            MAX_BATCH,
            Thread.ofPlatform().daemon(true).name("clever-llm-health-probe-", 0).factory());

    LlmBackgroundHealth(
            LlmRegistry registry, LlmHealthStore health, OpenAiChatAdapter adapter, UpstreamTargetPolicy targets) {
        this.registry = registry;
        this.health = health;
        this.adapter = adapter;
        this.targets = targets;
    }

    public static LlmBackgroundHealth fromSystem(
            LlmRegistry registry, LlmCallerStore callers, OpenAiChatAdapter adapter, UpstreamTargetPolicy targets) {
        return fromSystem(registry, callers.healthStore(), adapter, targets);
    }

    /** Use the same health state for background probes and caller dispatch. */
    public static LlmBackgroundHealth fromSystem(
            LlmRegistry registry, LlmHealthStore health, OpenAiChatAdapter adapter, UpstreamTargetPolicy targets) {
        String value = RuntimeSettings.getenv(ENABLED);
        if (value == null || value.isBlank() || "false".equalsIgnoreCase(value)) return null;
        if (!"true".equalsIgnoreCase(value)) throw new IllegalArgumentException(ENABLED + " must be true or false");
        if (registry == null) throw new IllegalStateException("LLM model registry is unavailable");
        return new LlmBackgroundHealth(registry, health, adapter, targets);
    }

    public void start() {
        if (started.compareAndSet(false, true)) coordinator.scheduleWithFixedDelay(this::tick, 0, 1, TimeUnit.SECONDS);
    }

    void tick() {
        try {
            var batch = registry.dueBackgroundHealthTargets(MAX_BATCH).stream()
                    .<java.util.concurrent.Callable<Void>>map(route -> () -> {
                        check(route);
                        return null;
                    })
                    .toList();
            workers.invokeAll(batch);
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } catch (SQLException | RuntimeException unavailable) {
            if (!workers.isShutdown()) LOG.debug("LLM background health could not schedule probes");
        }
    }

    private void check(LlmRegistry.Route route) {
        var selected = route.health().target();
        LlmHealthStore.BackgroundPermit permit;
        try {
            permit = health.claimBackground(selected);
        } catch (SQLException unavailable) {
            LOG.debug("LLM background health could not claim a probe");
            return;
        }
        if (permit == null) return;
        var outcome = SKIPPED;
        Integer status = null;
        try {
            if (Thread.currentThread().isInterrupted()) return;
            var budget = Duration.ofSeconds(selected.policy().background().timeoutSeconds());
            var result = registry.dispatchCurrent(
                    route,
                    targets,
                    (model, wire, base, secret) ->
                            !Thread.currentThread().isInterrupted() && health.backgroundLeaseCurrent(permit)
                                    ? adapter.backgroundProbe(model, base, secret, budget)
                                    : null);
            if (result == null) return;
            status = result.status();
            outcome = result.valid() ? SUCCESS : status == 429 || status == 408 ? IGNORED : FAILURE;
        } catch (HttpTimeoutException timeout) {
            status = 408;
            outcome = IGNORED;
        } catch (IOException upstream) {
            outcome = FAILURE;
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } catch (Exception unavailable) {
            // Stale registration, invalid egress policy and storage outages are not provider observations.
            LOG.debug("LLM background health probe was skipped");
        } finally {
            try {
                health.observeBackground(permit, outcome, status);
            } catch (SQLException unavailable) {
                LOG.debug("LLM background health could not record a probe");
            }
        }
    }

    @Override
    public void close() throws InterruptedException {
        coordinator.shutdownNow();
        workers.shutdownNow();
        coordinator.awaitTermination(1, TimeUnit.SECONDS);
        workers.awaitTermination(1, TimeUnit.SECONDS);
    }
}
