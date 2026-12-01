package icu.funkye.clever.governance;

import icu.funkye.clever.auth.IdentityPropagationCodec;
import icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader;
import icu.funkye.clever.snapshot.BoundedSnapshot;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Runtime boundary for circuit breaking and caller-header disclosure policy. */
public final class GatewayGovernanceService implements AutoCloseable {
    private static final Set<String> PROTECTED_HEADERS = Set.of(
            "host",
            "content-length",
            "content-type",
            "accept",
            "authorization",
            "proxy-authorization",
            "cookie",
            "clever-workload-authorization",
            "mcp-protocol-version",
            "mcp-method",
            "mcp-name",
            "mcp-session-id",
            "last-event-id");
    private static final Set<String> DEFAULT_PASSTHROUGH = Set.of("traceparent", "tracestate", "baggage");

    private final GatewayGovernanceStore store;
    private final ReplicaGovernanceSnapshot local;

    public GatewayGovernanceService(GatewayGovernanceStore store) {
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.local = null;
    }

    public GatewayGovernanceService(
            GatewayGovernanceStore store,
            icu.funkye.clever.registry.RegistryStore registry,
            java.time.Duration interval,
            java.time.Duration maxAge) {
        this(store, registry, interval, maxAge, BoundedSnapshot.DEFAULT_OUTAGE_MAX_AGE);
    }

    public GatewayGovernanceService(
            GatewayGovernanceStore store,
            icu.funkye.clever.registry.RegistryStore registry,
            java.time.Duration interval,
            java.time.Duration maxAge,
            java.time.Duration outageMaxAge) {
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.local = new ReplicaGovernanceSnapshot(registry, store, interval, maxAge, outageMaxAge);
    }

    public boolean localEnabled() {
        return local != null;
    }

    public ReplicaGovernanceSnapshot.View localView(String gatewayId) {
        if (local == null) throw new IllegalStateException("Replica governance is unavailable");
        return local.current(gatewayId);
    }

    public HeaderRules localHeaderRules(
            String gatewayId, Iterable<String> gatewayRemovals, ReplicaGovernanceSnapshot.View view) {
        HashSet<String> removed = new HashSet<>();
        if (gatewayRemovals != null) {
            for (String value : gatewayRemovals) if (value != null) removed.add(value.toLowerCase(Locale.ROOT));
        }
        var policy = view.headers().get(gatewayId);
        if (policy == null) return new HeaderRules(DEFAULT_PASSTHROUGH, Set.copyOf(removed));
        removed.addAll(policy.removeHeaders());
        HashSet<String> passthrough = new HashSet<>(DEFAULT_PASSTHROUGH);
        passthrough.addAll(policy.passthroughHeaders());
        return new HeaderRules(Set.copyOf(passthrough), Set.copyOf(removed));
    }

    public ReplicaCircuitBreaker.Admission localAdmission(ReplicaGovernanceSnapshot.View view, String gatewayId) {
        return local.acquire(view, gatewayId, System.currentTimeMillis());
    }

    public void checkLocalView(ReplicaGovernanceSnapshot.View view, String gatewayId) {
        local.check(view, gatewayId);
    }

    public GatewayGovernanceStore.CircuitSnapshot localCircuitSnapshot(String gatewayId) {
        return local.circuitSnapshot(gatewayId);
    }

    public void resetLocalCircuit(String gatewayId) {
        local.reset(gatewayId, System.currentTimeMillis());
    }

    @Override
    public void close() {
        if (local != null) local.close();
    }

    public HeaderRules headerRules(String gatewayId, Iterable<String> gatewayRemovals) throws Exception {
        return headerRules(gatewayId, gatewayRemovals, null);
    }

    /** Explicit snapshot use is valid only when the entire policy catalog was proven empty. */
    public HeaderRules headerRules(
            String gatewayId, Iterable<String> gatewayRemovals, JdbcGovernanceSnapshotLoader.Snapshot snapshot)
            throws Exception {
        HashSet<String> removed = new HashSet<>();
        if (gatewayRemovals != null) {
            for (String value : gatewayRemovals) {
                if (value != null) removed.add(value.toLowerCase(Locale.ROOT));
            }
        }
        if (snapshot != null && !snapshot.globallyEmpty()) {
            throw new IllegalArgumentException("A globally empty governance snapshot is required");
        }
        GatewayGovernanceStore.HeaderPolicy policy =
                snapshot == null ? store.headerPolicy(gatewayId).orElse(null) : null;
        if (policy == null) return new HeaderRules(DEFAULT_PASSTHROUGH, Set.copyOf(removed));
        removed.addAll(policy.removeHeaders());
        HashSet<String> passthrough = new HashSet<>(DEFAULT_PASSTHROUGH);
        passthrough.addAll(policy.passthroughHeaders());
        return new HeaderRules(Set.copyOf(passthrough), Set.copyOf(removed));
    }

    public boolean allowCallerHeader(HeaderRules rules, String rawHeader, boolean tracingOwnsHeader) {
        if (rawHeader == null || rawHeader.isBlank()) return false;
        String header = rawHeader.toLowerCase(Locale.ROOT);
        if (PROTECTED_HEADERS.contains(header) || IdentityPropagationCodec.reservedHeader(header)) return false;
        if (tracingOwnsHeader && ("traceparent".equals(header) || "tracestate".equals(header))) return false;
        return header.startsWith("mcp-param-") || rules.passthroughHeaders().contains(header);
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

    public record HeaderRules(Set<String> passthroughHeaders, Set<String> removedHeaders) {
        public HeaderRules {
            passthroughHeaders = Set.copyOf(passthroughHeaders == null ? Set.of() : passthroughHeaders);
            removedHeaders = Set.copyOf(removedHeaders == null ? Set.of() : removedHeaders);
        }
    }
}
