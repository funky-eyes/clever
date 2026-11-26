package icu.funkye.clever.governance;

import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayGovernanceCredentialHeaderTest {
    @Test
    void callerCookieCredentialsStayProtectedEvenIfPersistedPolicyRequestsPassthrough() throws Exception {
        GatewayGovernanceStore store = new FixedStore(new GatewayGovernanceStore.HeaderPolicy(
                "gateway-1", Set.of("cookie", "proxy-authorization", "x-request-id"), Set.of(), 1, 1));
        GatewayGovernanceService service = new GatewayGovernanceService(store);
        GatewayGovernanceService.HeaderRules rules = service.headerRules("gateway-1", Set.of());

        assertThat(GatewayGovernanceService.protectedHeader("Cookie")).isTrue();
        assertThat(GatewayGovernanceService.protectedHeader("Proxy-Authorization"))
                .isTrue();
        assertThat(service.allowCallerHeader(rules, "cookie", false)).isFalse();
        assertThat(service.allowCallerHeader(rules, "proxy-authorization", false))
                .isFalse();
        assertThat(service.allowCallerHeader(rules, "x-request-id", false)).isTrue();
    }

    private static final class FixedStore implements GatewayGovernanceStore {
        private final HeaderPolicy headers;

        private FixedStore(HeaderPolicy headers) {
            this.headers = headers;
        }

        @Override
        public Optional<CircuitBreakerPolicy> circuitBreakerPolicy(String gatewayId) {
            return Optional.empty();
        }

        @Override
        public CircuitBreakerPolicy saveCircuitBreakerPolicy(CircuitBreakerPolicy policy, Long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteCircuitBreakerPolicy(String gatewayId, Long expectedVersion) {
            return false;
        }

        @Override
        public Optional<HeaderPolicy> headerPolicy(String gatewayId) {
            return Optional.of(headers);
        }

        @Override
        public HeaderPolicy saveHeaderPolicy(HeaderPolicy policy, Long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteHeaderPolicy(String gatewayId, Long expectedVersion) {
            return false;
        }

        @Override
        public CircuitPermit acquireCircuitPermit(String gatewayId, long nowEpochMillis) {
            return CircuitPermit.closed();
        }

        @Override
        public void recordCircuitResult(String gatewayId, long nowEpochMillis, boolean success) {}

        @Override
        public CircuitSnapshot circuitSnapshot(String gatewayId) {
            return new CircuitSnapshot(gatewayId, CircuitState.CLOSED, 0, 0, 0, 0, 0);
        }

        @Override
        public void resetCircuit(String gatewayId, long nowEpochMillis) {}
    }
}
