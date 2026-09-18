package icu.funkye.clever.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/** Shared 2026-07-28 polymorphic-result and multi-round-trip request semantics. */
public final class McpResultSemantics {
    private static final Set<String> INPUT_REQUIRED_METHODS = Set.of(
            "tools/call", "prompts/get", "resources/read");
    private static final Set<String> EMBEDDED_INPUT_METHODS = Set.of(
            "elicitation/create", "sampling/createMessage", "roots/list");

    private McpResultSemantics() {}

    public static boolean isInputRequired(JsonNode result) {
        return result != null && result.isObject()
                && "input_required".equals(result.path("resultType").asText());
    }

    /**
     * Validate the generic MRTR envelope without interpreting requestState or the embedded request payloads.
     * Capability-specific validation remains the downstream client's responsibility because Clever is an intermediary,
     * not the Host that fulfils elicitation/sampling/roots requests.
     */
    public static void validateInputRequiredResult(String method, JsonNode result) throws McpServiceException {
        if (!isInputRequired(result)) {
            throw invalidResult("result is not input_required");
        }
        if (!INPUT_REQUIRED_METHODS.contains(method)) {
            throw invalidResult("input_required is not valid for " + method);
        }

        JsonNode inputRequests = result.get("inputRequests");
        JsonNode requestState = result.get("requestState");
        boolean hasRequests = inputRequests != null;
        boolean hasState = requestState != null;

        if (hasRequests) {
            validateInputRequests(inputRequests, false);
        }
        if (hasState && !requestState.isTextual()) {
            throw invalidResult("requestState must be an opaque string");
        }
        if (!hasRequests && !hasState) {
            throw invalidResult("input_required requires inputRequests or requestState");
        }
    }

    /** Validate task inputRequests using the same embedded-request grammar as MRTR. */
    public static void validateTaskInputRequests(JsonNode inputRequests) throws McpServiceException {
        validateInputRequests(inputRequests, true);
    }

    private static void validateInputRequests(JsonNode inputRequests, boolean taskContext)
            throws McpServiceException {
        if (inputRequests == null || !inputRequests.isObject()) {
            throw inputRequestError(taskContext, "inputRequests must be an object");
        }
        Iterator<Map.Entry<String, JsonNode>> fields = inputRequests.fields();
        while (fields.hasNext()) {
            JsonNode request = fields.next().getValue();
            if (request == null || !request.isObject()) {
                throw inputRequestError(taskContext, "inputRequests entries must be request objects");
            }
            JsonNode embeddedMethod = request.get("method");
            if (embeddedMethod == null || !embeddedMethod.isTextual()
                    || !EMBEDDED_INPUT_METHODS.contains(embeddedMethod.asText())) {
                throw inputRequestError(taskContext, "inputRequests contains an unsupported request method");
            }
            JsonNode params = request.get("params");
            if (params != null && !params.isObject()) {
                throw inputRequestError(taskContext, "inputRequests request params must be an object when present");
            }
        }
    }

    private static McpServiceException inputRequestError(boolean taskContext, String detail) {
        return taskContext
                ? new McpServiceException(-32603, "Upstream task has invalid inputRequests: " + detail)
                : invalidResult(detail);
    }

    /**
     * Validate only the transport-level shape of a retried MRTR request. The values in inputResponses are deliberately
     * left opaque and untrusted: Clever must preserve them for the originating MCP server rather than reinterpret them.
     */
    public static void validateRetryParams(String method, JsonNode params) throws McpServiceException {
        if (params == null || !params.isObject()) return;
        JsonNode inputResponses = params.get("inputResponses");
        JsonNode requestState = params.get("requestState");
        if ("tasks/update".equals(method)) {
            if (requestState != null) {
                throw invalidTaskUpdate("requestState is not valid for tasks/update");
            }
            if (inputResponses == null) {
                throw invalidTaskUpdate("inputResponses is required");
            }
            validateInputResponses(inputResponses, true);
            return;
        }
        if (inputResponses == null && requestState == null) return;

        if (!INPUT_REQUIRED_METHODS.contains(method)) {
            throw invalidRetry("inputResponses/requestState are not valid for " + method);
        }
        if (requestState != null && !requestState.isTextual()) {
            throw invalidRetry("requestState must be an opaque string");
        }
        if (inputResponses != null) {
            validateInputResponses(inputResponses, false);
        }
    }

    private static void validateInputResponses(JsonNode inputResponses, boolean taskUpdate)
            throws McpServiceException {
        if (!inputResponses.isObject()) {
            throw taskUpdate
                    ? invalidTaskUpdate("inputResponses must be an object")
                    : invalidRetry("inputResponses must be an object");
        }
        Iterator<Map.Entry<String, JsonNode>> fields = inputResponses.fields();
        while (fields.hasNext()) {
            JsonNode response = fields.next().getValue();
            if (response == null || !response.isObject()) {
                throw taskUpdate
                        ? invalidTaskUpdate("inputResponses entries must be bare response objects")
                        : invalidRetry("inputResponses entries must be bare response objects");
            }
        }
    }

    public static boolean supportsInputRequired(String method) {
        return INPUT_REQUIRED_METHODS.contains(method);
    }

    private static McpServiceException invalidResult(String detail) {
        return new McpServiceException(-32603, "Upstream returned invalid input_required result: " + detail);
    }

    private static McpServiceException invalidRetry(String detail) {
        return new McpServiceException(-32602, "Invalid MRTR retry params: " + detail);
    }

    private static McpServiceException invalidTaskUpdate(String detail) {
        return new McpServiceException(-32602, "Invalid tasks/update params: " + detail);
    }
}
