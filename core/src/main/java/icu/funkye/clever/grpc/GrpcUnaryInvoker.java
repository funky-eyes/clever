package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.upstream.McpUpstreamClient;

/** Narrow invocation boundary used by the MCP data plane and independently testable from grpc-java transport. */
@FunctionalInterface
public interface GrpcUnaryInvoker {
    JsonNode invokeUnary(
            GrpcServiceRecord service,
            GrpcDiscoverySnapshot snapshot,
            GrpcMethodDefinition definition,
            JsonNode arguments)
            throws Exception;

    /** Implementations must explicitly support the final dispatch fence to use this overload. */
    default JsonNode invokeUnary(
            GrpcServiceRecord service,
            GrpcDiscoverySnapshot snapshot,
            GrpcMethodDefinition definition,
            JsonNode arguments,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        if (beforeDispatch != null) throw new IllegalStateException("gRPC dispatch fence is unavailable");
        return invokeUnary(service, snapshot, definition, arguments);
    }
}
