package icu.funkye.clever.grpc;

import java.util.List;

/** Bounded reflection result fenced to the exact gRPC service configuration version it describes. */
public record GrpcDiscoverySnapshot(
        String serviceId,
        long configVersion,
        boolean reachable,
        int serviceCount,
        List<GrpcMethodDefinition> methods,
        String descriptorSetBase64,
        long lastReflection) {
    public GrpcDiscoverySnapshot {
        methods = List.copyOf(methods == null ? List.of() : methods);
    }

    public int methodCount() {
        return methods.size();
    }

    public static GrpcDiscoverySnapshot unreachable(String serviceId, long configVersion, long reflectedAt) {
        return new GrpcDiscoverySnapshot(serviceId, configVersion, false, 0, List.of(), null, reflectedAt);
    }
}
