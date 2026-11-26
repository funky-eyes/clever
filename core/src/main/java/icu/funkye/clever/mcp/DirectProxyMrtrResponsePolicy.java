package icu.funkye.clever.mcp;

import icu.funkye.clever.tasks.TaskStatusFingerprint;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Iterator;
import java.util.Map;

/**
 * The MRTR continuation boundary for one pinned set of upstream inputRequests.
 *
 * <p>A generic MCP response validator cannot bind a response to the original
 * request method. The original method and request IDs must be read from the
 * trusted, encrypted continuation record, not from the retrying client.</p>
 *
 * <p>This policy is inert until Direct Proxy's stateful continuation path is
 * wired. No upstream requestState is accepted or exposed by this class.</p>
 */
public final class DirectProxyMrtrResponsePolicy {
    public static final int MAX_PENDING_REQUESTS = 32;

    private DirectProxyMrtrResponsePolicy() {}

    /**
     * Validate only responses belonging to the actual outstanding upstream
     * requests. Unlike asynchronous tasks/update, an interactive tools/call
     * continuation rejects unknown IDs instead of silently swallowing them:
     * the caller must not smuggle unissued results into a trusted upstream.
     */
    public static ObjectNode requireBoundResponses(JsonNode issuedRequests, JsonNode suppliedResponses)
            throws McpServiceException {
        if (issuedRequests == null
                || !issuedRequests.isObject()
                || issuedRequests.isEmpty()
                || issuedRequests.size() > MAX_PENDING_REQUESTS) {
            throw new McpServiceException(
                    -32603, "The upstream interactive request set is unavailable or exceeds its budget");
        }
        if (suppliedResponses == null
                || !suppliedResponses.isObject()
                || suppliedResponses.isEmpty()
                || suppliedResponses.size() > MAX_PENDING_REQUESTS
                || suppliedResponses.size() > issuedRequests.size()) {
            throw invalidRetry();
        }
        McpResultSemantics.validateTaskInputRequests(issuedRequests);
        Iterator<Map.Entry<String, JsonNode>> fields =
                suppliedResponses.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (entry.getKey().isBlank() || !issuedRequests.has(entry.getKey())) {
                throw invalidRetry();
            }
        }
        // Checks each bare response against its *issued* roots/list,
        // elicitation/create, or sampling/createMessage contract.
        ObjectNode filtered = McpResultSemantics.filterTaskInputResponses(issuedRequests, suppliedResponses);
        if (filtered.size() != suppliedResponses.size()) throw invalidRetry();
        return filtered;
    }

    /**
     * Re-evaluate client capability closure on retry instead of trusting the
     * declarations from the initial call. Otherwise a previously authorized
     * input request might be returned to a now narrower client session.
     */
    public static void requireClientCapabilities(JsonNode retryParams, JsonNode issuedRequests)
            throws McpServiceException {
        if (issuedRequests == null || !issuedRequests.isObject()) {
            throw new McpServiceException(-32603, "Upstream interactive requests are unavailable");
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("resultType", "input_required");
        response.set("inputRequests", issuedRequests.deepCopy());
        McpResultSemantics.requireResultCapabilities("tools/call", retryParams, response);
    }

    /**
     * Bind a continuation to the original Tool arguments. Wrap arguments in
     * a stable canonical field so even root-level fields named "_meta" and
     * "resultType" participate in the digest. The underlying byte contract
     * uses the existing order-independent canonical JSON fingerprint.
     */
    public static String argumentFingerprint(JsonNode arguments) throws McpServiceException {
        if (arguments != null && !arguments.isNull() && !arguments.isObject()) {
            throw new McpServiceException(-32602, "Interactive Tool arguments must be an object");
        }
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.set(
                "boundArguments",
                arguments == null || arguments.isNull() ? JsonNodeFactory.instance.objectNode() : arguments.deepCopy());
        return TaskStatusFingerprint.of(root);
    }

    private static McpServiceException invalidRetry() {
        return new McpServiceException(-32602, "Interactive inputResponses do not match the outstanding requests");
    }
}
