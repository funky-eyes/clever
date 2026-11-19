package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Optional;

/** Durable mutable state for provider-neutral TaskBindings owned by the gRPC provider. */
public interface GrpcStreamTaskStateStore {
    boolean available();

    GrpcStreamTaskState createWorking(String taskId, long now) throws Exception;

    Optional<GrpcStreamTaskState> get(String taskId) throws Exception;

    boolean acquireWorker(String taskId, String owner, long leaseUntil, long now) throws Exception;

    boolean recordProgress(String taskId, String owner, int receivedMessages, long leaseUntil, long now)
            throws Exception;

    boolean complete(String taskId, String owner, int receivedMessages, JsonNode result, long now) throws Exception;

    boolean fail(String taskId, String owner, int receivedMessages, String grpcStatus, long now) throws Exception;

    boolean cancel(String taskId, long now) throws Exception;

    boolean failExpiredWorker(String taskId, long now) throws Exception;
}
