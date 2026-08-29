package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;

/** Stable persisted projection of one method discovered through gRPC Server Reflection. */
public record GrpcMethodDefinition(
        String serviceName,
        String methodName,
        String fullName,
        String inputType,
        String outputType,
        boolean clientStreaming,
        boolean serverStreaming,
        JsonNode inputSchema,
        JsonNode outputSchema) {
    public GrpcMethodDefinition {
        inputSchema = inputSchema == null ? null : inputSchema.deepCopy();
        outputSchema = outputSchema == null ? null : outputSchema.deepCopy();
    }
}
