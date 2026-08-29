package icu.funkye.clever.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import io.grpc.Server;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.protobuf.services.ProtoReflectionServiceV1;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GrpcDynamicInvokerTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void invokesUnaryRpcFromDurableReflectionSnapshotAndRejectsStreamingOrStaleState() throws Exception {
        HealthStatusManager health = new HealthStatusManager();
        health.setStatus("payments", ServingStatus.SERVING);
        Server server = NettyServerBuilder.forPort(0)
                .addService(health.getHealthService())
                .addService(ProtoReflectionServiceV1.newInstance())
                .build().start();
        try {
            GrpcServiceRecord service = new GrpcServiceRecord(
                    "g1", "health", "127.0.0.1:" + server.getPort(), null,
                    true, false, null, null, null, List.of(), 5_000L, 4L * 1024 * 1024,
                    true, Visibility.PRIVATE, null, "u1", 1L, 1L, 7L);
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GrpcDiscoverySnapshot snapshot = new GrpcReflectionClient(policy).discover(service);
            GrpcDynamicInvoker invoker = new GrpcDynamicInvoker(policy);
            GrpcMethodDefinition check = snapshot.methods().stream()
                    .filter(method -> method.serviceName().equals("grpc.health.v1.Health")
                            && method.methodName().equals("Check"))
                    .findFirst().orElseThrow();

            assertThat(invoker.invokeUnary(service, snapshot, check,
                    JSON.createObjectNode().put("service", "payments")).path("status").asText())
                    .isEqualTo("SERVING");

            GrpcMethodDefinition watch = snapshot.methods().stream()
                    .filter(method -> method.serviceName().equals("grpc.health.v1.Health")
                            && method.methodName().equals("Watch"))
                    .findFirst().orElseThrow();
            assertThat(watch.serverStreaming()).isTrue();
            assertThatThrownBy(() -> invoker.invokeUnary(service, snapshot, watch, JSON.createObjectNode()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Only unary");

            GrpcDiscoverySnapshot stale = new GrpcDiscoverySnapshot(snapshot.serviceId(), 6L, true,
                    snapshot.serviceCount(), snapshot.methods(), snapshot.descriptorSetBase64(), snapshot.lastReflection());
            assertThatThrownBy(() -> invoker.invokeUnary(service, stale, check, JSON.createObjectNode()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("stale");
        } finally {
            server.shutdownNow();
            server.awaitTermination();
        }
    }
}
