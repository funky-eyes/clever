from pathlib import Path


def write(path: str, content: str) -> None:
    p = Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content, encoding='utf-8')


def replace(path: str, old: str, new: str) -> None:
    p = Path(path)
    text = p.read_text(encoding='utf-8')
    if old not in text:
        raise SystemExit(f'anchor not found in {path}: {old[:120]!r}')
    p.write_text(text.replace(old, new, 1), encoding='utf-8')


write('core/src/main/java/icu/funkye/clever/grpc/GrpcChannelFactory.java', r'''package icu.funkye.clever.grpc;

import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import java.io.File;
import java.net.InetSocketAddress;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Shared DNS-pinned gRPC channel construction for reflection and dynamic invocation. */
final class GrpcChannelFactory {
    private final UpstreamTargetPolicy targetPolicy;

    GrpcChannelFactory(UpstreamTargetPolicy targetPolicy) {
        this.targetPolicy = targetPolicy;
    }

    OpenChannel open(GrpcServiceRecord service, long requestedMaxInboundBytes) throws GrpcReflectionException {
        GrpcTarget target = GrpcTarget.parse(service.target());
        UpstreamTargetPolicy.ValidatedHostPort validated;
        try { validated = targetPolicy.resolveHostPort(target.host(), target.port()); }
        catch (IllegalArgumentException e) { throw new GrpcReflectionException("gRPC target rejected by outbound policy", e); }
        if (requestedMaxInboundBytes <= 0 || requestedMaxInboundBytes > Integer.MAX_VALUE) {
            throw new GrpcReflectionException("gRPC inbound message limit is invalid");
        }
        long configured = service.maxMessageBytes() == null ? requestedMaxInboundBytes : service.maxMessageBytes();
        long bounded = Math.min(configured, requestedMaxInboundBytes);
        if (bounded <= 0 || bounded > Integer.MAX_VALUE) {
            throw new GrpcReflectionException("gRPC inbound message limit is invalid");
        }

        // Connect to the exact DNS answer that passed policy. Keep the original host as authority/SNI.
        InetSocketAddress pinned = new InetSocketAddress(validated.addresses().getFirst(), target.port());
        NettyChannelBuilder builder = NettyChannelBuilder.forAddress(pinned)
                .overrideAuthority(target.authority())
                .maxInboundMessageSize((int) bounded);
        try {
            if (!service.tlsEnabled()) builder.usePlaintext();
            else {
                var ssl = GrpcSslContexts.forClient();
                String cert = service.tlsCertPath();
                String key = service.tlsKeyPath();
                if (key != null && cert == null) throw new GrpcReflectionException("gRPC TLS key requires a certificate path");
                if (cert != null && key != null) ssl.keyManager(new File(cert), new File(key));
                else if (cert != null) ssl.trustManager(new File(cert));
                builder.sslContext(ssl.build());
            }
            ManagedChannel managed = builder.build();
            return new OpenChannel(managed, attachMetadata(managed, service.grpcMetadata()));
        } catch (GrpcReflectionException e) {
            throw e;
        } catch (Exception e) {
            throw new GrpcReflectionException("gRPC channel configuration failed", e);
        }
    }

    private static Channel attachMetadata(Channel channel, com.fasterxml.jackson.databind.JsonNode configured)
            throws GrpcReflectionException {
        if (configured == null || configured.isNull() || configured.isEmpty()) return channel;
        Metadata metadata = new Metadata();
        var fields = configured.fields();
        while (fields.hasNext()) {
            Map.Entry<String, com.fasterxml.jackson.databind.JsonNode> entry = fields.next();
            String key = entry.getKey();
            String value = entry.getValue().asText();
            try {
                if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
                    metadata.put(Metadata.Key.of(key, Metadata.BINARY_BYTE_MARSHALLER), Base64.getDecoder().decode(value));
                } else {
                    metadata.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), value);
                }
            } catch (IllegalArgumentException e) {
                throw new GrpcReflectionException("invalid gRPC metadata", e);
            }
        }
        return ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(metadata));
    }

    record OpenChannel(ManagedChannel managed, Channel calls) implements AutoCloseable {
        @Override public void close() {
            managed.shutdownNow();
            try { managed.awaitTermination(2, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }
}
''')

# Refactor reflection to the same channel factory. The behavioral code stays unchanged.
p = Path('core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionClient.java')
text = p.read_text(encoding='utf-8')
for line in [
    'import io.grpc.ClientInterceptors;\n', 'import io.grpc.ManagedChannel;\n', 'import io.grpc.Metadata;\n',
    'import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;\n',
    'import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;\n',
    'import io.grpc.stub.MetadataUtils;\n', 'import java.io.File;\n', 'import java.net.InetSocketAddress;\n',
    'import java.util.Map;\n']:
    text = text.replace(line, '')
text = text.replace('    private final UpstreamTargetPolicy targetPolicy;\n', '    private final GrpcChannelFactory channels;\n')
text = text.replace('        this.targetPolicy = targetPolicy;\n', '        this.channels = new GrpcChannelFactory(targetPolicy);\n')
old_start = '''        GrpcTarget target = GrpcTarget.parse(service.target());
        UpstreamTargetPolicy.ValidatedHostPort validated;
        try { validated = targetPolicy.resolveHostPort(target.host(), target.port()); }
        catch (IllegalArgumentException e) { throw new GrpcReflectionException("gRPC target rejected by outbound policy", e); }

        long timeoutMillis = service.timeoutMs() == null ? 30_000L : service.timeoutMs();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        ManagedChannel managed = null;
        try {
            managed = channel(service, target, validated);
            Channel calls = attachMetadata(managed, service.grpcMetadata());
'''
new_start = '''        long timeoutMillis = service.timeoutMs() == null ? 30_000L : service.timeoutMs();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        try (GrpcChannelFactory.OpenChannel opened = channels.open(service, MAX_DESCRIPTOR_BYTES)) {
            Channel calls = opened.calls();
'''
if old_start not in text:
    raise SystemExit('reflection channel-open anchor not found')
text = text.replace(old_start, new_start, 1)
old_finally = '''        } catch (GrpcReflectionException e) {
            throw e;
        } catch (Exception e) {
            throw new GrpcReflectionException("gRPC reflection transport failed", e);
        } finally {
            if (managed != null) {
                managed.shutdownNow();
                try { managed.awaitTermination(2, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private ManagedChannel channel(GrpcServiceRecord service, GrpcTarget target,
                                   UpstreamTargetPolicy.ValidatedHostPort validated) throws Exception {
        // Connect directly to the address that passed SSRF validation. The original hostname remains the
        // authority/SNI value, eliminating the second-DNS-lookup rebinding window on this Netty path.
        InetSocketAddress pinned = new InetSocketAddress(validated.addresses().getFirst(), target.port());
        NettyChannelBuilder builder = NettyChannelBuilder.forAddress(pinned)
                .overrideAuthority(target.authority())
                .maxInboundMessageSize(Math.toIntExact(Math.min(service.maxMessageBytes(), MAX_DESCRIPTOR_BYTES)));
        if (!service.tlsEnabled()) return builder.usePlaintext().build();

        var ssl = GrpcSslContexts.forClient();
        String cert = service.tlsCertPath();
        String key = service.tlsKeyPath();
        if (key != null && cert == null) throw new GrpcReflectionException("gRPC TLS key requires a certificate path");
        if (cert != null && key != null) ssl.keyManager(new File(cert), new File(key));
        else if (cert != null) ssl.trustManager(new File(cert));
        return builder.sslContext(ssl.build()).build();
    }

    private static Channel attachMetadata(Channel channel, com.fasterxml.jackson.databind.JsonNode configured)
            throws GrpcReflectionException {
        if (configured == null || configured.isNull() || configured.isEmpty()) return channel;
        Metadata metadata = new Metadata();
        var fields = configured.fields();
        while (fields.hasNext()) {
            Map.Entry<String, com.fasterxml.jackson.databind.JsonNode> entry = fields.next();
            String key = entry.getKey();
            String value = entry.getValue().asText();
            try {
                if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
                    metadata.put(Metadata.Key.of(key, Metadata.BINARY_BYTE_MARSHALLER), Base64.getDecoder().decode(value));
                } else {
                    metadata.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), value);
                }
            } catch (IllegalArgumentException e) {
                throw new GrpcReflectionException("invalid gRPC metadata", e);
            }
        }
        return ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(metadata));
    }
'''
new_finally = '''        } catch (GrpcReflectionException e) {
            throw e;
        } catch (Exception e) {
            throw new GrpcReflectionException("gRPC reflection transport failed", e);
        }
    }
'''
if old_finally not in text:
    raise SystemExit('reflection channel-method removal anchor not found')
p.write_text(text.replace(old_finally, new_finally, 1), encoding='utf-8')

write('core/src/main/java/icu/funkye/clever/grpc/GrpcDescriptorResolver.java', r'''package icu.funkye.clever.grpc;

import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** Rehydrates the durable reflection snapshot into protobuf runtime descriptors without generated application classes. */
final class GrpcDescriptorResolver {
    private static final int MAX_DESCRIPTOR_BYTES = 8 * 1024 * 1024;
    private static final int MAX_B64_CHARS = 12 * 1024 * 1024;

    ResolvedMethod resolve(GrpcDiscoverySnapshot snapshot, GrpcMethodDefinition expected) throws GrpcReflectionException {
        String encoded = snapshot.descriptorSetB64();
        if (encoded == null || encoded.isBlank() || encoded.length() > MAX_B64_CHARS) {
            throw new GrpcReflectionException("gRPC descriptor snapshot is missing or oversized");
        }
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(encoded); }
        catch (IllegalArgumentException e) { throw new GrpcReflectionException("gRPC descriptor snapshot is invalid", e); }
        if (bytes.length > MAX_DESCRIPTOR_BYTES) throw new GrpcReflectionException("gRPC descriptor snapshot is oversized");
        final FileDescriptorSet set;
        try { set = FileDescriptorSet.parseFrom(bytes); }
        catch (Exception e) { throw new GrpcReflectionException("gRPC descriptor snapshot is invalid", e); }

        LinkedHashMap<String, FileDescriptorProto> protos = new LinkedHashMap<>();
        for (FileDescriptorProto proto : set.getFileList()) {
            FileDescriptorProto previous = protos.putIfAbsent(proto.getName(), proto);
            if (previous != null && !previous.equals(proto)) {
                throw new GrpcReflectionException("gRPC descriptor snapshot contains conflicting files");
            }
        }
        HashMap<String, Descriptors.FileDescriptor> built = new HashMap<>();
        for (String name : protos.keySet()) build(name, protos, built, new java.util.LinkedHashSet<>());
        Descriptors.ServiceDescriptor service = null;
        for (Descriptors.FileDescriptor file : built.values()) {
            for (Descriptors.ServiceDescriptor candidate : file.getServices()) {
                if (candidate.getFullName().equals(expected.serviceName())) {
                    service = candidate;
                    break;
                }
            }
            if (service != null) break;
        }
        if (service == null) throw new GrpcReflectionException("gRPC service descriptor is missing");
        Descriptors.MethodDescriptor method = service.findMethodByName(expected.methodName());
        if (method == null) throw new GrpcReflectionException("gRPC method descriptor is missing");
        if (!method.getInputType().getFullName().equals(expected.inputType())
                || !method.getOutputType().getFullName().equals(expected.outputType())
                || method.isClientStreaming() != expected.clientStreaming()
                || method.isServerStreaming() != expected.serverStreaming()) {
            throw new GrpcReflectionException("gRPC method snapshot does not match descriptor set");
        }
        return new ResolvedMethod(service, method);
    }

    private static Descriptors.FileDescriptor build(String name, Map<String, FileDescriptorProto> protos,
                                                     Map<String, Descriptors.FileDescriptor> built,
                                                     java.util.Set<String> stack) throws GrpcReflectionException {
        Descriptors.FileDescriptor ready = built.get(name);
        if (ready != null) return ready;
        if (!stack.add(name)) throw new GrpcReflectionException("cyclic protobuf descriptor dependency");
        FileDescriptorProto proto = protos.get(name);
        if (proto == null) throw new GrpcReflectionException("protobuf descriptor dependency is missing");
        Descriptors.FileDescriptor[] dependencies = new Descriptors.FileDescriptor[proto.getDependencyCount()];
        for (int i = 0; i < dependencies.length; i++) {
            dependencies[i] = build(proto.getDependency(i), protos, built, stack);
        }
        stack.remove(name);
        try {
            Descriptors.FileDescriptor file = Descriptors.FileDescriptor.buildFrom(proto, dependencies);
            built.put(name, file);
            return file;
        } catch (Descriptors.DescriptorValidationException e) {
            throw new GrpcReflectionException("protobuf descriptor snapshot failed validation", e);
        }
    }

    record ResolvedMethod(Descriptors.ServiceDescriptor service, Descriptors.MethodDescriptor method) {}
}
''')

write('core/src/main/java/icu/funkye/clever/grpc/GrpcInvocationException.java', r'''package icu.funkye.clever.grpc;

/** Sanitized dynamic-invocation failure; upstream status descriptions are intentionally not propagated. */
public final class GrpcInvocationException extends Exception {
    private final String statusCode;

    public GrpcInvocationException(String statusCode, String message, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
    }

    public String statusCode() { return statusCode; }
}
''')

write('core/src/main/java/icu/funkye/clever/grpc/GrpcDynamicInvoker.java', r'''package icu.funkye.clever.grpc;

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
public final class GrpcDynamicInvoker {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DEFAULT_TIMEOUT_MS = 30_000L;
    private static final long DEFAULT_MAX_MESSAGE_BYTES = 16L * 1024 * 1024;
    private final GrpcChannelFactory channels;
    private final GrpcDescriptorResolver descriptors = new GrpcDescriptorResolver();

    public GrpcDynamicInvoker(UpstreamTargetPolicy targetPolicy) {
        this.channels = new GrpcChannelFactory(targetPolicy);
    }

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
''')

write('core/src/test/java/icu/funkye/clever/grpc/GrpcDynamicInvokerTest.java', r'''package icu.funkye.clever.grpc;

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
                    snapshot.serviceCount(), snapshot.methods(), snapshot.descriptorSetB64(), snapshot.lastReflection());
            assertThatThrownBy(() -> invoker.invokeUnary(service, stale, check, JSON.createObjectNode()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("stale");
        } finally {
            server.shutdownNow();
            server.awaitTermination();
        }
    }
}
''')
