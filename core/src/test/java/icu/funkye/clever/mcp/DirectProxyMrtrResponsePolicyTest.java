package icu.funkye.clever.mcp;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The interactive resume response shape must be bound to the issued request, not just the result union. */
class DirectProxyMrtrResponsePolicyTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void acceptsOnlyMatchingMethodResultsAndCopiesAuthorizedPartialResponses() throws Exception {
        ObjectNode issued = JSON.createObjectNode();
        issued.putObject("roots-1").put("method", "roots/list");
        ObjectNode elicitation = issued.putObject("confirm-1");
        elicitation.put("method", "elicitation/create");
        ObjectNode params = elicitation.putObject("params");
        params.put("message", "Confirm the change");
        params.putObject("requestedSchema")
                .put("type", "object")
                .putObject("properties")
                .putObject("approved")
                .put("type", "boolean");

        ObjectNode response = JSON.createObjectNode();
        response.putObject("roots-1").putArray("roots").addObject().put("uri", "file:///tmp/safe-root");
        ObjectNode validated = DirectProxyMrtrResponsePolicy.requireBoundResponses(issued, response);
        assertThat(validated).isEqualTo(response);
        validated.withObject("roots-1").putArray("roots");
        // Caller mutation cannot rewrite the already-validated snapshot.
        assertThat(response.path("roots-1").path("roots")).hasSize(1);

        ObjectNode confirm = JSON.createObjectNode();
        confirm.putObject("confirm-1").put("action", "accept");
        assertThat(DirectProxyMrtrResponsePolicy.requireBoundResponses(issued, confirm))
                .isEqualTo(confirm);

        ObjectNode wrongMethod = JSON.createObjectNode();
        wrongMethod.putObject("roots-1").put("action", "accept");
        assertInvalidRetry(issued, wrongMethod);

        ObjectNode wrongElicitResult = JSON.createObjectNode();
        wrongElicitResult.putObject("confirm-1").putArray("roots");
        assertInvalidRetry(issued, wrongElicitResult);
    }

    @Test
    void unknownIdsEmptyResponsesAndLargeRequestSetsAreRejectedBeforeForwarding() throws Exception {
        ObjectNode issued = JSON.createObjectNode();
        issued.putObject("only-1").put("method", "roots/list");

        ObjectNode forged = JSON.createObjectNode();
        forged.putObject("unknown-from-client").putArray("roots");
        assertInvalidRetry(issued, forged);
        assertInvalidRetry(issued, JSON.createObjectNode());

        ObjectNode malformed = JSON.createObjectNode();
        malformed.put("only-1", "not-a-bare-response");
        assertInvalidRetry(issued, malformed);

        ObjectNode oversized = JSON.createObjectNode();
        for (int i = 0; i <= DirectProxyMrtrResponsePolicy.MAX_PENDING_REQUESTS; i++) {
            oversized.putObject("request-" + i).put("method", "roots/list");
        }
        assertThatThrownBy(() -> DirectProxyMrtrResponsePolicy.requireBoundResponses(oversized, forged))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32603));
    }

    @Test
    void capabilityClosureIsCheckedAgainForTheCurrentRetryClient() throws Exception {
        ObjectNode issued = JSON.createObjectNode();
        issued.putObject("roots-1").put("method", "roots/list");
        ObjectNode noCapabilities = JSON.createObjectNode();
        assertThatThrownBy(() -> DirectProxyMrtrResponsePolicy.requireClientCapabilities(noCapabilities, issued))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Client did not declare capabilities");

        ObjectNode yesCapabilities = JSON.createObjectNode();
        yesCapabilities
                .putObject("_meta")
                .putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("roots");
        DirectProxyMrtrResponsePolicy.requireClientCapabilities(yesCapabilities, issued);
    }

    @Test
    void argumentFingerprintIsOrderIndependentAndIncludesReservedMetadataFields() throws Exception {
        ObjectNode argumentsA = JSON.createObjectNode();
        argumentsA.put("resultType", "one");
        argumentsA.putObject("_meta").put("trusted", true);
        argumentsA.putObject("payload").put("a", 1).put("b", 2);
        ObjectNode argumentsB = JSON.createObjectNode();
        argumentsB.putObject("payload").put("b", 2).put("a", 1);
        argumentsB.putObject("_meta").put("trusted", true);
        argumentsB.put("resultType", "one");
        String original = DirectProxyMrtrResponsePolicy.argumentFingerprint(argumentsA);
        assertThat(original).startsWith("A:");
        assertThat(DirectProxyMrtrResponsePolicy.argumentFingerprint(argumentsB))
                .isEqualTo(original);
        argumentsB.put("resultType", "two");
        assertThat(DirectProxyMrtrResponsePolicy.argumentFingerprint(argumentsB))
                .isNotEqualTo(original);
        argumentsB.put("resultType", "one");
        argumentsB.withObject("_meta").put("trusted", false);
        assertThat(DirectProxyMrtrResponsePolicy.argumentFingerprint(argumentsB))
                .isNotEqualTo(original);
        assertThat(DirectProxyMrtrResponsePolicy.argumentFingerprint(null))
                .isEqualTo(DirectProxyMrtrResponsePolicy.argumentFingerprint(JSON.createObjectNode()));
        assertThatThrownBy(() -> DirectProxyMrtrResponsePolicy.argumentFingerprint(
                        JSON.getNodeFactory().textNode("invalid")))
                .isInstanceOf(McpServiceException.class);
    }

    private static void assertInvalidRetry(ObjectNode issued, ObjectNode supplied) {
        assertThatThrownBy(() -> DirectProxyMrtrResponsePolicy.requireBoundResponses(issued, supplied))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
    }
}
