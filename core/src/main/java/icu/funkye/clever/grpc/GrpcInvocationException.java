package icu.funkye.clever.grpc;

/** Sanitized dynamic-invocation failure; upstream status descriptions are intentionally not propagated. */
public final class GrpcInvocationException extends Exception {
    private final String statusCode;

    public GrpcInvocationException(String statusCode, String message, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
    }

    public String statusCode() {
        return statusCode;
    }
}
