package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.Principal;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Fixed budgets and clock-scoped expiration enforcement without starting a background thread. */
class DirectProxyMrtrCleanupServiceTest {
    @Test
    void removesOnlyExpiredRowsInBoundedBatches() throws Exception {
        AtomicLong now = new AtomicLong(123_456);
        AtomicInteger calls = new AtomicInteger();
        DirectProxyMrtrStore store = new DirectProxyMrtrStore() {
            @Override
            public DirectProxyMrtrBinding create(DirectProxyMrtrBinding binding) {
                throw new AssertionError("Cleanup must never create a continuation");
            }

            @Override
            public Optional<DirectProxyMrtrBinding> consumeOnce(
                    String id,
                    Principal principal,
                    String gatewayId,
                    long version,
                    String toolName,
                    String argumentsFingerprint,
                    long at) {
                throw new AssertionError("Cleanup must never consume an active continuation");
            }

            @Override
            public int deleteExpired(long at, int batch) {
                assertThat(at).isEqualTo(now.get());
                assertThat(batch).isEqualTo(128);
                return switch (calls.getAndIncrement()) {
                    case 0, 1, 2, 3 -> 128;
                    default -> throw new AssertionError("Unbounded cleanup query");
                };
            }
        };
        try (DirectProxyMrtrCleanupService cleanup = new DirectProxyMrtrCleanupService(store, now::get)) {
            assertThat(cleanup.runOnce()).isEqualTo(512);
            assertThat(calls).hasValue(4);
        }
    }

    @Test
    void stopsWhenBatchIsShortAndRejectsBrokenStorageCounts() throws Exception {
        AtomicInteger invoked = new AtomicInteger();
        DirectProxyMrtrStore store = new DirectProxyMrtrStore() {
            @Override
            public DirectProxyMrtrBinding create(DirectProxyMrtrBinding binding) {
                throw new AssertionError();
            }

            @Override
            public Optional<DirectProxyMrtrBinding> consumeOnce(
                    String id,
                    Principal principal,
                    String gatewayId,
                    long version,
                    String toolName,
                    String argumentsFingerprint,
                    long at) {
                throw new AssertionError();
            }

            @Override
            public int deleteExpired(long at, int batch) {
                int count = invoked.getAndIncrement();
                return count == 0 ? 2 : 129;
            }
        };
        try (DirectProxyMrtrCleanupService cleanup = new DirectProxyMrtrCleanupService(store, () -> 1_000)) {
            assertThat(cleanup.runOnce()).isEqualTo(2);
            assertThatThrownBy(cleanup::runOnce)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("invalid cleanup count");
            assertThat(invoked).hasValue(2);
        }
    }
}
