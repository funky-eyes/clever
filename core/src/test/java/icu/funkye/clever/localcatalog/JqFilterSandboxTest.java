package icu.funkye.clever.localcatalog;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JqFilterSandboxTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void executesFullJqAndRegexInAnIsolatedWorker() throws Exception {
        try (JqFilterSandbox sandbox =
                new JqFilterSandbox(new JqFilterSettings(Duration.ofSeconds(3), 2, 1024 * 1024), 1024 * 1024)) {
            var input = JSON.readTree("{\"data\":{\"items\":[{\"id\":1},{\"id\":2}]},\"name\":\"Alice\"}");
            assertThat(sandbox.apply(input, ".data.items[].id")).isEqualTo(JSON.readTree("[1,2]"));
            assertThat(sandbox.apply(input, ".name | test(\"^a\"; \"i\")")).isEqualTo(JSON.readTree("[true]"));
            assertThat(sandbox.apply(input, "$ ")).isEqualTo(input);
            assertThat(sandbox.apply(input, null)).isEqualTo(input);
        }
    }

    @Test
    void enforcesOutputLimitWithoutReturningPartialData() throws Exception {
        try (JqFilterSandbox sandbox =
                new JqFilterSandbox(new JqFilterSettings(Duration.ofSeconds(3), 1, 1024), 1024 * 1024)) {
            var input = JSON.createObjectNode().put("payload", "x".repeat(8192));
            assertThatThrownBy(() -> sandbox.apply(input, ".payload"))
                    .isInstanceOf(JqFilterSandbox.OutputLimitException.class)
                    .hasMessageContaining("configured limit");
            assertThat(sandbox.apply(JSON.readTree("{\"ok\":7}"), ".ok")).isEqualTo(JSON.readTree("[7]"));
        }
    }

    @Test
    void killsTimedOutWorkerAndRecoversWithReplacement() throws Exception {
        try (JqFilterSandbox sandbox =
                new JqFilterSandbox(new JqFilterSettings(Duration.ofMillis(300), 1, 1024 * 1024), 1024 * 1024)) {
            assertThat(sandbox.apply(JSON.readTree("{\"warm\":1}"), ".warm")).isEqualTo(JSON.readTree("[1]"));
            assertThatThrownBy(
                            () -> sandbox.apply(JSON.readTree("{}"), "reduce range(0; 1000000000) as $i (0; . + $i)"))
                    .isInstanceOf(JqFilterSandbox.TimeoutException.class);
            assertThat(sandbox.apply(JSON.readTree("{\"ok\":9}"), ".ok")).isEqualTo(JSON.readTree("[9]"));
        }
    }

    @Test
    void refusesToQueueWhenAllWorkersAreLeased() throws Exception {
        try (JqFilterSandbox sandbox =
                new JqFilterSandbox(new JqFilterSettings(Duration.ofSeconds(3), 1, 1024 * 1024), 1024 * 1024)) {
            sandbox.apply(JSON.readTree("{\"warm\":1}"), ".warm");
            CompletableFuture<Throwable> first = CompletableFuture.supplyAsync(() -> {
                try {
                    sandbox.apply(JSON.readTree("{}"), "reduce range(0; 1000000000) as $i (0; . + $i)");
                    return null;
                } catch (Throwable failure) {
                    return failure;
                }
            });
            awaitLeased(sandbox);
            assertThatThrownBy(() -> sandbox.apply(JSON.readTree("{}"), "."))
                    .isInstanceOf(JqFilterSandbox.BusyException.class);
            assertThat(first.get(5, TimeUnit.SECONDS)).isInstanceOf(JqFilterSandbox.TimeoutException.class);
        }
    }

    @Test
    void closeTerminatesAnActivelyLeasedWorkerProcess() throws Exception {
        Set<Long> baselineChildren = childPids();
        JqFilterSandbox sandbox =
                new JqFilterSandbox(new JqFilterSettings(Duration.ofSeconds(30), 1, 1024 * 1024), 1024 * 1024);
        try {
            sandbox.apply(JSON.readTree("{\"warm\":1}"), ".warm");
            ProcessHandle worker = newChildProcess(baselineChildren);
            CompletableFuture<Throwable> active = CompletableFuture.supplyAsync(() -> {
                try {
                    sandbox.apply(JSON.readTree("{}"), "reduce range(0; 1000000000000) as $i (0; . + $i)");
                    return null;
                } catch (Throwable failure) {
                    return failure;
                }
            });
            awaitLeased(sandbox);
            sandbox.close();

            assertThat(active.get(5, TimeUnit.SECONDS)).isInstanceOf(JqFilterSandbox.JqExecutionException.class);
            awaitDead(worker);
            assertThat(worker.isAlive()).isFalse();
            assertThatThrownBy(() -> sandbox.apply(JSON.readTree("{}"), "."))
                    .isInstanceOf(JqFilterSandbox.JqExecutionException.class)
                    .hasMessageContaining("closed");
        } finally {
            sandbox.close();
        }
    }

    private static Set<Long> childPids() {
        Set<Long> pids = new HashSet<>();
        ProcessHandle.current().children().filter(ProcessHandle::isAlive).forEach(process -> pids.add(process.pid()));
        return pids;
    }

    private static ProcessHandle newChildProcess(Set<Long> baseline) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var worker = ProcessHandle.current()
                    .children()
                    .filter(ProcessHandle::isAlive)
                    .filter(process -> !baseline.contains(process.pid()))
                    .findFirst();
            if (worker.isPresent()) return worker.get();
            Thread.sleep(10);
        }
        throw new AssertionError("jq worker child process not found");
    }

    private static void awaitLeased(JqFilterSandbox sandbox) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (sandbox.leasedWorkersForTesting() == 1) return;
            Thread.sleep(10);
        }
        throw new AssertionError("jq worker was never observed as leased");
    }

    private static void awaitDead(ProcessHandle worker) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (worker.isAlive() && System.nanoTime() < deadline) Thread.sleep(10);
    }
}
