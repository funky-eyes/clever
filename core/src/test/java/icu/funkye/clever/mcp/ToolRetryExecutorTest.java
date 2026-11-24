package icu.funkye.clever.mcp;

import icu.funkye.clever.plugins.ToolRetryDirective;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ToolRetryExecutorTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void genuinelyReinvokesAttemptAndSleepsBetweenFailures() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        var result = ToolRetryExecutor.execute(
                () -> {
                    int call = calls.incrementAndGet();
                    return JSON.createObjectNode().put("isError", call < 3).put("attempt", call);
                },
                (current, retries) -> current.path("isError").asBoolean()
                        ? ToolRetryDirective.retryAfter(100L << retries)
                        : ToolRetryDirective.none(),
                sleeps::add);

        assertThat(calls).hasValue(3);
        assertThat(sleeps).containsExactly(100L, 200L);
        assertThat(result.path("attempt").asInt()).isEqualTo(3);
    }

    @Test
    void neverRetriesSuccessfulResult() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var result = ToolRetryExecutor.execute(
                () -> {
                    calls.incrementAndGet();
                    return JSON.createObjectNode().put("isError", false);
                },
                (current, retries) -> ToolRetryDirective.none(),
                millis -> {
                    throw new AssertionError("sleep must not run");
                });
        assertThat(calls).hasValue(1);
        assertThat(result.path("isError").asBoolean()).isFalse();
    }
}
