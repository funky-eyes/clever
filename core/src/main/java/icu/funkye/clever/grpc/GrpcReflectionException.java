package icu.funkye.clever.grpc;

/** Sanitized reflection failure. Raw upstream messages are intentionally not part of this exception contract. */
public final class GrpcReflectionException extends Exception {
    public GrpcReflectionException(String message) {
        super(message);
    }

    public GrpcReflectionException(String message, Throwable cause) {
        super(message, cause);
    }
}
