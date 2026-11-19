package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;

/** Narrow invocation boundary used by the MCP data plane and independently testable from grpc-java transport. */
@FunctionalInterface
public interface GrpcUnaryInvoker {
    JsonNode invokeUnary(
            GrpcServiceRecord service,
            GrpcDiscoverySnapshot snapshot,
            GrpcMethodDefinition definition,
            JsonNode arguments)
            throws Exception;
}
