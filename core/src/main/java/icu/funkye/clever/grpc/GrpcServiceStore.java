package icu.funkye.clever.grpc;

import java.util.List;
import java.util.Optional;

/** Durable storage boundary for gRPC registrations and reflection snapshots. */
public interface GrpcServiceStore {
    List<GrpcServiceRecord> list(boolean includeInactive) throws Exception;
    Optional<GrpcServiceRecord> get(String id) throws Exception;
    Optional<GrpcServiceRecord> findByName(String name) throws Exception;
    GrpcServiceRecord create(GrpcServiceRecord service) throws Exception;

    default GrpcServiceRecord createAndEnqueueNotification(GrpcServiceRecord service) throws Exception {
        return create(service);
    }

    GrpcServiceRecord update(GrpcServiceRecord service, long expectedVersion) throws Exception;

    default GrpcServiceRecord updateAndEnqueueNotification(GrpcServiceRecord service, long expectedVersion)
            throws Exception {
        return update(service, expectedVersion);
    }

    boolean delete(String id) throws Exception;

    /** Delete only the exact authorized version. JDBC implementations also fence Virtual Server associations. */
    default boolean deleteIfVersion(String id, long expectedVersion) throws Exception {
        Optional<GrpcServiceRecord> current = get(id);
        if (current.isEmpty()) return false;
        if (current.get().version() != expectedVersion) {
            throw new IllegalStateException(
                    "gRPC service version conflict before delete: id=" + id
                            + ", expectedVersion=" + expectedVersion
                            + ", actualVersion=" + current.get().version());
        }
        return delete(id);
    }

    default boolean deleteIfVersionAndEnqueueNotification(GrpcServiceRecord service) throws Exception {
        return deleteIfVersion(service.id(), service.version());
    }

    default boolean supportsTransactionalNotifications() { return false; }

    Optional<GrpcDiscoverySnapshot> discovery(String serviceId) throws Exception;
    GrpcDiscoverySnapshot saveDiscovery(GrpcDiscoverySnapshot snapshot) throws Exception;

    default GrpcDiscoverySnapshot saveDiscoveryAndEnqueueNotification(GrpcDiscoverySnapshot snapshot)
            throws Exception {
        return saveDiscovery(snapshot);
    }
}
