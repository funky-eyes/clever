package icu.funkye.clever.grpc;

/** Coordinates bounded reflection with durable JDBC state; failed probes are persisted as unreachable. */
public final class GrpcReflectionService {
    private final GrpcServiceStore store;
    private final GrpcReflectionClient client;

    public GrpcReflectionService(GrpcServiceStore store, GrpcReflectionClient client) {
        this.store = store;
        this.client = client;
    }

    public GrpcDiscoverySnapshot refresh(GrpcServiceRecord service) throws Exception {
        try {
            GrpcDiscoverySnapshot snapshot = client.discover(service);
            return save(snapshot);
        } catch (GrpcReflectionException failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionService.java:17", failure);
            try {
                save(GrpcDiscoverySnapshot.unreachable(service.id(), service.version(), System.currentTimeMillis()));
            } catch (Exception ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionService.java:22", ignored);
            }
            throw failure;
        }
    }

    private GrpcDiscoverySnapshot save(GrpcDiscoverySnapshot snapshot) throws Exception {
        return store.supportsTransactionalNotifications()
                ? store.saveDiscoveryAndEnqueueNotification(snapshot)
                : store.saveDiscovery(snapshot);
    }

    public void refreshBestEffort(GrpcServiceRecord service) {
        if (service == null || !service.enabled() || !service.reflectionEnabled()) return;
        try {
            refresh(service);
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionService.java:40", ignored);
        }
    }
}
