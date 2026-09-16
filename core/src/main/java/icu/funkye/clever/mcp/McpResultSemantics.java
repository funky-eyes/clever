package icu.funkye.clever.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/** Shared 2026-07-28 polymorphic-result semantics used at gateway protocol boundaries. */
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
            throw invalid("result is not input_required");
        }
        if (!INPUT_REQUIRED_METHODS.contains(method)) {
            throw invalid("input_required is not valid for " + method);
        }

        JsonNode inputRequests = result.get("inputRequests");
        JsonNode requestState = result.get("requestState");
        boolean hasRequests = inputRequests != null;
        boolean hasState = requestState != null;

        if (hasRequests) {
            if (!inputRequests.isObject() || inputRequests.isEmpty()) {
                throw invalid("inputRequests must be a non-empty object when present");
            }
            Iterator<Map.Entry<String, JsonNode>> fields = inputRequests.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                JsonNode request = entry.getValue();
                if (request == null || !request.isObject()) {
                    throw invalid("inputRequests entries must be request objects");
                }
                JsonNode embeddedMethod = request.get("method");
                if (embeddedMethod == null || !embeddedMethod.isTextual()
                        || !EMBEDDED_INPUT_METHODS.contains(embeddedMethod.asText())) {
                    throw invalid("inputRequests contains an unsupported request method");
                }
                JsonNode params = request.get("params");
                if (params != null && !params.isObject()) {
                    throw invalid("inputRequests request params must be an object when present");
                }
            }
        }
        if (hasState && !requestState.isTextual()) {
            throw invalid("requestState must be an opaque string");
        }
        if (!hasRequests && !hasState) {
            throw invalid("input_required requires inputRequests or requestState");
        }
    }

    public static boolean supportsInputRequired(String method) {
        return INPUT_REQUIRED_METHODS.contains(method);
    }

    private static McpServiceException invalid(String detail) {
        return new McpServiceException(-32603, "Upstream returned invalid input_required result: " + detail);
    }
}
