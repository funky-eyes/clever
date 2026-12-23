package icu.funkye.clever.grpc;

import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.protobuf.services.ProtoReflectionServiceV1;
import io.grpc.reflection.v1.ServerReflectionGrpc;
import io.grpc.reflection.v1.ServerReflectionRequest;
import io.grpc.reflection.v1.ServerReflectionResponse;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
            var service = loopbackRecord(server);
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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsReflectionStreamsThatEndBeforeTheServiceList(boolean unavailable) throws Exception {
        var requests = new AtomicInteger();
        var reflection = new ServerReflectionGrpc.ServerReflectionImplBase() {
            @Override
            public StreamObserver<ServerReflectionRequest> serverReflectionInfo(
                    StreamObserver<ServerReflectionResponse> response) {
                return new StreamObserver<>() {
                    @Override
                    public void onNext(ServerReflectionRequest request) {
                        requests.incrementAndGet();
                        if (unavailable)
                            response.onError(Status.UNAVAILABLE
                                    .withDescription("provider detail")
                                    .asException());
                        else response.onCompleted();
                    }

                    @Override
                    public void onError(Throwable t) {}

                    @Override
                    public void onCompleted() {}
                };
            }
        };
        var server =
                NettyServerBuilder.forPort(0).addService(reflection).build().start();
        try {
            var client = new GrpcReflectionClient(new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            var failure = assertThrows(GrpcReflectionException.class, () -> client.discover(loopbackRecord(server)));
            assertThat(failure).hasMessage("gRPC reflection RPC failed");
            assertThat(requests.get()).isOne();
            if (unavailable) {
                assertThat(failure.getCause())
                        .isInstanceOfSatisfying(StatusRuntimeException.class, status -> assertThat(
                                        status.getStatus().getCode())
                                .isEqualTo(Status.Code.UNAVAILABLE));
            } else {
                assertThat(failure.getCause())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("reflection stream completed without a response");
            }
        } finally {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static GrpcServiceRecord loopbackRecord(Server server) {
        return new GrpcServiceRecord(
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
    }
}
