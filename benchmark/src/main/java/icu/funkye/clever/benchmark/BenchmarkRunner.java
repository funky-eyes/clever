package icu.funkye.clever.benchmark;

import com.sun.management.OperatingSystemMXBean;

import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPOutputStream;

final class BenchmarkRunner {
    private BenchmarkRunner() {}

    @FunctionalInterface
    interface Operation {
        /** Returns null on success, or a bounded error category. */
        String execute(int worker, int requestId) throws InterruptedException;
    }

    record Latency(double mean, double p50, double p95, double p99, double p999) {
        static Latency read(long[] values) {
            if (values.length == 0) return null;
            Arrays.sort(values);
            return new Latency(
                    Arrays.stream(values).average().orElseThrow() / 1_000_000,
                    percentile(values, .5),
                    percentile(values, .95),
                    percentile(values, .99),
                    percentile(values, .999));
        }

        private static double percentile(long[] values, double fraction) {
            return values[(int) Math.ceil(values.length * fraction) - 1] / 1_000_000.0;
        }
    }

    record Phase(Instant started, long elapsedNanos, long cpuNanos, long[] samples, Map<String, Integer> errors) {
        Map<String, Object> summary() {
            long[] passed = Arrays.stream(samples).filter(nanos -> nanos > 0).toArray();
            long[] failed = Arrays.stream(samples)
                    .filter(nanos -> nanos < 0)
                    .map(nanos -> -nanos)
                    .toArray();
            double elapsedSeconds = elapsedNanos / 1_000_000_000.0;
            Map<String, Object> summary = new java.util.LinkedHashMap<>();
            summary.put("started_utc", started.toString());
            summary.put("ended_utc", started.plusNanos(elapsedNanos).toString());
            summary.put("elapsed_seconds", elapsedSeconds);
            summary.put("successes", passed.length);
            summary.put("errors", failed.length);
            summary.put("error_kinds", errors);
            summary.put("successful_requests_per_second", passed.length / elapsedSeconds);
            summary.put("client_cpu_cores_mean", cpuNanos < 0 ? null : (double) cpuNanos / elapsedNanos);
            summary.put("latency_ms", Latency.read(passed));
            summary.put("failed_latency_ms", Latency.read(failed));
            return summary;
        }

        Map<String, Object> saveSamples(Path path) throws IOException {
            MessageDigest sha256;
            try {
                sha256 = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
            try (var output = new DataOutputStream(new GZIPOutputStream(new DigestOutputStream(
                    Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), sha256)))) {
                for (long sample : samples) output.writeLong(Long.reverseBytes(sample));
            }
            return Map.of(
                    "format",
                    "gzip-signed-int64-little-endian-nanoseconds-by-request-id",
                    "sha256",
                    HexFormat.of().formatHex(sha256.digest()));
        }
    }

    static Phase run(Operation operation, int count, int concurrency, int phaseTimeoutSeconds, boolean warmup)
            throws Exception {
        int workers = Math.min(count, concurrency);
        long[] samples = new long[count];
        var ready = new CountDownLatch(workers);
        var start = new CountDownLatch(1);
        var failed = new AtomicBoolean();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<Future<Map<String, Integer>>>(workers);
            for (int worker = 0; worker < workers; worker++) {
                int index = worker;
                tasks.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    Map<String, Integer> errors = new HashMap<>();
                    for (int offset = index; offset < count; offset += workers) {
                        if (Thread.currentThread().isInterrupted() || (warmup && failed.get())) break;
                        long begin = System.nanoTime();
                        String kind = operation.execute(index, offset + 1);
                        long elapsed = Math.max(1, System.nanoTime() - begin);
                        samples[offset] = kind == null ? elapsed : -elapsed;
                        if (kind != null) {
                            errors.merge(kind, 1, Integer::sum);
                            failed.set(true);
                        }
                    }
                    return errors;
                }));
            }
            try {
                ready.await();
                Instant wall = Instant.now();
                long cpuBefore = processCpuNanos();
                long began = System.nanoTime();
                long deadline = began + TimeUnit.SECONDS.toNanos(phaseTimeoutSeconds);
                start.countDown();

                Map<String, Integer> errors = new HashMap<>();
                for (var task : tasks) {
                    long remaining = deadline - System.nanoTime();
                    task.get(Math.max(remaining, 0), TimeUnit.NANOSECONDS)
                            .forEach((kind, total) -> errors.merge(kind, total, Integer::sum));
                }
                long elapsed = Math.max(1, System.nanoTime() - began);
                long cpuAfter = processCpuNanos();
                return new Phase(
                        wall, elapsed, cpuBefore < 0 || cpuAfter < 0 ? -1 : cpuAfter - cpuBefore, samples, errors);
            } catch (TimeoutException timeout) {
                throw new TimeoutException("Benchmark phase timed out");
            } finally {
                tasks.forEach(task -> task.cancel(true));
            }
        }
    }

    private static long processCpuNanos() {
        return ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean bean
                ? bean.getProcessCpuTime()
                : -1;
    }
}
