package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Delivers opt-in budget threshold events from the shared store. */
public final class LlmBudgetNotifier implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(LlmBudgetNotifier.class);
    private static final String URL_KEY = "CLEVER_LLM_BUDGET_WEBHOOK_URL";
    private static final String BEARER_KEY = "CLEVER_LLM_BUDGET_WEBHOOK_BEARER";
    private static final Pattern BEARER = Pattern.compile("[A-Za-z0-9._~+/-]++=*+");
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "[::1]", "::1");
    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(3);
    private static final int RESPONSE_BYTES = 8 * 1024;
    private static final int MAX_DELIVERIES_PER_RUN = 4;
    private static final long LEASE_MILLIS = 60_000;

    private final LlmSpendStore store;
    private final ApacheLlmTransport http;
    private final UpstreamTargetPolicy targets;
    private final String endpoint;
    private final String bearer;
    private final AtomicBoolean started = new AtomicBoolean();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon(true).name("clever-llm-budget-notifier").factory());

    private LlmBudgetNotifier(
            LlmSpendStore store,
            ApacheLlmTransport http,
            UpstreamTargetPolicy targets,
            String endpoint,
            String bearer) {
        this.store = store;
        this.http = http;
        this.targets = targets;
        this.endpoint = endpoint;
        this.bearer = bearer;
    }

    public static LlmBudgetNotifier fromSystem(
            LlmSpendStore store, ApacheLlmTransport http, UpstreamTargetPolicy targets) {
        String endpoint = RuntimeSettings.getenv(URL_KEY);
        String bearer = RuntimeSettings.getenv(BEARER_KEY);
        return configured(store, http, targets, endpoint, bearer);
    }

    static LlmBudgetNotifier configured(
            LlmSpendStore store,
            ApacheLlmTransport http,
            UpstreamTargetPolicy targets,
            String endpoint,
            String bearer) {
        if (endpoint == null || endpoint.isBlank()) {
            if (bearer != null && !bearer.isBlank())
                throw new IllegalArgumentException("Budget webhook credentials require a destination");
            return null;
        }
        if (store == null) throw new IllegalStateException("LLM spend storage is unavailable");
        if (bearer != null
                && !bearer.isBlank()
                && (bearer.length() > 4096 || !BEARER.matcher(bearer).matches()))
            throw new IllegalArgumentException("Invalid budget webhook credential");
        return new LlmBudgetNotifier(
                store, http, targets, validatedEndpoint(endpoint), bearer == null || bearer.isBlank() ? null : bearer);
    }

    static String validatedEndpoint(String value) {
        if (value.length() > 2048) throw invalidEndpoint();
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw invalidEndpoint();
        }
        if (uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getFragment() != null
                || uri.getPort() == 0
                || uri.getPort() > 65535
                || !("https".equalsIgnoreCase(uri.getScheme())
                        || "http".equalsIgnoreCase(uri.getScheme()) && LOOPBACK.contains(uri.getHost())))
            throw invalidEndpoint();
        return uri.toASCIIString();
    }

    private static IllegalArgumentException invalidEndpoint() {
        return new IllegalArgumentException(
                "Budget webhook destination requires HTTPS or an explicitly allowed loopback");
    }

    public void start() {
        if (started.compareAndSet(false, true))
            scheduler.scheduleWithFixedDelay(this::dispatch, 0, 2, TimeUnit.SECONDS);
    }

    private void dispatch() {
        try {
            for (int count = 0;
                    count < MAX_DELIVERIES_PER_RUN && !Thread.currentThread().isInterrupted();
                    count++) {
                var eligible = store.claimPendingAlerts(1, LEASE_MILLIS);
                if (eligible.isEmpty()) return;
                var alert = eligible.getFirst();
                boolean delivered = deliver(alert);
                if (Thread.currentThread().isInterrupted()) return;
                store.completeAlert(alert.id(), alert.attempts(), delivered);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (SQLException | RuntimeException e) {
            LOG.warn("LLM budget notification dispatch will retry after an internal failure");
        }
    }

    private boolean deliver(LlmSpendStore.Alert alert) throws InterruptedException {
        long deadline = System.nanoTime() + DELIVERY_TIMEOUT.toNanos();
        try {
            var target = targets.validate(endpoint);
            var body = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("event", "llm.budget.threshold")
                    .put("id", alert.id())
                    .put("team_id", alert.team())
                    .put("scope", alert.scope().name().toLowerCase(Locale.ROOT))
                    .put("subject_id", alert.subject())
                    .put("threshold_percent", alert.thresholdPercent())
                    .put("period", alert.period().wireName())
                    .put("starts_at_ms", alert.startsAtMs())
                    .put("resets_at_ms", alert.resetsAtMs())
                    .put("currency", alert.currency().name())
                    .put("limit", alert.limit().toPlainString())
                    .put("charged", alert.charged().toPlainString())
                    .put("created_at_ms", alert.createdAtMs());
            var headers = bearer == null
                    ? Map.of("Idempotency-Key", alert.id())
                    : Map.of("Idempotency-Key", alert.id(), "Authorization", "Bearer " + bearer);
            var request = new ApacheLlmTransport.Request(target, headers, OpenAiChatJson.JSON.writeValueAsBytes(body));
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return false;
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            int status = http.send(request, Duration.ofNanos(remaining), RESPONSE_BYTES, RequestAbortSignal.NONE)
                    .statusCode();
            return status >= 200 && status < 300;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    @Override
    public void close() throws InterruptedException {
        scheduler.shutdownNow();
        scheduler.awaitTermination(DELIVERY_TIMEOUT.plusSeconds(1).toMillis(), TimeUnit.MILLISECONDS);
    }
}
