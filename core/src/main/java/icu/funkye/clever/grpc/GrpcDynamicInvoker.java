package icu.funkye.clever.grpc;

import com.google.protobuf.DynamicMessage;
import com.google.protobuf.util.JsonFormat;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.StreamObserver;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Executes unary and server-streaming RPCs from durable reflection snapshots using DynamicMessage. */
public final class GrpcDynamicInvoker implements GrpcUnaryInvoker, GrpcServerStreamingInvoker {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long DEFAULT_TIMEOUT_MS = 30_000L;
    private static final long DEFAULT_MAX_MESSAGE_BYTES = 16L * 1024 * 1024;
    private final GrpcChannelFactory channels;
    private final GrpcDescriptorResolver descriptors = new GrpcDescriptorResolver();

    public GrpcDynamicInvoker(UpstreamTargetPolicy targetPolicy) {
        this.channels = new GrpcChannelFactory(targetPolicy);
    }

    @Override
    public JsonNode invokeUnary(
            GrpcServiceRecord service,
            GrpcDiscoverySnapshot snapshot,
            GrpcMethodDefinition definition,
            JsonNode arguments)
            throws Exception {
        return invokeUnary(service, snapshot, definition, arguments, null);
    }

    @Override
    public JsonNode invokeUnary(
            GrpcServiceRecord service,
            GrpcDiscoverySnapshot snapshot,
            GrpcMethodDefinition definition,
            JsonNode arguments,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        PreparedCall prepared = prepare(service, snapshot, definition, arguments);
        if (definition.clientStreaming() || definition.serverStreaming()) {
            throw new IllegalArgumentException("Only unary gRPC methods are supported by this invocation path");
        }
        MethodDescriptor<DynamicMessage, DynamicMessage> rpc =
                methodDescriptor(prepared.resolved(), MethodDescriptor.MethodType.UNARY);
        final GrpcChannelFactory.OpenChannel opened;
        try {
            opened = channels.open(service, maxMessageBytes(service));
        } catch (GrpcReflectionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcDynamicInvoker.java:63", e);
            throw new GrpcInvocationException("INTERNAL", "gRPC channel setup failed", e);
        }
        try (opened) {
            if (beforeDispatch != null) beforeDispatch.check();
            try {
                DynamicMessage response = ClientCalls.blockingUnaryCall(
                        opened.calls(),
                        rpc,
                        CallOptions.DEFAULT.withDeadlineAfter(timeoutMs(service), TimeUnit.MILLISECONDS),
                        prepared.request());
                return JSON.readTree(JsonFormat.printer().print(response));
            } catch (StatusRuntimeException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/grpc/GrpcDynamicInvoker.java:77", e);
                String code = e.getStatus().getCode().name();
                throw new GrpcInvocationException(code, "gRPC upstream returned " + code, e);
            }
        }
    }

    @Override
    public StreamCall invokeServerStream(
            GrpcServiceRecord service,
            GrpcDiscoverySnapshot snapshot,
            GrpcMethodDefinition definition,
            JsonNode arguments,
            Listener listener)
            throws Exception {
        Objects.requireNonNull(listener, "listener");
        PreparedCall prepared = prepare(service, snapshot, definition, arguments);
        if (definition.clientStreaming() || !definition.serverStreaming()) {
            throw new IllegalArgumentException(
                    "Only server-streaming gRPC methods are supported by this invocation path");
        }
        MethodDescriptor<DynamicMessage, DynamicMessage> rpc =
                methodDescriptor(prepared.resolved(), MethodDescriptor.MethodType.SERVER_STREAMING);
        final GrpcChannelFactory.OpenChannel opened;
        try {
            opened = channels.open(service, maxMessageBytes(service));
        } catch (GrpcReflectionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcDynamicInvoker.java:105", e);
            throw new GrpcInvocationException("INTERNAL", "gRPC channel setup failed", e);
        }
        ClientCall<DynamicMessage, DynamicMessage> call = opened.calls()
                .newCall(rpc, CallOptions.DEFAULT.withDeadlineAfter(timeoutMs(service), TimeUnit.MILLISECONDS));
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
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/grpc/GrpcDynamicInvoker.java:124", failure);
                        if (terminal.compareAndSet(false, true)) {
                            call.cancel("Clever rejected an invalid gRPC stream response", failure);
                            try {
                                listener.onError("INTERNAL");
                            } finally {
                                closeChannel.run();
                            }
                        }
                    }
                }

                @Override
                public void onError(Throwable failure) {
                    if (!terminal.compareAndSet(false, true)) return;
                    String code = Status.fromThrowable(failure).getCode().name();
                    try {
                        listener.onError(code);
                    } finally {
                        closeChannel.run();
                    }
                }

                @Override
                public void onCompleted() {
                    if (!terminal.compareAndSet(false, true)) return;
                    try {
                        listener.onCompleted();
                    } finally {
                        closeChannel.run();
                    }
                }
            });
        } catch (Throwable failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcDynamicInvoker.java:159", failure);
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

    private PreparedCall prepare(
            GrpcServiceRecord service,
            GrpcDiscoverySnapshot snapshot,
            GrpcMethodDefinition definition,
            JsonNode arguments)
            throws Exception {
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
                .findFirst()
                .orElseThrow(
                        () -> new IllegalArgumentException("gRPC method is not present in the discovery snapshot"));
        if (!persisted.equals(definition)) throw new IllegalStateException("gRPC method metadata is inconsistent");
        GrpcDescriptorResolver.ResolvedMethod resolved = descriptors.resolve(snapshot, definition);
        DynamicMessage.Builder request =
                DynamicMessage.newBuilder(resolved.method().getInputType());
        String json = arguments == null || arguments.isNull() ? "{}" : arguments.toString();
        try {
            JsonFormat.parser().merge(json, request);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcDynamicInvoker.java:199", e);
            throw new IllegalArgumentException("Invalid gRPC tool arguments", e);
        }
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
