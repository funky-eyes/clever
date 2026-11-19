package icu.funkye.clever.grpc;

import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.protobuf.services.ProtoReflectionServiceV1;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class GrpcReflectionClientTest {
    @Test
    void discoversRealV1ReflectionDescriptorsThroughPinnedLoopbackAddress() throws Exception {
        HealthStatusManager health = new HealthStatusManager();
        Server server = NettyServerBuilder.forPort(0)
                .addService(health.getHealthService())
                .addService(ProtoReflectionServiceV1.newInstance())
                .build()
                .start();
        try {
            GrpcServiceRecord service = new GrpcServiceRecord(
                    "grpc-health",
                    "health",
                    "127.0.0.1:" + server.getPort(),
                    null,
                    true,
                    false,
                    null,
                    null,
                    null,
                    List.of(),
                    5_000L,
                    4L * 1024 * 1024,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    0L);
            GrpcReflectionClient client =
                    new GrpcReflectionClient(new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            GrpcDiscoverySnapshot snapshot = client.discover(service);

            assertThat(snapshot.reachable()).isTrue();
            assertThat(snapshot.descriptorSetBase64()).isNotBlank();
            assertThat(snapshot.methods())
                    .extracting(GrpcMethodDefinition::fullName)
                    .contains("grpc.health.v1.Health.Check", "grpc.health.v1.Health.Watch");
            GrpcMethodDefinition watch = snapshot.methods().stream()
                    .filter(m -> m.fullName().endsWith(".Watch"))
                    .findFirst()
                    .orElseThrow();
            assertThat(watch.clientStreaming()).isFalse();
            assertThat(watch.serverStreaming()).isTrue();
        } finally {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
