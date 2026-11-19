package icu.funkye.clever.mcp;

import com.fasterxml.jackson.databind.JsonNode;

public final class McpServiceException extends Exception {
    private final int code;
    private final JsonNode data;

    public McpServiceException(int code, String message) {
        this(code, message, null);
    }

    public McpServiceException(int code, String message, JsonNode data) {
        super(message);
        this.code = code;
        this.data = data;
    }

    public int code() {
        return code;
    }

    public JsonNode data() {
        return data;
    }
}
