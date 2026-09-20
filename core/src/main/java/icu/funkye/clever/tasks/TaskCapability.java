package icu.funkye.clever.tasks;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.mcp.McpServiceException;

/** Helpers for the io.modelcontextprotocol/tasks extension capability. */
public final class TaskCapability {
    public static final String EXTENSION_ID = "io.modelcontextprotocol/tasks";
    /** MCP 2026-07-28 / SEP-2663 Missing Required Client Capability. */
    public static final int MISSING_REQUIRED_CLIENT_CAPABILITY =
            icu.funkye.clever.mcp.McpResultSemantics.MISSING_REQUIRED_CLIENT_CAPABILITY;

    private TaskCapability() {}

    public static boolean declared(JsonNode params) {
        JsonNode extensions = params.path("_meta")
                .path("io.modelcontextprotocol/clientCapabilities")
                .path("extensions");
        JsonNode taskExtension = extensions.isObject() ? extensions.get(EXTENSION_ID) : null;
        return taskExtension != null && taskExtension.isObject() && taskExtension.isEmpty();
    }

    public static void require(JsonNode params) throws McpServiceException {
        if (!declared(params)) {
            ObjectNode data = JsonNodeFactory.instance.objectNode();
            data.putObject("requiredCapabilities")
                    .putObject("extensions")
                    .putObject(EXTENSION_ID);
            throw new McpServiceException(MISSING_REQUIRED_CLIENT_CAPABILITY,
                    "Missing required client capability: " + EXTENSION_ID, data);
        }
    }
}
