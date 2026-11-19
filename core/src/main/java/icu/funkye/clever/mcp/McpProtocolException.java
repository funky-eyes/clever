package icu.funkye.clever.mcp;

import com.fasterxml.jackson.databind.JsonNode;

final class McpProtocolException extends Exception {
    private final int httpStatus;
    private final int rpcCode;
    private final JsonNode id;
    private final JsonNode data;

    McpProtocolException(int httpStatus, int rpcCode, String message) {
        this(httpStatus, rpcCode, message, null, null);
    }

    McpProtocolException(int httpStatus, int rpcCode, String message, JsonNode id) {
        this(httpStatus, rpcCode, message, id, null);
    }

    McpProtocolException(int httpStatus, int rpcCode, String message, JsonNode id, JsonNode data) {
        super(message);
        this.httpStatus = httpStatus;
        this.rpcCode = rpcCode;
        this.id = id;
        this.data = data;
    }

    int httpStatus() {
        return httpStatus;
    }

    int rpcCode() {
        return rpcCode;
    }

    JsonNode id() {
        return id;
    }

    JsonNode data() {
        return data;
    }
}
