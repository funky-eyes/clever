package icu.funkye.clever.benchmark;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
class BenchmarkDiagnostics {
    private final BenchmarkTools tools;

    BenchmarkDiagnostics(BenchmarkTools tools) {
        this.tools = tools;
    }

    @GetMapping("/benchmark/invocations")
    Map<String, Long> invocations() {
        return tools.invocations();
    }
}
