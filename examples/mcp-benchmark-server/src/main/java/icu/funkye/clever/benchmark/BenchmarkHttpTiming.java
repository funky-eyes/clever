package icu.funkye.clever.benchmark;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/** Measures the servlet dispatch interval only, not transport completion. */
@Component
class BenchmarkHttpTiming extends OncePerRequestFilter {
    private final LongAdder count = new LongAdder();
    private final LongAdder nanos = new LongAdder();
    private final LongAdder asynchronous = new LongAdder();

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!"POST".equals(request.getMethod()) || !"/mcp".equals(request.getRequestURI())) {
            chain.doFilter(request, response);
            return;
        }
        long started = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            if (request.isAsyncStarted()) asynchronous.increment();
            nanos.add(Math.max(0, System.nanoTime() - started));
            count.increment();
        }
    }

    Map<String, Long> totals() {
        return Map.of("count", count.sum(), "duration_nanos", nanos.sum(), "async_started", asynchronous.sum());
    }
}
