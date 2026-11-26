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
                new AuditTrailService(store, null, metrics), new DataPlaneAuditSettings(true), 1);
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
                new AuditTrailService(store, null, metrics), new DataPlaneAuditSettings(true), 1);
        audit.success(
                new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null),
                null,
                "tools/list",
                DataPlaneAuditService.toolsList());
        audit.close();
        assertThat(metrics.prometheus()).contains("clever_audit_writes_failed_total 1\n");
    }
}
