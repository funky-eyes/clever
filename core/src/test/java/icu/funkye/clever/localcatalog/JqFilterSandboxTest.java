package icu.funkye.clever.localcatalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class JqFilterSandboxTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void executesFullJqAndRegexInAnIsolatedWorker() throws Exception {
        try (JqFilterSandbox sandbox = new JqFilterSandbox(new JqFilterSettings(Duration.ofSeconds(3), 2, 1024 * 1024), 1024 * 1024)) {
            var input = JSON.readTree("{\"data\":{\"items\":[{\"id\":1},{\"id\":2}]},\"name\":\"Alice\"}");
            assertThat(sandbox.apply(input, ".data.items[].id")).isEqualTo(JSON.readTree("[1,2]"));
            assertThat(sandbox.apply(input, ".name | test(\"^a\"; \"i\")")).isEqualTo(JSON.readTree("[true]"));
            assertThat(sandbox.apply(input, "$ ")).isEqualTo(input);
            assertThat(sandbox.apply(input, null)).isEqualTo(input);
        }
    }

    @Test
    void enforcesOutputLimitWithoutReturningPartialData() throws Exception {
        try (JqFilterSandbox sandbox = new JqFilterSandbox(new JqFilterSettings(Duration.ofSeconds(3), 1, 1024), 1024 * 1024)) {
            var input = JSON.createObjectNode().put("payload", "x".repeat(8192));
            assertThatThrownBy(() -> sandbox.apply(input, ".payload"))
                    .isInstanceOf(JqFilterSandbox.OutputLimitException.class)
                    .hasMessageContaining("configured limit");
            assertThat(sandbox.apply(JSON.readTree("{\"ok\":7}"), ".ok")).isEqualTo(JSON.readTree("[7]"));
        }
    }

    @Test
    void killsTimedOutWorkerAndRecoversWithReplacement() throws Exception {
        try (JqFilterSandbox sandbox = new JqFilterSandbox(new JqFilterSettings(Duration.ofMillis(1500), 1, 1024 * 1024), 1024 * 1024)) {
            assertThat(sandbox.apply(JSON.readTree("{\"warm\":1}"), ".warm")).isEqualTo(JSON.readTree("[1]"));
            assertThatThrownBy(() -> sandbox.apply(JSON.readTree("{}"),
                    "reduce range(0; 1000000000) as $i (0; . + $i)"))
                    .isInstanceOf(JqFilterSandbox.TimeoutException.class);
            assertThat(sandbox.apply(JSON.readTree("{\"ok\":9}"), ".ok")).isEqualTo(JSON.readTree("[9]"));
        }
    }

    @Test
    void refusesToQueueWhenAllWorkersAreLeased() throws Exception {
        try (JqFilterSandbox sandbox = new JqFilterSandbox(new JqFilterSettings(Duration.ofSeconds(3), 1, 1024 * 1024), 1024 * 1024)) {
            sandbox.apply(JSON.readTree("{\"warm\":1}"), ".warm");
            CompletableFuture<Throwable> first = CompletableFuture.supplyAsync(() -> {
                try {
                    sandbox.apply(JSON.readTree("{}"), "reduce range(0; 1000000000) as $i (0; . + $i)");
                    return null;
                } catch (Throwable failure) { return failure; }
            });
            Thread.sleep(100);
            assertThatThrownBy(() -> sandbox.apply(JSON.readTree("{}"), "."))
                    .isInstanceOf(JqFilterSandbox.BusyException.class);
            assertThat(first.get(5, TimeUnit.SECONDS)).isInstanceOf(JqFilterSandbox.TimeoutException.class);
        }
    }
}
