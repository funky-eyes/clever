package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;

import java.sql.SQLException;
import java.util.List;

/** Local spend and token reservations with deferred, idempotent ledger writes. */
final class LlmLocalAccounting extends LlmAccountingStrategy {
    private final LlmPriceSnapshot prices;
    private final LlmBillingHealth health;
    private final LlmUsageWriteQueue queue;
    private final LlmLocalBudgetAdmission budgets;
    private final JdbcLlmUsageStore durable;
    private final LlmJdbcUsageEventConsumer jdbc;
    private final LlmUsageEventPublisher publisher;

    LlmLocalAccounting(
            JdbcLlmUsageStore durable,
            LlmUsageWriteQueue queue,
            LlmPriceSnapshot prices,
            LlmUsageEventPublisher supplied,
            LlmBillingHealth health) {
        this(durable, queue, prices, supplied, health, LlmEstimatedQuota.CHARGE);
    }

    LlmLocalAccounting(
            JdbcLlmUsageStore durable,
            LlmUsageWriteQueue queue,
            LlmPriceSnapshot prices,
            LlmUsageEventPublisher supplied,
            LlmBillingHealth health,
            LlmEstimatedQuota estimates) {
        super(new LlmLocalQuotaAdmission(false, estimates));
        this.prices = prices;
        this.health = health;
        this.queue = queue;
        this.budgets = new LlmLocalBudgetAdmission(health);
        this.durable = durable;
        this.jdbc = new LlmJdbcUsageEventConsumer(durable);
        this.publisher = supplied == null
                ? localPublisher(queue)
                : event -> {
                    try {
                        if (event instanceof LlmUsageEvent.AttemptCompleted attempt) budgets.writing(attempt.key());
                        if (supplied.publish(event)) return true;
                    } catch (RuntimeException unavailable) {
                        // A downstream publisher failure cannot invalidate an already returned inference.
                    }
                    queue.drop();
                    return false;
                };
    }

    private LlmUsageEventPublisher localPublisher(LlmUsageWriteQueue queue) {
        // Keep unsupported events out of otherwise valid batches. Both publishers
        // use the same request group, capacity and retry policy.
        var batches = queue.batchPublisher(this::deliver, this::deliverBatch);
        var individual = queue.publisher(this::deliver);
        return event -> (JdbcLlmUsageStore.batchable(event) ? batches : individual).publish(event);
    }

    LlmLocalBudgetAdmission budgets() {
        return budgets;
    }

    LlmUsageEventPublisher publisher() {
        return publisher;
    }

    @Override
    boolean metered(LlmAccountingAttempt attempt) {
        return !attempt.countOnly && attempt.route.kind() != LlmRoutingSignal.Kind.FUN_ASR;
    }

    @Override
    boolean reserve(LlmAccountingAttempt attempt, LlmRoutingSignal.Attempt route) {
        attempt.pricing = attempt.countOnly
                ? null
                : route != null && route.priceCaptured() ? route.selectedPrice() : prices.get(attempt.model);
        if (route == null || route.budgets() == null) return true;
        if (route.kind() != LlmRoutingSignal.Kind.FUN_ASR
                && (attempt.countOnly || route.kind() == LlmRoutingSignal.Kind.PASSTHROUGH)) return true;
        var snapshot = route.budgets();
        if (snapshot.teams().isEmpty()
                && snapshot.scoped().isEmpty()
                && snapshot.conditional().isEmpty()) return true;
        attempt.budgetChecked = budgets.begin(
                snapshot,
                attempt.key,
                attempt.credential,
                attempt.model,
                attempt.pricing,
                route.kind(),
                attempt.started,
                attempt.leaseMillis);
        return attempt.budgetChecked;
    }

    @Override
    void cancelLocal(LlmAccountingAttempt attempt) {
        if (attempt.budgetChecked) budgets.cancel(attempt.key);
        super.cancelLocal(attempt);
    }

    @Override
    boolean settle(
            LlmAccountingAttempt attempt,
            LlmStreamOutcome outcome,
            LlmUsageStore.Counts counts,
            Long audioMillis,
            long duration,
            Long first,
            boolean refundable,
            boolean audio,
            LlmUsageJournal journal) {
        if (attempt.budgetChecked)
            budgets.finish(attempt.key, counts, audioMillis, refundable, !attempt.countOnly, outcome);
        var event = attempt.event(outcome, counts, audioMillis, duration, first, refundable, audio);
        if (journal != null) return journal.publish(event);
        if (!publisher.publish(event) && !attempt.countOnly) {
            budgets.writing(attempt.key);
            health.failed();
        }
        return true;
    }

    private boolean deliverBatch(List<LlmUsageEvent> events) throws SQLException {
        boolean priced = false;
        for (var event : events) {
            if (event instanceof LlmUsageEvent.AttemptCompleted attempt) {
                budgets.writing(attempt.key());
                priced = true;
            }
        }
        try {
            if (!durable.recordBatch(events)) return false;
            if (priced) health.delivered();
            return true;
        } catch (SQLException | RuntimeException failure) {
            if (priced) health.failed();
            throw failure;
        }
    }

    private void deliver(LlmUsageEvent event) throws SQLException {
        if (!(event instanceof LlmUsageEvent.AttemptCompleted attempt) || attempt.countOnly()) {
            jdbc.accept(event, quotas.estimates);
            return;
        }
        try {
            write(attempt, quotas.estimates);
            if (attempt.pricing() != null
                    && attempt.pricing().price() != null
                    && (attempt.route() == null || attempt.route().kind() != LlmRoutingSignal.Kind.PASSTHROUGH))
                health.delivered();
        } catch (SQLException | RuntimeException failure) {
            health.failed();
            throw failure;
        }
    }

    void replay(LlmUsageEventCodec.Receipt receipt) throws SQLException {
        write(receipt.event(), receipt.estimates());
    }

    private void write(LlmUsageEvent.AttemptCompleted event, LlmEstimatedQuota estimates) throws SQLException {
        budgets.writing(event.key());
        jdbc.accept(event, estimates);
    }

    @Override
    boolean permitsUntracked() {
        return true;
    }

    @Override
    void dropped(boolean countOnly) {
        if (!countOnly) health.failed();
        queue.drop();
    }

    @Override
    boolean finishUntracked(
            LlmUsageStore.Key key,
            LlmStreamOutcome outcome,
            LlmUsageStore.Counts counts,
            Long audioMillis,
            long duration,
            Long first,
            boolean refundable,
            boolean audio) {
        quotas.finish(key, counts);
        budgets.finish(key, counts, audioMillis, refundable, false, outcome);
        return true;
    }
}
