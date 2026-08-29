package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.util.JsonFormat;
import io.grpc.CallOptions;
import io.grpc.MethodDescriptor;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Executes unary RPCs from a durable reflection snapshot using DynamicMessage. */
public final class GrpcDynamicInvoker implements GrpcUnaryInvoker {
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
        if (definition.clientStreaming() || definition.serverStreaming()) {
            throw new IllegalArgumentException("Only unary gRPC methods are supported by this invocation path");
        }

        GrpcDescriptorResolver.ResolvedMethod resolved = descriptors.resolve(snapshot, definition);
        DynamicMessage.Builder request = DynamicMessage.newBuilder(resolved.method().getInputType());
        String json = arguments == null || arguments.isNull() ? "{}" : arguments.toString();
        try { JsonFormat.parser().merge(json, request); }
        catch (Exception e) { throw new IllegalArgumentException("Invalid gRPC tool arguments", e); }

        MethodDescriptor<DynamicMessage, DynamicMessage> rpc = MethodDescriptor
                .<DynamicMessage, DynamicMessage>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(MethodDescriptor.generateFullMethodName(
                        resolved.service().getFullName(), resolved.method().getName()))
                .setRequestMarshaller(ProtoUtils.marshaller(
                        DynamicMessage.getDefaultInstance(resolved.method().getInputType())))
                .setResponseMarshaller(ProtoUtils.marshaller(
                        DynamicMessage.getDefaultInstance(resolved.method().getOutputType())))
                .build();

        long timeoutMs = service.timeoutMs() == null ? DEFAULT_TIMEOUT_MS : service.timeoutMs();
        long maxMessageBytes = service.maxMessageBytes() == null ? DEFAULT_MAX_MESSAGE_BYTES : service.maxMessageBytes();
        try (GrpcChannelFactory.OpenChannel opened = channels.open(service, maxMessageBytes)) {
            DynamicMessage response = ClientCalls.blockingUnaryCall(opened.calls(), rpc,
                    CallOptions.DEFAULT.withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS), request.build());
            return JSON.readTree(JsonFormat.printer().print(response));
        } catch (StatusRuntimeException e) {
            String code = e.getStatus().getCode().name();
            throw new GrpcInvocationException(code, "gRPC upstream returned " + code, e);
        } catch (GrpcReflectionException e) {
            throw new GrpcInvocationException("INTERNAL", "gRPC channel setup failed", e);
        }
    }
}
