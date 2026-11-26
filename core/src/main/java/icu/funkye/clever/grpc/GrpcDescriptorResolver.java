package icu.funkye.clever.grpc;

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

    ResolvedMethod resolve(GrpcDiscoverySnapshot snapshot, GrpcMethodDefinition expected)
            throws GrpcReflectionException {
        String encoded = snapshot.descriptorSetBase64();
        if (encoded == null || encoded.isBlank() || encoded.length() > MAX_B64_CHARS) {
            throw new GrpcReflectionException("gRPC descriptor snapshot is missing or oversized");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcDescriptorResolver.java:26", e);
            throw new GrpcReflectionException("gRPC descriptor snapshot is invalid", e);
        }
        if (bytes.length > MAX_DESCRIPTOR_BYTES)
            throw new GrpcReflectionException("gRPC descriptor snapshot is oversized");
        final FileDescriptorSet set;
        try {
            set = FileDescriptorSet.parseFrom(bytes);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcDescriptorResolver.java:36", e);
            throw new GrpcReflectionException("gRPC descriptor snapshot is invalid", e);
        }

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

    private static Descriptors.FileDescriptor build(
            String name,
            Map<String, FileDescriptorProto> protos,
            Map<String, Descriptors.FileDescriptor> built,
            java.util.Set<String> stack)
            throws GrpcReflectionException {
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcDescriptorResolver.java:93", e);
            throw new GrpcReflectionException("protobuf descriptor snapshot failed validation", e);
        }
    }

    record ResolvedMethod(Descriptors.ServiceDescriptor service, Descriptors.MethodDescriptor method) {}
}
