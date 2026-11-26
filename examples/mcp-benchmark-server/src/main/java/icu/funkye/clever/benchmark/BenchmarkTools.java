package icu.funkye.clever.benchmark;

import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

@Component
public class BenchmarkTools {
    private final LongAdder immediate = new LongAdder();
    private final LongAdder sleep1 = new LongAdder();
    private final LongAdder sleep5 = new LongAdder();
    private final LongAdder sleep10 = new LongAdder();
    private final LongAdder immediateNanos = new LongAdder();
    private final LongAdder sleep1Nanos = new LongAdder();
    private final LongAdder sleep5Nanos = new LongAdder();
    private final LongAdder sleep10Nanos = new LongAdder();

    @McpTool(name = "immediate", description = "Return immediately without simulated I/O")
    public String immediate() {
        return respond(0, immediate, immediateNanos);
    }

    @McpTool(name = "sleep_1ms", description = "Simulate a one millisecond I/O wait")
    public String sleep1ms() {
        return respond(1, sleep1, sleep1Nanos);
    }

    @McpTool(name = "sleep_5ms", description = "Simulate a five millisecond I/O wait")
    public String sleep5ms() {
        return respond(5, sleep5, sleep5Nanos);
    }

    @McpTool(name = "sleep_10ms", description = "Simulate a ten millisecond I/O wait")
    public String sleep10ms() {
        return respond(10, sleep10, sleep10Nanos);
    }

    Map<String, Long> invocations() {
        return Map.of(
                "immediate",
                immediate.sum(),
                "sleep_1ms",
                sleep1.sum(),
                "sleep_5ms",
                sleep5.sum(),
                "sleep_10ms",
                sleep10.sum());
    }

    Map<String, Long> toolDurationNanos() {
        return Map.of(
                "immediate",
                immediateNanos.sum(),
                "sleep_1ms",
                sleep1Nanos.sum(),
                "sleep_5ms",
                sleep5Nanos.sum(),
                "sleep_10ms",
                sleep10Nanos.sum());
    }

    private static String respond(int delayMillis, LongAdder count, LongAdder durationNanos) {
        long started = System.nanoTime();
        try {
            count.increment();
            if (!Thread.currentThread().isVirtual()) {
                throw new IllegalStateException("Benchmark tool requires a virtual thread");
            }
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException interrupted) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "examples/mcp-benchmark-server/src/main/java/icu/funkye/clever/benchmark/BenchmarkTools.java:60",
                            interrupted);
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Benchmark tool was interrupted", interrupted);
                }
            }
            return "ok";
        } finally {
            durationNanos.add(Math.max(0, System.nanoTime() - started));
        }
    }
}
