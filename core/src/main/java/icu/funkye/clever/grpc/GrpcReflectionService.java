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
            return store.saveDiscovery(snapshot);
        } catch (GrpcReflectionException failure) {
            try { store.saveDiscovery(GrpcDiscoverySnapshot.unreachable(service.id(), service.version(), System.currentTimeMillis())); }
            catch (Exception ignored) { }
            throw failure;
        }
    }

    public void refreshBestEffort(GrpcServiceRecord service) {
        if (service == null || !service.enabled() || !service.reflectionEnabled()) return;
        try { refresh(service); } catch (Exception ignored) { }
    }
}
