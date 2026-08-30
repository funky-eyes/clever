from pathlib import Path

Path('core/src/main/java/icu/funkye/clever/grpc/GrpcServerStreamingInvoker.java').write_text(r'''package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;

/** Testable transport boundary for one bounded server-streaming RPC. */
public interface GrpcServerStreamingInvoker {
    StreamCall invokeServerStream(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot,
                                  GrpcMethodDefinition definition, JsonNode arguments,
                                  Listener listener) throws Exception;

    interface Listener {
        void onNext(JsonNode message);
        void onCompleted();
        void onError(String statusCode);
    }

    interface StreamCall extends AutoCloseable {
        void cancel();
        @Override default void close() { cancel(); }
    }
}
''')

path = Path('core/src/main/java/icu/funkye/clever/grpc/GrpcDynamicInvoker.java')
path.write_text(r'''package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.util.JsonFormat;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.StreamObserver;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Executes unary and server-streaming RPCs from durable reflection snapshots using DynamicMessage. */
public final class GrpcDynamicInvoker implements GrpcUnaryInvoker, GrpcServerStreamingInvoker {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DEFAULT_TIMEOUT_MS = 30_000L;
    private static final long DEFAULT_MAX_MESSAGE_BYTES = 16L * 1024 * 1024;
    private final GrpcChannelFactory channels;
    private final GrpcDescriptorResolver descriptors = new GrpcDescriptorResolver();

    public GrpcDynamicInvoker(UpstreamTargetPolicy targetPolicy) {
        this.channels = new GrpcChannelFactory(targetPolicy);
    }

    @Override
    public JsonNode invokeUnary(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot,
                                GrpcMethodDefinition definition, JsonNode arguments) throws Exception {
        PreparedCall prepared = prepare(service, snapshot, definition, arguments);
        if (definition.clientStreaming() || definition.serverStreaming()) {
            throw new IllegalArgumentException("Only unary gRPC methods are supported by this invocation path");
        }
        MethodDescriptor<DynamicMessage, DynamicMessage> rpc = methodDescriptor(prepared.resolved(), MethodDescriptor.MethodType.UNARY);
        try (GrpcChannelFactory.OpenChannel opened = channels.open(service, maxMessageBytes(service))) {
            DynamicMessage response = ClientCalls.blockingUnaryCall(opened.calls(), rpc,
                    CallOptions.DEFAULT.withDeadlineAfter(timeoutMs(service), TimeUnit.MILLISECONDS), prepared.request());
            return JSON.readTree(JsonFormat.printer().print(response));
        } catch (StatusRuntimeException e) {
            String code = e.getStatus().getCode().name();
            throw new GrpcInvocationException(code, "gRPC upstream returned " + code, e);
        } catch (GrpcReflectionException e) {
            throw new GrpcInvocationException("INTERNAL", "gRPC channel setup failed", e);
        }
    }

    @Override
    public StreamCall invokeServerStream(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot,
                                         GrpcMethodDefinition definition, JsonNode arguments,
                                         Listener listener) throws Exception {
        Objects.requireNonNull(listener, "listener");
        PreparedCall prepared = prepare(service, snapshot, definition, arguments);
        if (definition.clientStreaming() || !definition.serverStreaming()) {
            throw new IllegalArgumentException("Only server-streaming gRPC methods are supported by this invocation path");
        }
        MethodDescriptor<DynamicMessage, DynamicMessage> rpc = methodDescriptor(
                prepared.resolved(), MethodDescriptor.MethodType.SERVER_STREAMING);
        final GrpcChannelFactory.OpenChannel opened;
        try {
            opened = channels.open(service, maxMessageBytes(service));
        } catch (GrpcReflectionException e) {
            throw new GrpcInvocationException("INTERNAL", "gRPC channel setup failed", e);
        }
        ClientCall<DynamicMessage, DynamicMessage> call = opened.calls().newCall(rpc,
                CallOptions.DEFAULT.withDeadlineAfter(timeoutMs(service), TimeUnit.MILLISECONDS));
        AtomicBoolean terminal = new AtomicBoolean();
        AtomicBoolean closed = new AtomicBoolean();
        Runnable closeChannel = () -> {
            if (closed.compareAndSet(false, true)) opened.close();
        };
        try {
            ClientCalls.asyncServerStreamingCall(call, prepared.request(), new StreamObserver<>() {
                @Override
                public void onNext(DynamicMessage value) {
                    if (terminal.get()) return;
                    try {
                        listener.onNext(JSON.readTree(JsonFormat.printer().print(value)));
                    } catch (Throwable failure) {
                        if (terminal.compareAndSet(false, true)) {
                            call.cancel("Clever rejected an invalid gRPC stream response", failure);
                            try { listener.onError("INTERNAL"); } finally { closeChannel.run(); }
                        }
                    }
                }

                @Override
                public void onError(Throwable failure) {
                    if (!terminal.compareAndSet(false, true)) return;
                    String code = Status.fromThrowable(failure).getCode().name();
                    try { listener.onError(code); } finally { closeChannel.run(); }
                }

                @Override
                public void onCompleted() {
                    if (!terminal.compareAndSet(false, true)) return;
                    try { listener.onCompleted(); } finally { closeChannel.run(); }
                }
            });
        } catch (Throwable failure) {
            terminal.set(true);
            call.cancel("Clever failed to start gRPC server stream", failure);
            closeChannel.run();
            throw failure;
        }
        return () -> {
            if (terminal.compareAndSet(false, true)) call.cancel("Cancelled by Clever", null);
            closeChannel.run();
        };
    }

    private PreparedCall prepare(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot,
                                 GrpcMethodDefinition definition, JsonNode arguments) throws Exception {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(definition, "definition");
        if (!service.enabled()) throw new IllegalArgumentException("gRPC service is disabled");
        if (!service.id().equals(snapshot.serviceId()) || snapshot.configVersion() != service.version()) {
            throw new IllegalStateException("gRPC discovery snapshot is stale");
        }
        if (!snapshot.reachable()) throw new IllegalStateException("gRPC discovery snapshot is unreachable");
        GrpcMethodDefinition persisted = snapshot.methods().stream()
                .filter(method -> method.fullName().equals(definition.fullName()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("gRPC method is not present in the discovery snapshot"));
        if (!persisted.equals(definition)) throw new IllegalStateException("gRPC method metadata is inconsistent");
        GrpcDescriptorResolver.ResolvedMethod resolved = descriptors.resolve(snapshot, definition);
        DynamicMessage.Builder request = DynamicMessage.newBuilder(resolved.method().getInputType());
        String json = arguments == null || arguments.isNull() ? "{}" : arguments.toString();
        try { JsonFormat.parser().merge(json, request); }
        catch (Exception e) { throw new IllegalArgumentException("Invalid gRPC tool arguments", e); }
        return new PreparedCall(resolved, request.build());
    }

    private static MethodDescriptor<DynamicMessage, DynamicMessage> methodDescriptor(
            GrpcDescriptorResolver.ResolvedMethod resolved, MethodDescriptor.MethodType type) {
        return MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(type)
                .setFullMethodName(MethodDescriptor.generateFullMethodName(
                        resolved.service().getFullName(), resolved.method().getName()))
                .setRequestMarshaller(ProtoUtils.marshaller(
                        DynamicMessage.getDefaultInstance(resolved.method().getInputType())))
                .setResponseMarshaller(ProtoUtils.marshaller(
                        DynamicMessage.getDefaultInstance(resolved.method().getOutputType())))
                .build();
    }

    private static long timeoutMs(GrpcServiceRecord service) {
        return service.timeoutMs() == null ? DEFAULT_TIMEOUT_MS : service.timeoutMs();
    }

    private static long maxMessageBytes(GrpcServiceRecord service) {
        return service.maxMessageBytes() == null ? DEFAULT_MAX_MESSAGE_BYTES : service.maxMessageBytes();
    }

    private record PreparedCall(GrpcDescriptorResolver.ResolvedMethod resolved, DynamicMessage request) {}
}
''')

path = Path('core/src/test/java/icu/funkye/clever/grpc/GrpcDynamicInvokerTest.java')
text = path.read_text()
text = text.replace('import java.util.Set;\n', 'import java.util.Set;\nimport java.util.concurrent.CountDownLatch;\nimport java.util.concurrent.TimeUnit;\nimport java.util.concurrent.atomic.AtomicReference;\n')
old = '''            assertThat(watch.serverStreaming()).isTrue();
            assertThatThrownBy(() -> invoker.invokeUnary(service, snapshot, watch, JSON.createObjectNode()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Only unary");

            GrpcDiscoverySnapshot stale = new GrpcDiscoverySnapshot(snapshot.serviceId(), 6L, true,
'''
new = '''            assertThat(watch.serverStreaming()).isTrue();
            assertThatThrownBy(() -> invoker.invokeUnary(service, snapshot, watch, JSON.createObjectNode()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Only unary");

            CountDownLatch firstMessage = new CountDownLatch(1);
            AtomicReference<JsonNode> streamed = new AtomicReference<>();
            AtomicReference<String> streamFailure = new AtomicReference<>();
            GrpcServerStreamingInvoker.StreamCall stream = invoker.invokeServerStream(
                    service, snapshot, watch, JSON.createObjectNode().put("service", "payments"),
                    new GrpcServerStreamingInvoker.Listener() {
                        @Override public void onNext(JsonNode message) { streamed.set(message); firstMessage.countDown(); }
                        @Override public void onCompleted() { }
                        @Override public void onError(String statusCode) { streamFailure.set(statusCode); firstMessage.countDown(); }
                    });
            try {
                assertThat(firstMessage.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(streamFailure.get()).isNull();
                assertThat(streamed.get()).isNotNull();
                assertThat(streamed.get().path("status").asText()).isEqualTo("SERVING");
            } finally {
                stream.cancel();
            }

            assertThatThrownBy(() -> invoker.invokeServerStream(service, snapshot, check, JSON.createObjectNode(),
                    new GrpcServerStreamingInvoker.Listener() {
                        @Override public void onNext(JsonNode message) { }
                        @Override public void onCompleted() { }
                        @Override public void onError(String statusCode) { }
                    })).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("server-streaming");

            GrpcDiscoverySnapshot stale = new GrpcDiscoverySnapshot(snapshot.serviceId(), 6L, true,
'''
if old not in text: raise SystemExit('GrpcDynamicInvokerTest anchor not found')
text = text.replace(old, new, 1)
path.write_text(text)
