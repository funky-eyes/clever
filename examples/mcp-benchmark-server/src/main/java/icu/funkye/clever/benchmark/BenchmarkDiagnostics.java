package icu.funkye.clever.benchmark;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
class BenchmarkDiagnostics {
    private final BenchmarkTools tools;
    private final BenchmarkHttpTiming httpTiming;

    BenchmarkDiagnostics(BenchmarkTools tools, BenchmarkHttpTiming httpTiming) {
        this.tools = tools;
        this.httpTiming = httpTiming;
    }

    @GetMapping("/benchmark/invocations")
    Map<String, Long> invocations() {
        return tools.invocations();
    }

    @GetMapping("/benchmark/tool-duration-nanos")
    Map<String, Long> toolDurationNanos() {
        return tools.toolDurationNanos();
    }

    @GetMapping("/benchmark/http-dispatch")
    Map<String, Long> httpDispatch() {
        return httpTiming.totals();
    }
}
