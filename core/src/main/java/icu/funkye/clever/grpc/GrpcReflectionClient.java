package icu.funkye.clever.grpc;

import com.google.protobuf.ByteString;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import io.grpc.Channel;
import io.grpc.reflection.v1.ServerReflectionGrpc;
import io.grpc.reflection.v1.ServerReflectionRequest;
import io.grpc.reflection.v1.ServerReflectionResponse;
import io.grpc.stub.StreamObserver;

import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bounded gRPC v1 Server Reflection client with DNS-pinned, SSRF-validated connections. */
public final class GrpcReflectionClient {
    private static final int MAX_SERVICES = 256;
    private static final int MAX_DESCRIPTOR_BYTES = 8 * 1024 * 1024;
    private final GrpcChannelFactory channels;

    public GrpcReflectionClient(UpstreamTargetPolicy targetPolicy) {
        this.channels = new GrpcChannelFactory(targetPolicy);
    }

    public GrpcDiscoverySnapshot discover(GrpcServiceRecord service) throws GrpcReflectionException {
        if (!service.reflectionEnabled()) throw new GrpcReflectionException("gRPC reflection is disabled");
        long timeoutMillis = service.timeoutMs() == null ? 30_000L : service.timeoutMs();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        try (GrpcChannelFactory.OpenChannel opened = channels.open(service, MAX_DESCRIPTOR_BYTES)) {
            Channel calls = opened.calls();
            ServerReflectionResponse listing = exchange(
                    calls,
                    ServerReflectionRequest.newBuilder().setListServices("").build(),
                    deadlineNanos);
            if (!listing.hasListServicesResponse())
                throw new GrpcReflectionException("gRPC reflection did not return a service list");
            List<String> services = listing.getListServicesResponse().getServiceList().stream()
                    .map(v -> v.getName())
                    .filter(name -> !isReflectionService(name))
                    .distinct()
                    .sorted()
                    .toList();
            if (services.size() > MAX_SERVICES)
                throw new GrpcReflectionException("gRPC reflection service limit exceeded");

            LinkedHashMap<String, FileDescriptorProto> files = new LinkedHashMap<>();
            int totalBytes = 0;
            for (String serviceName : services) {
                ServerReflectionResponse response = exchange(
                        calls,
                        ServerReflectionRequest.newBuilder()
                                .setFileContainingSymbol(serviceName)
                                .build(),
                        deadlineNanos);
                if (!response.hasFileDescriptorResponse())
                    throw new GrpcReflectionException("gRPC reflection did not return descriptors");
                for (ByteString encoded : response.getFileDescriptorResponse().getFileDescriptorProtoList()) {
                    if (encoded.size() > MAX_DESCRIPTOR_BYTES) {
                        throw new GrpcReflectionException("gRPC reflection descriptor limit exceeded");
                    }
                    FileDescriptorProto file;
                    try {
                        file = FileDescriptorProto.parseFrom(encoded);
                    } catch (Exception e) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionClient.java:71", e);
                        throw new GrpcReflectionException("gRPC reflection returned an invalid descriptor", e);
                    }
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
                    .sorted(Comparator.comparing(FileDescriptorProto::getName))
                    .toList();
            FileDescriptorSet set =
                    FileDescriptorSet.newBuilder().addAllFile(orderedFiles).build();
            GrpcDescriptorCatalog.CatalogResult catalog = GrpcDescriptorCatalog.build(set);
            List<GrpcMethodDefinition> orderedMethods = catalog.methods().stream()
                    .sorted(Comparator.comparing(GrpcMethodDefinition::fullName))
                    .toList();
            String descriptorSet = Base64.getEncoder().encodeToString(set.toByteArray());
            return new GrpcDiscoverySnapshot(
                    service.id(),
                    service.version(),
                    true,
                    catalog.serviceCount(),
                    orderedMethods,
                    descriptorSet,
                    System.currentTimeMillis());
        } catch (GrpcReflectionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionClient.java:106", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionClient.java:110", e);
            throw new GrpcReflectionException("gRPC reflection transport failed", e);
        }
    }

    private static ServerReflectionResponse exchange(
            Channel channel, ServerReflectionRequest request, long deadlineNanos) throws GrpcReflectionException {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) throw new GrpcReflectionException("gRPC reflection timed out");
        CompletableFuture<ServerReflectionResponse> future = new CompletableFuture<>();
        StreamObserver<ServerReflectionResponse> responseObserver = new StreamObserver<>() {
            private boolean received;

            @Override
            public void onNext(ServerReflectionResponse value) {
                if (!received) {
                    received = true;
                    future.complete(value);
                }
            }

            @Override
            public void onError(Throwable t) {
                future.completeExceptionally(t);
            }

            @Override
            public void onCompleted() {
                if (!received)
                    future.completeExceptionally(
                            new IllegalStateException("reflection stream completed without a response"));
            }
        };
        StreamObserver<ServerReflectionRequest> requestObserver = ServerReflectionGrpc.newStub(channel)
                .withDeadlineAfter(remaining, TimeUnit.NANOSECONDS)
                .serverReflectionInfo(responseObserver);
        requestObserver.onNext(request);
        requestObserver.onCompleted();
        try {
            ServerReflectionResponse response = future.get(remaining, TimeUnit.NANOSECONDS);
            if (response.hasErrorResponse())
                throw new GrpcReflectionException("gRPC reflection server rejected the request");
            return response;
        } catch (TimeoutException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionClient.java:155", e);
            throw new GrpcReflectionException("gRPC reflection timed out", e);
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionClient.java:159", e);
            Thread.currentThread().interrupt();
            throw new GrpcReflectionException("gRPC reflection interrupted", e);
        } catch (ExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcReflectionClient.java:164", e);
            throw new GrpcReflectionException("gRPC reflection RPC failed", e.getCause());
        }
    }

    private static boolean isReflectionService(String name) {
        return "grpc.reflection.v1.ServerReflection".equals(name)
                || "grpc.reflection.v1alpha.ServerReflection".equals(name);
    }
}
