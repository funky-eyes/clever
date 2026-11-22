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

    @McpTool(name = "immediate", description = "Return immediately without simulated I/O")
    public String immediate() {
        return respond(0, immediate);
    }

    @McpTool(name = "sleep_1ms", description = "Simulate a one millisecond I/O wait")
    public String sleep1ms() {
        return respond(1, sleep1);
    }

    @McpTool(name = "sleep_5ms", description = "Simulate a five millisecond I/O wait")
    public String sleep5ms() {
        return respond(5, sleep5);
    }

    @McpTool(name = "sleep_10ms", description = "Simulate a ten millisecond I/O wait")
    public String sleep10ms() {
        return respond(10, sleep10);
    }

    Map<String, Long> invocations() {
        return Map.of("immediate", immediate.sum(), "sleep_1ms", sleep1.sum(),
                "sleep_5ms", sleep5.sum(), "sleep_10ms", sleep10.sum());
    }

    private static String respond(int delayMillis, LongAdder count) {
        count.increment();
        if (!Thread.currentThread().isVirtual()) {
            throw new IllegalStateException("Benchmark tool requires a virtual thread");
        }
        if (delayMillis > 0) {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Benchmark tool was interrupted", interrupted);
            }
        }
        return "ok";
    }
}
