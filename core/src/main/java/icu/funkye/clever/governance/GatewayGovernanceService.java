package icu.funkye.clever.governance;

import icu.funkye.clever.auth.IdentityPropagationCodec;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/** Runtime boundary for circuit breaking and caller-header disclosure policy. */
public final class GatewayGovernanceService {
    private static final Set<String> PROTECTED_HEADERS = Set.of(
            "host", "content-length", "content-type", "accept", "authorization", "clever-workload-authorization",
            "mcp-protocol-version", "mcp-method", "mcp-name", "mcp-session-id", "last-event-id");
    private static final Set<String> DEFAULT_PASSTHROUGH = Set.of("traceparent", "tracestate", "baggage");

    private final GatewayGovernanceStore store;

    public GatewayGovernanceService(GatewayGovernanceStore store) {
        this.store = java.util.Objects.requireNonNull(store, "store");
    }

    public Optional<GatewayGovernanceStore.HeaderPolicy> headerPolicy(String gatewayId) throws Exception {
        return store.headerPolicy(gatewayId);
    }

    public Set<String> effectiveRemovedHeaders(String gatewayId, Iterable<String> gatewayRemovals) throws Exception {
        HashSet<String> removed = new HashSet<>();
        if (gatewayRemovals != null) {
            for (String value : gatewayRemovals) {
                if (value != null) removed.add(value.toLowerCase(Locale.ROOT));
            }
        }
        store.headerPolicy(gatewayId).ifPresent(policy -> removed.addAll(policy.removeHeaders()));
        return Set.copyOf(removed);
    }

    public boolean allowCallerHeader(String gatewayId, String rawHeader, boolean tracingOwnsHeader) throws Exception {
        if (rawHeader == null || rawHeader.isBlank()) return false;
        String header = rawHeader.toLowerCase(Locale.ROOT);
        if (PROTECTED_HEADERS.contains(header) || IdentityPropagationCodec.reservedHeader(header)) return false;
        if (tracingOwnsHeader && ("traceparent".equals(header) || "tracestate".equals(header))) return false;
        if (header.startsWith("mcp-param-") || DEFAULT_PASSTHROUGH.contains(header)) return true;
        return store.headerPolicy(gatewayId).map(policy -> policy.passthroughHeaders().contains(header)).orElse(false);
    }

    public GatewayGovernanceStore.CircuitPermit beforeCall(String gatewayId) throws Exception {
        return store.acquireCircuitPermit(gatewayId, System.currentTimeMillis());
    }

    public void recordCall(String gatewayId, boolean success) throws Exception {
        store.recordCircuitResult(gatewayId, System.currentTimeMillis(), success);
    }

    public static boolean circuitFailureStatus(int status) {
        return status == 408 || status == 429 || status >= 500;
    }

    public static boolean protectedHeader(String rawHeader) {
        if (rawHeader == null) return false;
        String header = rawHeader.toLowerCase(Locale.ROOT);
        return PROTECTED_HEADERS.contains(header) || IdentityPropagationCodec.reservedHeader(header);
    }
}
