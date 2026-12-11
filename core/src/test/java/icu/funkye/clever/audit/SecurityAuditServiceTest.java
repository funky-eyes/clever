package icu.funkye.clever.audit;

import icu.funkye.clever.audit.SecurityAuditService.Operation;
import icu.funkye.clever.audit.SecurityAuditService.Outcome;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityAuditServiceTest {
    @Test
    void securityFloodCannotConsumeBusinessAuditCapacity() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var businessWritten = new CountDownLatch(1);
        CapturingStore store = new CapturingStore() {
            @Override
            public void append(AuditRecord record) throws Exception {
                if (record.resourceType().equals("security_event")) {
                    entered.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("writer was not released");
                }
                super.append(record);
                if (record.resourceType().equals("agent")) businessWritten.countDown();
            }
        };
        var metrics = new PlatformRuntimeMetrics();
        var request = new GatewayRequest("POST", "/a2a/agents/demo/invoke", null, Map.of(), new byte[0], null);
        try (var queue = new DataPlaneAuditService(
                new AuditTrailService(store, null, metrics), new DataPlaneAuditSettings(true, 1, 0, 1))) {
            var security = new SecurityAuditService(queue, true, false);
            security.record(Operation.MCP, Outcome.CREDENTIAL_REJECTED);
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                for (int i = 0; i < 20; i++) security.record(Operation.MCP, Outcome.CREDENTIAL_REJECTED);
                queue.directA2A(request, AuditAction.EXECUTE, "agent", "agent-1", "demo", "agents.invoke", 200);
                assertThat(businessWritten.await(3, TimeUnit.SECONDS)).isTrue();
            } finally {
                release.countDown();
            }
        }
        assertThat(store.events)
                .filteredOn(event -> event.resourceType().equals("agent"))
                .singleElement()
                .satisfies(event -> assertThat(event.resourceId()).isEqualTo("agent-1"));
        assertThat(store.events)
                .filteredOn(event -> event.resourceType().equals("security_event"))
                .hasSize(2);
        assertThat(metrics.prometheus())
                .contains("clever_audit_data_plane_dropped_total 0\n")
                .contains("clever_audit_security_dropped_total 19\n");
    }

    @Test
    void decisionContextDeduplicatesNestedCallsAndDoesNotLeakBetweenRequests() throws Exception {
        var store = new CapturingStore();
        try (var queue =
                new DataPlaneAuditService(new AuditTrailService(store, null), new DataPlaneAuditSettings(false))) {
            var audit = new SecurityAuditService(queue, true, false);
            var nested = audit.decisions(Operation.APPBRIDGE, ignored -> {
                SecurityAuditService.localDecision(Outcome.ACCESS_DENIED);
                SecurityAuditService.localDecision(Outcome.QUOTA_EXCEEDED);
                return GatewayResponse.empty(202);
            });
            var root = audit.decisions(Operation.MCP, ignored -> nested.handle(null));
            assertThat(root.handle(null).status()).isEqualTo(202);
            SecurityAuditService.localDecision(Outcome.ACCESS_DENIED);
            assertThat(audit.decisions(Operation.A2A, ignored -> GatewayResponse.empty(200))
                            .handle(null)
                            .status())
                    .isEqualTo(200);
        }
        assertThat(store.events).singleElement().satisfies(event -> {
            assertThat(event.resourceName()).isEqualTo("mcp");
            assertThat(event.contextJson()).contains("access_denied").doesNotContain("quota_exceeded", "http_status");
        });
    }

    @Test
    void supersededPolicyDecisionDoesNotRecordARateLimit() throws Exception {
        var store = new CapturingStore();
        try (var queue =
                new DataPlaneAuditService(new AuditTrailService(store, null), new DataPlaneAuditSettings(false))) {
            var audit = new SecurityAuditService(queue, true, false);
            for (int status : List.of(503, 401, 202)) {
                var handler = audit.authentication(Operation.MCP, ignored -> {
                    SecurityAuditService.localDecision(Outcome.QUOTA_EXCEEDED);
                    return GatewayResponse.empty(status);
                });
                assertThat(handler.handle(null).status()).isEqualTo(status);
            }
        }
        assertThat(store.events).hasSize(2);
        assertThat(store.events.getFirst().contextJson()).contains("credential_rejected");
        assertThat(store.events.getLast().contextJson()).contains("quota_exceeded");
    }

    @Test
    void authenticatedIdentifiersAreBoundedAndCredentialRejectionsNeverRetainSubjects() {
        var store = new CapturingStore();
        var valid = "aAzZ09-_.:";
        var boundary = "u".repeat(128);
        var invalid = List.of("", "u".repeat(129), "user\n", "user name", "用户", "user@private.invalid");
        try (var queue =
                new DataPlaneAuditService(new AuditTrailService(store, null), new DataPlaneAuditSettings(false))) {
            var audit = new SecurityAuditService(queue, true, true);
            audit.record(Operation.LLM, Outcome.ACCESS_DENIED, valid, valid);
            audit.record(Operation.LLM, Outcome.QUOTA_EXCEEDED, boundary, boundary);
            for (String value : invalid) audit.record(Operation.LLM, Outcome.BUDGET_EXCEEDED, value, value);
            audit.record(Operation.LLM, Outcome.ACCESS_DENIED, null, null);
            audit.record(Operation.LLM, Outcome.CREDENTIAL_REJECTED, valid, valid);
        }
        assertThat(store.events).hasSize(invalid.size() + 4);
        assertThat(store.events.get(0).userId()).isEqualTo(valid);
        assertThat(store.events.get(0).correlationId()).isEqualTo(valid);
        assertThat(store.events.get(1).userId()).isEqualTo(boundary);
        assertThat(store.events.get(1).correlationId()).isEqualTo(boundary);
        for (int i = 2; i < store.events.size() - 1; i++) {
            assertThat(store.events.get(i).userId()).isNull();
            assertThat(store.events.get(i).correlationId())
                    .isEqualTo(store.events.get(i).id());
        }
        assertThat(store.events.getLast().userId()).isNull();
        assertThat(store.events.getLast().correlationId()).isEqualTo(valid);
    }

    @Test
    void loginSuccessDisabledReturnsTheOriginalResponse() {
        var store = new CapturingStore();
        var response = GatewayResponse.empty(200);
        try (var queue =
                new DataPlaneAuditService(new AuditTrailService(store, null), new DataPlaneAuditSettings(false))) {
            assertThat(new SecurityAuditService(queue, false, true).loginSucceeded("user-1", response))
                    .isSameAs(response);
            assertThat(new SecurityAuditService(queue, true, false).loginSucceeded("user-1", response))
                    .isSameAs(response);
        }
        assertThat(store.events).isEmpty();
    }

    @Test
    void preparationFailureReleasesCapacityAndClosedQueuesCountDropsByClass() {
        var store = new CapturingStore();
        var metrics = new PlatformRuntimeMetrics();
        var queue = new DataPlaneAuditService(
                new AuditTrailService(store, null, metrics), new DataPlaneAuditSettings(true, 1, 0, 1));
        var audit = new SecurityAuditService(queue, true, false);
        try {
            queue.enqueueSecurity(() -> {
                throw new IllegalStateException("record preparation failed");
            });
            audit.record(Operation.LLM, Outcome.ACCESS_DENIED);
        } finally {
            queue.close();
        }
        audit.record(Operation.LLM, Outcome.CREDENTIAL_REJECTED);
        queue.directA2A(
                new GatewayRequest("POST", "/a2a/agents/demo/invoke", null, Map.of(), new byte[0], null),
                AuditAction.EXECUTE,
                "agent",
                "agent-1",
                "demo",
                "agents.invoke",
                200);
        queue.close();
        assertThat(store.events).singleElement().satisfies(event -> assertThat(event.contextJson())
                .contains("access_denied"));
        assertThat(metrics.prometheus())
                .contains("clever_audit_security_dropped_total 2\n")
                .contains("clever_audit_data_plane_dropped_total 1\n");
    }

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
                .contains("clever_audit_data_plane_dropped_total 0\n")
                .contains("clever_audit_security_dropped_total 3\n");
    }

    private static class CapturingStore implements AuditTrailStore {
        private final List<AuditRecord> events = java.util.Collections.synchronizedList(new ArrayList<>());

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
