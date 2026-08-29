package icu.funkye.clever.grpc;

import com.google.protobuf.ByteString;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.reflection.v1.ServerReflectionGrpc;
import io.grpc.reflection.v1.ServerReflectionRequest;
import io.grpc.reflection.v1.ServerReflectionResponse;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import java.io.File;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bounded gRPC v1 Server Reflection client with DNS-pinned, SSRF-validated connections. */
public final class GrpcReflectionClient {
    private static final int MAX_SERVICES = 256;
    private static final int MAX_DESCRIPTOR_BYTES = 8 * 1024 * 1024;
    private final UpstreamTargetPolicy targetPolicy;

    public GrpcReflectionClient(UpstreamTargetPolicy targetPolicy) {
        this.targetPolicy = targetPolicy;
    }

    public GrpcDiscoverySnapshot discover(GrpcServiceRecord service) throws GrpcReflectionException {
        if (!service.reflectionEnabled()) throw new GrpcReflectionException("gRPC reflection is disabled");
        GrpcTarget target = GrpcTarget.parse(service.target());
        UpstreamTargetPolicy.ValidatedHostPort validated;
        try { validated = targetPolicy.resolveHostPort(target.host(), target.port()); }
        catch (IllegalArgumentException e) { throw new GrpcReflectionException("gRPC target rejected by outbound policy", e); }

        long timeoutMillis = service.timeoutMs() == null ? 30_000L : service.timeoutMs();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        ManagedChannel managed = null;
        try {
            managed = channel(service, target, validated);
            Channel calls = attachMetadata(managed, service.grpcMetadata());
            ServerReflectionResponse listing = exchange(calls,
                    ServerReflectionRequest.newBuilder().setListServices("").build(), deadlineNanos);
            if (!listing.hasListServicesResponse()) throw new GrpcReflectionException("gRPC reflection did not return a service list");
            List<String> services = listing.getListServicesResponse().getServiceList().stream()
                    .map(v -> v.getName())
                    .filter(name -> !isReflectionService(name))
                    .distinct().sorted().toList();
            if (services.size() > MAX_SERVICES) throw new GrpcReflectionException("gRPC reflection service limit exceeded");

            LinkedHashMap<String, FileDescriptorProto> files = new LinkedHashMap<>();
            int totalBytes = 0;
            for (String serviceName : services) {
                ServerReflectionResponse response = exchange(calls,
                        ServerReflectionRequest.newBuilder().setFileContainingSymbol(serviceName).build(), deadlineNanos);
                if (!response.hasFileDescriptorResponse()) throw new GrpcReflectionException("gRPC reflection did not return descriptors");
                for (ByteString encoded : response.getFileDescriptorResponse().getFileDescriptorProtoList()) {
                    if (encoded.size() > MAX_DESCRIPTOR_BYTES) {
                        throw new GrpcReflectionException("gRPC reflection descriptor limit exceeded");
                    }
                    FileDescriptorProto file;
                    try { file = FileDescriptorProto.parseFrom(encoded); }
                    catch (Exception e) { throw new GrpcReflectionException("gRPC reflection returned an invalid descriptor", e); }
                    FileDescriptorProto previous = files.putIfAbsent(file.getName(), file);
                    if (previous != null && !previous.equals(file)) {
                        throw new GrpcReflectionException("gRPC reflection returned conflicting descriptors");
                    }
                    if (previous == null) {
                        if (totalBytes + encoded.size() > MAX_DESCRIPTOR_BYTES) {
                            throw new GrpcReflectionException("gRPC reflection descriptor limit exceeded");
                        }
                        totalBytes += encoded.size();
                    }
                }
            }
            List<FileDescriptorProto> orderedFiles = files.values().stream()
                    .sorted(Comparator.comparing(FileDescriptorProto::getName)).toList();
            FileDescriptorSet set = FileDescriptorSet.newBuilder().addAllFile(orderedFiles).build();
            GrpcDescriptorCatalog.CatalogResult catalog = GrpcDescriptorCatalog.build(set);
            List<GrpcMethodDefinition> orderedMethods = catalog.methods().stream()
                    .sorted(Comparator.comparing(GrpcMethodDefinition::fullName)).toList();
            String descriptorSet = Base64.getEncoder().encodeToString(set.toByteArray());
            return new GrpcDiscoverySnapshot(service.id(), service.version(), true,
                    catalog.serviceCount(), orderedMethods, descriptorSet, System.currentTimeMillis());
        } catch (GrpcReflectionException e) {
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

    private static ServerReflectionResponse exchange(Channel channel, ServerReflectionRequest request, long deadlineNanos)
            throws GrpcReflectionException {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) throw new GrpcReflectionException("gRPC reflection timed out");
        CompletableFuture<ServerReflectionResponse> future = new CompletableFuture<>();
        StreamObserver<ServerReflectionResponse> responseObserver = new StreamObserver<>() {
            private boolean received;
            @Override public void onNext(ServerReflectionResponse value) {
                if (!received) { received = true; future.complete(value); }
            }
            @Override public void onError(Throwable t) { future.completeExceptionally(t); }
            @Override public void onCompleted() {
                if (!received) future.completeExceptionally(new IllegalStateException("reflection stream completed without a response"));
            }
        };
        StreamObserver<ServerReflectionRequest> requestObserver = ServerReflectionGrpc.newStub(channel)
                .withDeadlineAfter(remaining, TimeUnit.NANOSECONDS)
                .serverReflectionInfo(responseObserver);
        requestObserver.onNext(request);
        requestObserver.onCompleted();
        try {
            ServerReflectionResponse response = future.get(remaining, TimeUnit.NANOSECONDS);
            if (response.hasErrorResponse()) throw new GrpcReflectionException("gRPC reflection server rejected the request");
            return response;
        } catch (TimeoutException e) {
            throw new GrpcReflectionException("gRPC reflection timed out", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GrpcReflectionException("gRPC reflection interrupted", e);
        } catch (ExecutionException e) {
            throw new GrpcReflectionException("gRPC reflection RPC failed", e.getCause());
        }
    }

    private static boolean isReflectionService(String name) {
        return "grpc.reflection.v1.ServerReflection".equals(name)
                || "grpc.reflection.v1alpha.ServerReflection".equals(name);
    }
}
