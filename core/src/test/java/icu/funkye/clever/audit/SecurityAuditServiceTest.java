package icu.funkye.clever.audit;

import icu.funkye.clever.audit.SecurityAuditService.Operation;
import icu.funkye.clever.audit.SecurityAuditService.Outcome;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityAuditServiceTest {
    @Test
    void productionSettingsCanBeLoaded() {
        try (var queue = new DataPlaneAuditService(
                new AuditTrailService(new CapturingStore(), null), new DataPlaneAuditSettings(false))) {
            assertThat(SecurityAuditService.fromSystem(queue)).isNotNull();
        }
    }

    @Test
    void disabledAndFailuresOnlyPreserveResponsesAndOmitSuccess() throws Exception {
        var store = new CapturingStore();
        var success = GatewayResponse.empty(200);
        var rejected = GatewayResponse.empty(401);
        try (var queue =
                new DataPlaneAuditService(new AuditTrailService(store, null), new DataPlaneAuditSettings(false))) {
            var disabled = new SecurityAuditService(queue, false, true);
            var enabled = new SecurityAuditService(queue, true, false);
            assertThat(disabled.authentication(Operation.LOCAL_LOGIN, request -> rejected)
                            .handle(null))
                    .isSameAs(rejected);
            assertThat(enabled.authentication(Operation.LOCAL_LOGIN, request -> success)
                            .handle(null))
                    .isSameAs(success);
            assertThat(enabled.authentication(Operation.LOCAL_SESSION, request -> rejected)
                            .handle(null))
                    .isSameAs(rejected);
            assertThat(enabled.authentication(Operation.MCP, request -> null).handle(null))
                    .isNull();
        }
        assertThat(store.events).singleElement().satisfies(event -> {
            assertThat(event.resourceName()).isEqualTo("local_session");
            assertThat(event.contextJson())
                    .isEqualTo(
                            "{\"category\":\"authentication\",\"reason\":\"credential_rejected\",\"http_status\":401}");
            assertThat(event.correlationId()).isEqualTo(event.id());
            assertThat(event.userId()).isNull();
            assertThat(event.userEmail()).isNull();
            assertThat(event.requestPath()).isNull();
        });
    }

    @Test
    void concurrentWriterOutageKeepsQueueBoundedAndPreservesAuthenticationResponse() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var attempts = new ArrayList<AuditRecord>();
        var store = new CapturingStore() {
            @Override
            public void append(AuditRecord record) throws Exception {
                attempts.add(record);
                entered.countDown();
                if (!release.await(3, TimeUnit.SECONDS)) throw new AssertionError("writer was not released");
                throw new SQLException("audit unavailable", "08006");
            }
        };
        var metrics = new PlatformRuntimeMetrics();
        var rejected = GatewayResponse.empty(401);
        try (var queue = new DataPlaneAuditService(
                new AuditTrailService(store, null, metrics), new DataPlaneAuditSettings(false, 1, 1, 1))) {
            var audit = new SecurityAuditService(queue, true, false);
            audit.record(Operation.LLM, Outcome.QUOTA_EXCEEDED);
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                audit.record(Operation.LLM, Outcome.ACCESS_DENIED);
                assertThat(audit.authentication(Operation.LOCAL_LOGIN, request -> rejected)
                                .handle(null))
                        .isSameAs(rejected);
            } finally {
                release.countDown();
            }
        }
        assertThat(attempts).hasSize(4);
        assertThat(attempts.get(0).id()).isEqualTo(attempts.get(1).id());
        assertThat(attempts.get(2).id())
                .isEqualTo(attempts.get(3).id())
                .isNotEqualTo(attempts.get(0).id());
        assertThat(attempts).extracting(AuditRecord::resourceName).containsOnly("llm");
        assertThat(metrics.prometheus())
                .contains("clever_audit_writes_failed_total 4\n")
                .contains("clever_audit_data_plane_dropped_total 3\n");
    }

    private static class CapturingStore implements AuditTrailStore {
        private final List<AuditRecord> events = new ArrayList<>();

        @Override
        public void append(AuditRecord record) throws Exception {
            events.add(record);
        }

        @Override
        public Optional<AuditRecord> get(String id) {
            return Optional.empty();
        }

        @Override
        public List<AuditRecord> search(AuditQuery query) {
            return List.copyOf(events);
        }
    }
}
