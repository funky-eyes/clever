package icu.funkye.clever.grpc;

import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;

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
        try {
            validated = targetPolicy.resolveHostPort(target.host(), target.port());
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcChannelFactory.java:31", e);
            throw new GrpcReflectionException("gRPC target rejected by outbound policy", e);
        }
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
                if (key != null && cert == null)
                    throw new GrpcReflectionException("gRPC TLS key requires a certificate path");
                if (cert != null && key != null) ssl.keyManager(new File(cert), new File(key));
                else if (cert != null) ssl.trustManager(new File(cert));
                builder.sslContext(ssl.build());
            }
            ManagedChannel managed = builder.build();
            try {
                return new OpenChannel(managed, attachMetadata(managed, service.grpcMetadata()));
            } catch (GrpcReflectionException failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/grpc/GrpcChannelFactory.java:65", failure);
                managed.shutdownNow();
                throw failure;
            }
        } catch (GrpcReflectionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcChannelFactory.java:71", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcChannelFactory.java:75", e);
            throw new GrpcReflectionException("gRPC channel configuration failed", e);
        }
    }

    private static Channel attachMetadata(Channel channel, tools.jackson.databind.JsonNode configured)
            throws GrpcReflectionException {
        if (configured == null || configured.isNull() || configured.isEmpty()) return channel;
        Metadata metadata = new Metadata();
        var fields = configured.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, tools.jackson.databind.JsonNode> entry = fields.next();
            String key = entry.getKey();
            String value = entry.getValue().asText();
            try {
                if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
                    metadata.put(
                            Metadata.Key.of(key, Metadata.BINARY_BYTE_MARSHALLER),
                            Base64.getDecoder().decode(value));
                } else {
                    metadata.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), value);
                }
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/grpc/GrpcChannelFactory.java:99", e);
                throw new GrpcReflectionException("invalid gRPC metadata", e);
            }
        }
        return ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(metadata));
    }

    record OpenChannel(ManagedChannel managed, Channel calls) implements AutoCloseable {
        @Override
        public void close() {
            managed.shutdownNow();
            try {
                managed.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/grpc/GrpcChannelFactory.java:114", e);
                Thread.currentThread().interrupt();
            }
        }
    }
}
