package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class LlmUsageWriteQueueTest {
    @Test
    void terminationRunsShutdownHookAndDrainsQueuedWrites(@TempDir Path directory) throws Exception {
        var result = directory.resolve("drained.txt");
        var output = directory.resolve("child.log");
        var process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        ShutdownFixture.class.getName(),
                        result.toString())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (process.isAlive()
                    && System.nanoTime() < deadline
                    && (!Files.exists(output) || !Files.readString(output).contains("QUEUE_READY"))) Thread.sleep(25);
            assertThat(Files.readString(output)).contains("QUEUE_READY");
            process.destroy();
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(Files.readString(result)).isEqualTo("first\nsecond\n");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    public static final class ShutdownFixture {
        public static void main(String[] args) throws Exception {
            var release = new CountDownLatch(1);
            var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 4, Duration.ofSeconds(5));
            var path = Path.of(args[0]);
            queue.submit(() -> {
                try {
                    release.await();
                    Files.writeString(path, "first\n", StandardCharsets.UTF_8);
                } catch (Exception failure) {
                    throw new java.sql.SQLException(failure);
                }
            });
            queue.submit(() -> {
                try {
                    Files.writeString(
                            path, "second\n", StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
                } catch (Exception failure) {
                    throw new java.sql.SQLException(failure);
                }
            });
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                release.countDown();
                try {
                    queue.close();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }));
            System.out.println("QUEUE_READY");
            System.out.flush();
            Thread.sleep(Duration.ofMinutes(1));
        }
    }

    @Test
    void retriesInOrderAndDrainsOnClose() throws Exception {
        var online = new AtomicBoolean();
        var calls = new CountDownLatch(1);
        var values = new ArrayList<Integer>();
        var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 4, Duration.ofSeconds(3));
        queue.submit(() -> {
            calls.countDown();
            if (!online.get()) throw new SQLTransientConnectionException("offline");
            values.add(1);
        });
        queue.submit(() -> values.add(2));
        assertThat(calls.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(values).isEmpty();
        online.set(true);
        queue.close();
        assertThat(values).isEqualTo(List.of(1, 2));
    }

    @Test
    void preservesQueuedEventsWhenFull() throws Exception {
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 1, Duration.ofSeconds(2));
        assertThat(queue.submit(() -> {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }))
                .isTrue();
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(queue.submit(() -> {})).isFalse();
        release.countDown();
        queue.close();
    }
}
