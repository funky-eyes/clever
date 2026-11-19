package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;

/** Testable transport boundary for one bounded server-streaming RPC. */
public interface GrpcServerStreamingInvoker {
    StreamCall invokeServerStream(
            GrpcServiceRecord service,
            GrpcDiscoverySnapshot snapshot,
            GrpcMethodDefinition definition,
            JsonNode arguments,
            Listener listener)
            throws Exception;

    interface Listener {
        void onNext(JsonNode message);

        void onCompleted();

        void onError(String statusCode);
    }

    interface StreamCall extends AutoCloseable {
        void cancel();

        @Override
        default void close() {
            cancel();
        }
    }
}
