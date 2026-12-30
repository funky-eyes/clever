package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmUsageStore;
import org.junit.jupiter.api.Test;

import java.sql.SQLTransientException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.Reservation.PRICED;
import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.Reservation.SHARED;
import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.Reservation.UNPRICED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresLlmBudgetGuardTest {
    private static final LlmUsageStore.Key FIRST = new LlmUsageStore.Key("request", 1);
    private static final LlmUsageStore.Key SECOND = new LlmUsageStore.Key("request", 2);
    private static final LlmRegistry.Model HOT = model("hot");
    private static final LlmRegistry.Model OTHER = model("other");

    private static LlmRegistry.Model model(String team) {
        return new LlmRegistry.Model("id", team, "alias", "provider", "wire", true, 1);
    }

    @Test
    void pricesAreScopedToTheWireModelAndOnlyCommonBudgetsQueue() throws Exception {
        var guard = new PostgresLlmBudgetGuard();
        assertThat(guard.admission("hot")).isNull();
        assertThat(guard.settlement(FIRST)).isNull();
        guard.remember(HOT, FIRST, PRICED);
        assertThat(guard.priced(FIRST)).isTrue();
        assertThat(guard.priced(SECOND)).isFalse();
        assertThat(guard.priced("hot", "provider", "wire")).isTrue();
        assertThat(guard.priced("hot", "provider", "alias")).isFalse();
        assertThat(guard.priced("hot", "different", "wire")).isFalse();
        assertThat(guard.priced("other", "provider", "wire")).isFalse();
        assertThat(guard.admission("hot")).isNull();
        assertThat(guard.settlement(FIRST)).isNull();
        guard.forget(FIRST);
        assertThat(guard.priced(FIRST)).isFalse();
        assertThat(guard.priced("hot", "provider", "wire")).isTrue();
        guard.remember(HOT, SECOND, SHARED);
        guard.remember(HOT, FIRST, UNPRICED);
        assertThat(guard.admission("hot")).isNull();
        assertThat(guard.priced("hot", "provider", "wire")).isFalse();
        assertThat(guard.priced(FIRST)).isFalse();
        // A previous committed attempt retains its own accounting path across a policy edit.
        assertThat(guard.priced(SECOND)).isTrue();
        assertThat(guard.settlement(SECOND)).isNull();
    }

    @Test
    void evictionAndMonotonicExpiryFallBackToTheDatabase() throws Exception {
        var clock = new AtomicLong(Long.MAX_VALUE);
        var guard = new PostgresLlmBudgetGuard(1, 0, clock::get);
        guard.remember(HOT, FIRST, SHARED);
        guard.remember(OTHER, SECOND, SHARED);
        assertThat(guard.admission("hot")).isNull();
        assertThat(guard.priced("hot", "provider", "wire")).isFalse();
        assertThat(guard.priced(FIRST)).isFalse();
        assertThat(guard.priced(SECOND)).isTrue();
        clock.addAndGet(TimeUnit.HOURS.toNanos(3));
        assertThat(guard.admission("other")).isNull();
        assertThat(guard.settlement(SECOND)).isNull();
        assertThat(guard.priced(SECOND)).isFalse();
        assertThat(guard.priced("other", "provider", "wire")).isFalse();
        guard.remember(HOT, FIRST, SHARED);
        assertThat(guard.priced(FIRST)).isTrue();
    }

    @Test
    void admissionAndSettlementShareTwoSlotsWithoutHoldingAnySlotDuringInference() throws Exception {
        var guard = new PostgresLlmBudgetGuard(8, 0, System::nanoTime);
        guard.remember(HOT, FIRST, SHARED);
        guard.remember(OTHER, SECOND, SHARED);
        try (var first = guard.admission("hot");
                var second = guard.settlement(FIRST)) {
            assertThat(first).isNotNull();
            assertThat(second).isNotNull();
            // Publishing new information about this same team must not replace its semaphore.
            guard.remember(HOT, new LlmUsageStore.Key("later", 1), SHARED);
            assertThatThrownBy(() -> guard.admission("hot")).isInstanceOf(SQLTransientException.class);
            // A committed hold must still be settled by JDBC when the local scheduling wait expires.
            assertThat(guard.settlement(FIRST)).isNull();
            try (var other = guard.admission("other")) {
                assertThat(other).isNotNull();
            }
        }
        try (var fresh = guard.settlement(FIRST);
                var next = guard.admission("hot")) {
            assertThat(fresh).isNotNull();
            assertThat(next).isNotNull();
        }
    }

    @Test
    void longStreamsKeepTheirOwnChargeHintButRejoinOnlyTheCurrentTeamQueue() throws Exception {
        var clock = new AtomicLong();
        var guard = new PostgresLlmBudgetGuard(8, 0, clock::get);
        guard.remember(HOT, FIRST, SHARED);
        clock.addAndGet(TimeUnit.SECONDS.toNanos(11));
        assertThat(guard.admission("hot")).isNull();
        assertThat(guard.priced("hot", "provider", "wire")).isFalse();
        clock.addAndGet(TimeUnit.HOURS.toNanos(1));
        assertThat(guard.priced(FIRST)).isTrue();
        guard.remember(HOT, SECOND, SHARED);
        try (var reserved = guard.admission("hot");
                var older = guard.settlement(FIRST)) {
            assertThat(older).isNotNull();
            assertThatThrownBy(() -> guard.admission("hot")).isInstanceOf(SQLTransientException.class);
            // Once the next admission observes no common policy, independent work bypasses the old queue.
            guard.remember(HOT, new LlmUsageStore.Key("later", 1), PRICED);
            assertThat(guard.admission("hot")).isNull();
            assertThat(guard.settlement(SECOND)).isNull();
            assertThat(guard.priced(SECOND)).isTrue();
        }
    }

    @Test
    void anExpiredHintKeepsItsBusyQueueUntilTheLastOperationLeaves() throws Exception {
        var clock = new AtomicLong();
        var guard = new PostgresLlmBudgetGuard(2, 0, clock::get);
        guard.remember(HOT, FIRST, SHARED);
        try (var first = guard.admission("hot")) {
            try (var second = guard.settlement(FIRST)) {
                clock.set(TimeUnit.SECONDS.toNanos(10));
                assertThat(guard.priced("hot", "provider", "wire")).isFalse();
                assertThatThrownBy(() -> guard.admission("hot")).isInstanceOf(SQLTransientException.class);
                // Settlement still falls back to JDBC on timeout, even with an expired team hint.
                assertThat(guard.settlement(FIRST)).isNull();
                guard.remember(OTHER, SECOND, SHARED);
                assertThatThrownBy(() -> guard.admission("hot")).isInstanceOf(SQLTransientException.class);
            }
            try (var settlement = guard.settlement(FIRST)) {
                assertThat(settlement).isNotNull();
                assertThatThrownBy(() -> guard.admission("hot")).isInstanceOf(SQLTransientException.class);
            }
        }
        assertThat(guard.admission("hot")).isNull();
        assertThat(guard.settlement(FIRST)).isNull();
        assertThat(guard.priced(FIRST)).isTrue();
    }

    @Test
    void aFullGuardDoesNotCreateAnotherQueueOrDisplaceAnActiveTeam() throws Exception {
        var clock = new AtomicLong();
        var guard = new PostgresLlmBudgetGuard(1, 0, clock::get);
        guard.remember(HOT, FIRST, SHARED);
        try (var first = guard.admission("hot");
                var second = guard.admission("hot")) {
            clock.addAndGet(TimeUnit.SECONDS.toNanos(11));
            guard.remember(OTHER, SECOND, SHARED);
            assertThat(guard.admission("other")).isNull();
            assertThatThrownBy(() -> guard.admission("hot")).isInstanceOf(SQLTransientException.class);
            guard.remember(HOT, FIRST, SHARED);
            assertThatThrownBy(() -> guard.admission("hot")).isInstanceOf(SQLTransientException.class);
        }
        try (var refreshed = guard.admission("hot")) {
            assertThat(refreshed).isNotNull();
        }
        guard.remember(OTHER, SECOND, SHARED);
        assertThat(guard.admission("hot")).isNull();
        try (var other = guard.admission("other")) {
            assertThat(other).isNotNull();
        }
    }

    @Test
    void anInterruptedWaiterLeavesSettlementAheadOfLaterAdmissions() throws Exception {
        var guard = new PostgresLlmBudgetGuard();
        guard.remember(HOT, FIRST, SHARED);
        var order = new ConcurrentLinkedQueue<String>();
        var cancel = new FutureTask<>(() -> {
            assertThatThrownBy(() -> guard.admission("hot"))
                    .isInstanceOf(SQLTransientException.class)
                    .hasCauseInstanceOf(InterruptedException.class);
            return Thread.currentThread().isInterrupted();
        });
        var settle = new FutureTask<>(() -> {
            try (var slot = guard.settlement(FIRST)) {
                return order.add("settlement");
            }
        });
        var later = new FutureTask<>(() -> {
            try (var slot = guard.admission("hot")) {
                return order.add("admission");
            }
        });
        try (var first = guard.admission("hot")) {
            try (var second = guard.admission("hot")) {
                var interrupted = queued(cancel);
                queued(settle);
                queued(later);
                interrupted.interrupt();
                assertThat(cancel.get(3, TimeUnit.SECONDS)).isTrue();
                assertThat(order).isEmpty();
            }
            assertThat(settle.get(3, TimeUnit.SECONDS)).isTrue();
            assertThat(later.get(3, TimeUnit.SECONDS)).isTrue();
            assertThat(order).containsExactly("settlement", "admission");
        }
    }

    private static Thread queued(FutureTask<Boolean> task) throws InterruptedException {
        Thread thread = Thread.ofVirtual().start(task);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (thread.isAlive() && thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline)
            Thread.sleep(1);
        assertThat(thread.getState()).isEqualTo(Thread.State.TIMED_WAITING);
        return thread;
    }
}
