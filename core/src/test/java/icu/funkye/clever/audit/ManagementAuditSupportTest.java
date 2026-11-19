package icu.funkye.clever.audit;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagementAuditSupportTest {
    @Test
    void extractsOnlySafeProjectionAndNeverCopiesSecrets() {
        CapturingStore store = new CapturingStore();
        AuditTrailService audit = new AuditTrailService(store, null, new PlatformRuntimeMetrics());
        String requestSecret = "request-secret-123";
        String responseSecret = "response-secret-456";
        GatewayRequest request = new GatewayRequest(
                "POST",
                "/tokens",
                null,
                Map.of("user-agent", List.of("test-agent")),
                ("{\"name\":\"ci-token\",\"client_secret\":\"" + requestSecret + "\"}")
                        .getBytes(StandardCharsets.UTF_8),
                new InetSocketAddress("127.0.0.1", 12345),
                Map.of(),
                Principal.bootstrap());
        GatewayResponse response = GatewayResponse.json(
                201,
                "{\"token\":{\"id\":\"token-1\",\"name\":\"ci-token\"},\"access_token\":\"" + responseSecret + "\"}");

        ManagementAuditSupport.record(audit, request, AuditAction.CREATE, "api_token", "tokens.create", response);

        assertEquals(1, store.records.size());
        AuditRecord record = store.records.getFirst();
        assertEquals("token-1", record.resourceId());
        assertEquals("ci-token", record.resourceName());
        assertTrue(record.success());
        assertNotNull(record.contextJson());
        assertTrue(record.contextJson().contains("tokens.create"));
        assertFalse(record.contextJson().contains(requestSecret));
        assertFalse(record.contextJson().contains(responseSecret));
    }

    @Test
    void failedMutationUsesPathIdentityAndOnlyHttpStatusAsError() {
        CapturingStore store = new CapturingStore();
        AuditTrailService audit = new AuditTrailService(store, null, PlatformRuntimeMetrics.disabled());
        GatewayRequest request = new GatewayRequest(
                "DELETE",
                "/gateways/gateway-1",
                null,
                Map.of(),
                new byte[0],
                null,
                Map.of("id", "gateway-1"),
                Principal.bootstrap());

        ManagementAuditSupport.record(
                audit,
                request,
                AuditAction.DELETE,
                "gateway",
                "gateways.delete",
                GatewayResponse.json(403, "{\"detail\":\"sensitive backend explanation\"}"));

        AuditRecord record = store.records.getFirst();
        assertEquals("gateway-1", record.resourceId());
        assertFalse(record.success());
        assertEquals("HTTP 403", record.errorMessage());
        assertFalse(record.contextJson().contains("sensitive backend explanation"));
    }

    private static final class CapturingStore implements AuditTrailStore {
        private final List<AuditRecord> records = new ArrayList<>();

        @Override
        public void append(AuditRecord record) {
            records.add(record);
        }

        @Override
        public Optional<AuditRecord> get(String id) {
            return records.stream().filter(value -> value.id().equals(id)).findFirst();
        }

        @Override
        public List<AuditRecord> search(AuditQuery query) {
            return List.copyOf(records);
        }
    }
}
