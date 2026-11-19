package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;

/** Mutable provider state for one bounded asynchronous gRPC server-streaming task. */
public record GrpcStreamTaskState(
        String taskId,
        Status status,
        int receivedMessages,
        JsonNode result,
        String grpcStatus,
        String workerOwner,
        Long workerLeaseUntil,
        long updatedAt) {
    public GrpcStreamTaskState {
        if (taskId == null || taskId.isBlank()) throw new IllegalArgumentException("Task id is required");
        if (status == null) throw new IllegalArgumentException("Task status is required");
        if (receivedMessages < 0) throw new IllegalArgumentException("receivedMessages must be non-negative");
        if (workerLeaseUntil != null && (workerOwner == null || workerOwner.isBlank())) {
            throw new IllegalArgumentException("Worker lease requires an owner");
        }
        if (grpcStatus != null) {
            grpcStatus = grpcStatus.trim().toUpperCase(Locale.ROOT);
            if (grpcStatus.isBlank() || grpcStatus.length() > 32 || !grpcStatus.matches("[A-Z_]+")) {
                throw new IllegalArgumentException("Invalid gRPC status code");
            }
        }
        result = result == null || result.isNull() ? null : result.deepCopy();
    }

    @Override
    public JsonNode result() {
        return result == null ? null : result.deepCopy();
    }

    public enum Status {
        WORKING("working"),
        COMPLETED("completed"),
        FAILED("failed"),
        CANCELLED("cancelled");
        private final String wireValue;

        Status(String wireValue) {
            this.wireValue = wireValue;
        }

        public String wireValue() {
            return wireValue;
        }

        public static Status parse(String value) {
            if (value == null) throw new IllegalArgumentException("Task status is required");
            for (Status status : values()) if (status.wireValue.equalsIgnoreCase(value.trim())) return status;
            throw new IllegalArgumentException("Unsupported gRPC stream task status: " + value);
        }
    }
}
