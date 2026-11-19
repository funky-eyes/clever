package icu.funkye.clever.governance;

import java.util.Optional;
import java.util.Set;

/** Durable, multi-replica governance state for one federated MCP Gateway. */
public interface GatewayGovernanceStore {
    record CircuitBreakerPolicy(
            String gatewayId,
            boolean enabled,
            int failureThreshold,
            int successThreshold,
            int openSeconds,
            int halfOpenMaxProbes,
            long version,
            long updatedAt) {
        public CircuitBreakerPolicy {
            if (gatewayId == null || gatewayId.isBlank() || gatewayId.length() > 128) {
                throw new IllegalArgumentException("gateway id is required");
            }
            if (failureThreshold < 1 || failureThreshold > 100_000) {
                throw new IllegalArgumentException("failure_threshold must be between 1 and 100000");
            }
            if (successThreshold < 1 || successThreshold > 100_000) {
                throw new IllegalArgumentException("success_threshold must be between 1 and 100000");
            }
            if (openSeconds < 1 || openSeconds > 86_400) {
                throw new IllegalArgumentException("open_seconds must be between 1 and 86400");
            }
            if (halfOpenMaxProbes < 1 || halfOpenMaxProbes > 10_000) {
                throw new IllegalArgumentException("half_open_max_probes must be between 1 and 10000");
            }
        }

        public static CircuitBreakerPolicy defaults(String gatewayId) {
            return new CircuitBreakerPolicy(gatewayId, true, 5, 2, 30, 2, 0L, 0L);
        }
    }

    record HeaderPolicy(
            String gatewayId, Set<String> passthroughHeaders, Set<String> removeHeaders, long version, long updatedAt) {
        public HeaderPolicy {
            if (gatewayId == null || gatewayId.isBlank() || gatewayId.length() > 128) {
                throw new IllegalArgumentException("gateway id is required");
            }
            passthroughHeaders = Set.copyOf(passthroughHeaders == null ? Set.of() : passthroughHeaders);
            removeHeaders = Set.copyOf(removeHeaders == null ? Set.of() : removeHeaders);
        }
    }

    enum CircuitState {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    record CircuitPermit(boolean allowed, CircuitState state, long retryAtEpochMillis) {
        public static CircuitPermit closed() {
            return new CircuitPermit(true, CircuitState.CLOSED, 0L);
        }
    }

    record CircuitSnapshot(
            String gatewayId,
            CircuitState state,
            int consecutiveFailures,
            int halfOpenSuccesses,
            int halfOpenProbes,
            long openUntilEpochMillis,
            long updatedAt) {}

    Optional<CircuitBreakerPolicy> circuitBreakerPolicy(String gatewayId) throws Exception;

    CircuitBreakerPolicy saveCircuitBreakerPolicy(CircuitBreakerPolicy policy, Long expectedVersion) throws Exception;

    boolean deleteCircuitBreakerPolicy(String gatewayId, Long expectedVersion) throws Exception;

    Optional<HeaderPolicy> headerPolicy(String gatewayId) throws Exception;

    HeaderPolicy saveHeaderPolicy(HeaderPolicy policy, Long expectedVersion) throws Exception;

    boolean deleteHeaderPolicy(String gatewayId, Long expectedVersion) throws Exception;

    CircuitPermit acquireCircuitPermit(String gatewayId, long nowEpochMillis) throws Exception;

    void recordCircuitResult(String gatewayId, long nowEpochMillis, boolean success) throws Exception;

    CircuitSnapshot circuitSnapshot(String gatewayId) throws Exception;

    void resetCircuit(String gatewayId, long nowEpochMillis) throws Exception;
}
