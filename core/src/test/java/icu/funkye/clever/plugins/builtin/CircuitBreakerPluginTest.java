package icu.funkye.clever.plugins.builtin;

import icu.funkye.clever.governance.ToolCircuitBreakerStore;
import icu.funkye.clever.plugins.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class CircuitBreakerPluginTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void boundConfigBlocksWhenStoreOpens() throws Exception {
        FakeStore store = new FakeStore();
        CircuitBreakerPlugin p = new CircuitBreakerPlugin(store);
        var cfg = JSON.readTree("{\"consecutive_failure_threshold\":2}");
        assertThat(p.validateToolBindingConfig(cfg)).isEmpty();
        var ctx = new ToolPreInvokeContext(
                "search",
                JSON.createObjectNode(),
                "u",
                "session",
                java.util.Set.of(),
                java.util.Set.of("t"),
                "s",
                "model",
                "t");
        assertThat(p.onToolPreInvoke(ctx, cfg).allowed()).isTrue();
        store.open = true;
        assertThat(p.onToolPreInvoke(ctx, cfg).allowed()).isFalse();
    }

    private static final class FakeStore implements ToolCircuitBreakerStore {
        boolean open;
        AtomicInteger records = new AtomicInteger();

        public Permit acquire(String k, Policy p, long n) {
            return open ? new Permit(false, State.OPEN, n + 1000) : new Permit(true, State.CLOSED, 0);
        }

        public Snapshot record(String k, Policy p, long n, boolean s) {
            records.incrementAndGet();
            return new Snapshot(State.CLOSED, 1, s ? 0 : 1, s ? 0 : 1, 0, 0);
        }

        public Snapshot snapshot(String k, Policy p, long n) {
            return new Snapshot(State.CLOSED, 0, 0, 0, 0, 0);
        }
    }
}
