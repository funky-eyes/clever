package icu.funkye.clever.audit;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class AsyncDataPlaneAuditTest {
    @Test
    void boundedQueueNeverRunsStorageOnCallerAndCountsDrops() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var records = new CopyOnWriteArrayList<AuditRecord>();
        var writerThread = new AtomicReference<Thread>();
        AuditTrailStore store = new AuditTrailStore() {
            public void append(AuditRecord record) throws Exception {
                writerThread.set(Thread.currentThread());
                entered.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("audit test timeout");
                records.add(record);
            }

            public Optional<AuditRecord> get(String id) {
                return Optional.empty();
            }

            public List<AuditRecord> search(AuditQuery query) {
                return List.of();
            }
        };
        var metrics = new PlatformRuntimeMetrics();
        var audit = new DataPlaneAuditService(
                new AuditTrailService(store, null, metrics), new DataPlaneAuditSettings(true, 1, 0, 1), 1);
        var request = new GatewayRequest(
                "POST",
                "/mcp",
                null,
                Map.of("authorization", List.of("Bearer secret-value")),
                "secret-body".getBytes(),
                null);
        try {
            audit.success(request, null, "tools/call", DataPlaneAuditService.tool("demo"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            audit.success(request, null, "tools/call", DataPlaneAuditService.tool("demo"));
            audit.success(request, null, "tools/call", DataPlaneAuditService.tool("demo"));
            assertThat(metrics.prometheus()).contains("clever_audit_data_plane_dropped_total 1\n");
            assertThat(writerThread.get()).isNotSameAs(Thread.currentThread());
        } finally {
            release.countDown();
            audit.close();
        }
        assertThat(records).hasSize(2);
        assertThat(records.toString()).doesNotContain("secret-value", "secret-body");
        assertThat(metrics.prometheus()).contains("clever_audit_writes_succeeded_total 2\n");
    }

    @Test
    void concurrentCallersShareOneCapacityAndAccountForEveryAudit() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var records = new CopyOnWriteArrayList<AuditRecord>();
        AuditTrailStore store = new AuditTrailStore() {
            public void append(AuditRecord record) throws Exception {
                entered.countDown();
                if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("audit test timeout");
                records.add(record);
            }

            public Optional<AuditRecord> get(String id) {
                return Optional.empty();
            }

            public List<AuditRecord> search(AuditQuery query) {
                return List.of();
            }
        };
        int capacity = 32;
        int callers = 16;
        int perCaller = 8;
        var metrics = new PlatformRuntimeMetrics();
        var request = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
        var start = new java.util.concurrent.CyclicBarrier(callers);
        try (var audit = new DataPlaneAuditService(
                new AuditTrailService(store, null, metrics), new DataPlaneAuditSettings(true, capacity, 0, 1))) {
            // The worker has taken this record out of the queue. Hold persistence so no more
            // slots become available until all producers have returned.
            audit.success(request, null, "tools/call", DataPlaneAuditService.tool("in-flight"));
            try (var producers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var tasks = new java.util.ArrayList<java.util.concurrent.Future<Void>>();
                for (int i = 0; i < callers; i++) {
                    int id = i;
                    tasks.add(producers.submit(() -> {
                        start.await(5, TimeUnit.SECONDS);
                        for (int j = 0; j < perCaller; j++) {
                            audit.success(
                                    request, null, "tools/call", DataPlaneAuditService.tool("call-" + id + "-" + j));
                        }
                        return null;
                    }));
                }
                for (var task : tasks) task.get(5, TimeUnit.SECONDS);
                assertThat(records).isEmpty();
                assertThat(metrics.prometheus())
                        .contains("clever_audit_data_plane_dropped_total " + (callers * perCaller - capacity) + "\n");
            } finally {
                release.countDown();
            }
        }
        assertThat(records).hasSize(capacity + 1);
        assertThat(records.getFirst().resourceName()).isEqualTo("in-flight");
        assertThat(records).extracting(AuditRecord::resourceName).doesNotHaveDuplicates();
        assertThat(metrics.prometheus())
                .contains("clever_audit_writes_succeeded_total " + (capacity + 1) + "\n")
                .contains("clever_audit_data_plane_dropped_total " + (callers * perCaller - capacity) + "\n");
    }

    @Test
    void failedPersistenceIsCountedWithoutChangingTheRequest() {
        AuditTrailStore store = new AuditTrailStore() {
            public void append(AuditRecord record) {
                throw new IllegalStateException("secret-value");
            }

            public Optional<AuditRecord> get(String id) {
                return Optional.empty();
            }

            public List<AuditRecord> search(AuditQuery query) {
                return List.of();
            }
        };
        var metrics = new PlatformRuntimeMetrics();
        var audit = new DataPlaneAuditService(
                new AuditTrailService(store, null, metrics), new DataPlaneAuditSettings(true, 1, 0, 1), 1);
        audit.success(
                new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null),
                null,
                "tools/list",
                DataPlaneAuditService.toolsList());
        audit.close();
        assertThat(metrics.prometheus()).contains("clever_audit_writes_failed_total 1\n");
    }

    @Test
    void retriesTransientFailureAndDiscardsAfterTheConfiguredBudget() {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var ids = new CopyOnWriteArrayList<String>();
        var times = new CopyOnWriteArrayList<Long>();
        AuditTrailStore store = new AuditTrailStore() {
            public void append(AuditRecord record) throws Exception {
                ids.add(record.id());
                times.add(System.nanoTime());
                attempts.incrementAndGet();
                throw new java.sql.SQLException("database unavailable", "08006");
            }

            public Optional<AuditRecord> get(String id) {
                return Optional.empty();
            }

            public List<AuditRecord> search(AuditQuery query) {
                return List.of();
            }
        };
        var metrics = new PlatformRuntimeMetrics();
        var audit = new DataPlaneAuditService(
                new AuditTrailService(store, null, metrics), new DataPlaneAuditSettings(true, 10, 3, 10));
        audit.success(
                new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null),
                null,
                "tools/list",
                DataPlaneAuditService.toolsList());
        audit.close();
        assertThat(attempts).hasValue(4);
        assertThat(ids).hasSize(4).containsOnly(ids.getFirst());
        for (int i = 1; i < times.size(); i++)
            assertThat(TimeUnit.NANOSECONDS.toMillis(times.get(i) - times.get(i - 1)))
                    .isGreaterThanOrEqualTo(8);
        assertThat(metrics.prometheus())
                .contains("clever_audit_writes_failed_total 4\n")
                .contains("clever_audit_data_plane_dropped_total 1\n");
    }

    @Test
    void retriesAfterLostAcknowledgementWithoutDuplicatingCommittedAudit() {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var stored = new AtomicReference<AuditRecord>();
        AuditTrailStore store = new AuditTrailStore() {
            public void append(AuditRecord record) throws Exception {
                if (attempts.incrementAndGet() == 1) {
                    stored.set(record);
                    throw new java.sql.SQLException("ack lost", "08006");
                }
                throw new java.sql.SQLException("duplicate", "23505");
            }

            public Optional<AuditRecord> get(String id) {
                return Optional.ofNullable(stored.get());
            }

            public List<AuditRecord> search(AuditQuery query) {
                return List.of();
            }
        };
        var metrics = new PlatformRuntimeMetrics();
        var audit = new DataPlaneAuditService(
                new AuditTrailService(store, null, metrics), new DataPlaneAuditSettings(true, 10, 3, 10));
        audit.success(
                new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null),
                null,
                "tools/list",
                DataPlaneAuditService.toolsList());
        audit.close();
        assertThat(attempts).hasValue(2);
        assertThat(metrics.prometheus())
                .contains("clever_audit_writes_failed_total 1\n")
                .contains("clever_audit_writes_succeeded_total 1\n")
                .contains("clever_audit_data_plane_dropped_total 0\n");
    }

    @Test
    void duplicateIdWithDifferentContentsIsNeverCountedAsSuccess() {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var existing = new AtomicReference<AuditRecord>();
        AuditTrailStore store = new AuditTrailStore() {
            public void append(AuditRecord record) throws Exception {
                attempts.incrementAndGet();
                existing.set(new AuditRecord(
                        record.id(),
                        record.timestamp(),
                        record.correlationId(),
                        record.action(),
                        record.resourceType(),
                        record.resourceId(),
                        "different",
                        record.userId(),
                        record.userEmail(),
                        record.teamId(),
                        record.clientIp(),
                        record.userAgent(),
                        record.requestPath(),
                        record.requestMethod(),
                        record.authMethod(),
                        record.dataClassification(),
                        record.requiresReview(),
                        record.success(),
                        record.errorMessage(),
                        record.contextJson()));
                throw new java.sql.SQLException("duplicate", "23505");
            }

            public Optional<AuditRecord> get(String id) {
                return Optional.of(existing.get());
            }

            public List<AuditRecord> search(AuditQuery query) {
                return List.of();
            }
        };
        var metrics = new PlatformRuntimeMetrics();
        var audit = new DataPlaneAuditService(
                new AuditTrailService(store, null, metrics), new DataPlaneAuditSettings(true, 10, 1, 10));
        audit.success(
                new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null),
                null,
                "tools/list",
                DataPlaneAuditService.toolsList());
        audit.close();
        assertThat(attempts).hasValue(2);
        assertThat(metrics.prometheus())
                .contains("clever_audit_writes_succeeded_total 0\n")
                .contains("clever_audit_data_plane_dropped_total 1\n");
    }

    @Test
    void shutdownInterruptsRetryAndDiscardsPendingRecords() throws Exception {
        var attempted = new CountDownLatch(1);
        AuditTrailStore store = new AuditTrailStore() {
            public void append(AuditRecord record) throws Exception {
                attempted.countDown();
                throw new java.sql.SQLException("database unavailable", "08006");
            }

            public Optional<AuditRecord> get(String id) {
                return Optional.empty();
            }

            public List<AuditRecord> search(AuditQuery query) {
                return List.of();
            }
        };
        var metrics = new PlatformRuntimeMetrics();
        var audit = new DataPlaneAuditService(
                new AuditTrailService(store, null, metrics), new DataPlaneAuditSettings(true, 10, 3, 60_000));
        var request = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
        try {
            audit.success(request, null, "tools/list", DataPlaneAuditService.toolsList());
            assertThat(attempted.await(5, TimeUnit.SECONDS)).isTrue();
            audit.success(request, null, "tools/list", DataPlaneAuditService.toolsList());
        } finally {
            audit.close();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!metrics.prometheus().contains("clever_audit_data_plane_dropped_total 2\n")
                && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(metrics.prometheus())
                .contains("clever_audit_writes_failed_total 1\n")
                .contains("clever_audit_writes_succeeded_total 0\n")
                .contains("clever_audit_data_plane_dropped_total 2\n");
    }

    @Test
    void legacyQueueDrainsDuringNormalJvmShutdown(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory)
            throws Exception {
        var result = directory.resolve("audit.txt");
        var log = directory.resolve("child.log");
        var process = new ProcessBuilder(
                        java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java")
                                .toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        LegacyShutdownFixture.class.getName(),
                        result.toString())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (process.isAlive()
                    && System.nanoTime() < deadline
                    && (!java.nio.file.Files.exists(log)
                            || !java.nio.file.Files.readString(log).contains("AUDIT_READY"))) Thread.sleep(25);
            assertThat(java.nio.file.Files.readString(log)).contains("AUDIT_READY");
            process.destroy();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(java.nio.file.Files.readString(result)).isEqualTo("legacy-a2a");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    public static final class LegacyShutdownFixture {
        public static void main(String[] args) throws Exception {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            AuditTrailStore store = new AuditTrailStore() {
                public void append(AuditRecord record) throws Exception {
                    entered.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("shutdown test timeout");
                    java.nio.file.Files.writeString(java.nio.file.Path.of(args[0]), record.resourceName());
                }

                public Optional<AuditRecord> get(String id) {
                    return Optional.empty();
                }

                public List<AuditRecord> search(AuditQuery query) {
                    return List.of();
                }
            };
            Runtime.getRuntime().addShutdownHook(new Thread(release::countDown));
            DataPlaneAuditService.legacyDirectA2A(
                    new AuditTrailService(store, null),
                    new GatewayRequest("POST", "/a2a/legacy-a2a/invoke", null, Map.of(), new byte[0], null),
                    AuditAction.EXECUTE,
                    "a2a_agent",
                    null,
                    "legacy-a2a",
                    "a2a.invoke",
                    200);
            if (!entered.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("audit worker did not start");
            System.out.println("AUDIT_READY");
            System.out.flush();
            Thread.sleep(TimeUnit.MINUTES.toMillis(1));
        }
    }
}
