package icu.funkye.clever.grpc;

import java.util.List;
import java.util.Optional;

/** Durable storage boundary for gRPC registrations and reflection snapshots. */
public interface GrpcServiceStore {
    List<GrpcServiceRecord> list(boolean includeInactive) throws Exception;
    Optional<GrpcServiceRecord> get(String id) throws Exception;
    Optional<GrpcServiceRecord> findByName(String name) throws Exception;
    GrpcServiceRecord create(GrpcServiceRecord service) throws Exception;
    GrpcServiceRecord update(GrpcServiceRecord service, long expectedVersion) throws Exception;
    boolean delete(String id) throws Exception;
    Optional<GrpcDiscoverySnapshot> discovery(String serviceId) throws Exception;
    GrpcDiscoverySnapshot saveDiscovery(GrpcDiscoverySnapshot snapshot) throws Exception;
}
