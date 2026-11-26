package icu.funkye.clever.grpc;

import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.protobuf.services.ProtoReflectionServiceV1;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GrpcDynamicInvokerTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void invokesUnaryRpcFromDurableReflectionSnapshotAndRejectsStreamingOrStaleState() throws Exception {
        HealthStatusManager health = new HealthStatusManager();
        AtomicInteger requests = new AtomicInteger();
        health.setStatus("payments", ServingStatus.SERVING);
        Server server = NettyServerBuilder.forPort(0)
                .addService(ServerInterceptors.intercept(health.getHealthService(), new io.grpc.ServerInterceptor() {
                    @Override
                    public <ReqT, RespT> io.grpc.ServerCall.Listener<ReqT> interceptCall(
                            io.grpc.ServerCall<ReqT, RespT> call,
                            io.grpc.Metadata headers,
                            io.grpc.ServerCallHandler<ReqT, RespT> next) {
                        requests.incrementAndGet();
                        return next.startCall(call, headers);
                    }
                }))
                .addService(ProtoReflectionServiceV1.newInstance())
                .build()
                .start();
        try {
            GrpcServiceRecord service = new GrpcServiceRecord(
                    "g1",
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
                    Visibility.PRIVATE,
                    null,
                    "u1",
                    1L,
                    1L,
                    7L);
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GrpcDiscoverySnapshot snapshot = new GrpcReflectionClient(policy).discover(service);
            GrpcDynamicInvoker invoker = new GrpcDynamicInvoker(policy);
            GrpcMethodDefinition check = snapshot.methods().stream()
                    .filter(method -> method.serviceName().equals("grpc.health.v1.Health")
                            && method.methodName().equals("Check"))
                    .findFirst()
                    .orElseThrow();

            var rejected = new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
            assertThatThrownBy(() -> invoker.invokeUnary(service, snapshot, check, JSON.createObjectNode(), () -> {
                        throw rejected;
                    }))
                    .isSameAs(rejected);
            assertThat(requests).hasValue(0);

            assertThat(invoker.invokeUnary(
                                    service,
                                    snapshot,
                                    check,
                                    JSON.createObjectNode().put("service", "payments"))
                            .path("status")
                            .asText())
                    .isEqualTo("SERVING");
            assertThat(requests).hasValue(1);

            GrpcMethodDefinition watch = snapshot.methods().stream()
                    .filter(method -> method.serviceName().equals("grpc.health.v1.Health")
                            && method.methodName().equals("Watch"))
                    .findFirst()
                    .orElseThrow();
            assertThat(watch.serverStreaming()).isTrue();
            assertThatThrownBy(() -> invoker.invokeUnary(service, snapshot, watch, JSON.createObjectNode()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Only unary");

            CountDownLatch firstMessage = new CountDownLatch(1);
            AtomicReference<JsonNode> streamed = new AtomicReference<>();
            AtomicReference<String> streamFailure = new AtomicReference<>();
            GrpcServerStreamingInvoker.StreamCall stream = invoker.invokeServerStream(
                    service,
                    snapshot,
                    watch,
                    JSON.createObjectNode().put("service", "payments"),
                    new GrpcServerStreamingInvoker.Listener() {
                        @Override
                        public void onNext(JsonNode message) {
                            streamed.set(message);
                            firstMessage.countDown();
                        }

                        @Override
                        public void onCompleted() {}

                        @Override
                        public void onError(String statusCode) {
                            streamFailure.set(statusCode);
                            firstMessage.countDown();
                        }
                    });
            try {
                assertThat(firstMessage.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(streamFailure.get()).isNull();
                assertThat(streamed.get()).isNotNull();
                assertThat(streamed.get().path("status").asText()).isEqualTo("SERVING");
            } finally {
                stream.cancel();
            }

            assertThatThrownBy(() -> invoker.invokeServerStream(
                            service,
                            snapshot,
                            check,
                            JSON.createObjectNode(),
                            new GrpcServerStreamingInvoker.Listener() {
                                @Override
                                public void onNext(JsonNode message) {}

                                @Override
                                public void onCompleted() {}

                                @Override
                                public void onError(String statusCode) {}
                            }))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("server-streaming");

            GrpcDiscoverySnapshot stale = new GrpcDiscoverySnapshot(
                    snapshot.serviceId(),
                    6L,
                    true,
                    snapshot.serviceCount(),
                    snapshot.methods(),
                    snapshot.descriptorSetBase64(),
                    snapshot.lastReflection());
            assertThatThrownBy(() -> invoker.invokeUnary(service, stale, check, JSON.createObjectNode()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stale");
        } finally {
            server.shutdownNow();
            server.awaitTermination();
        }
    }
}
