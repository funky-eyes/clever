package icu.funkye.clever.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * Identity-bound, single-use Direct Proxy MRTR envelope translation.
 *
 * <p>The upstream requestState is never returned to MCP clients. Only this
 * trusted internal coordinator and the encrypted store can see it. The MCP
 * dispatcher must separately validate current Gateway authorization, Workload
 * server grants and Tool definition both before and after upstream dispatch.
 * This class alone does not activate Direct Proxy MRTR.</p>
 */
public final class DirectProxyMrtrCoordinator {
    private final DirectProxyMrtrStore store;
    private final long ttlMillis;

    public DirectProxyMrtrCoordinator(DirectProxyMrtrStore store, Duration ttl) {
        this.store = Objects.requireNonNull(store, "store");
        if (ttl == null || ttl.isNegative() || ttl.isZero() || ttl.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("MRTR continuation TTL must be at most five minutes");
        }
        this.ttlMillis = ttl.toMillis();
        if (ttlMillis < 1) throw new IllegalArgumentException("MRTR TTL must be at least one millisecond");
    }

    /**
     * Persist the trusted upstream interaction and emit only the fresh local
     * UUIDv4 capability handle. Reject requestState-only/empty interactions
     * until a full protocol contract is implemented for that case.
     */
    public ObjectNode bindInputRequired(
            JsonNode upstreamResult,
            JsonNode originalParams,
            Principal principal,
            String gatewayId,
            long gatewayVersion,
            String toolName,
            long now)
            throws Exception {
        if (originalParams == null
                || !originalParams.isObject()
                || principal == null
                || !principal.authenticated()
                || principal.subject() == null
                || !principal.hasPermission("tools.execute")
                || toolName == null
                || !toolName.equals(originalParams.path("name").asText())) {
            throw denied();
        }
        McpResultSemantics.validateInputRequiredResult("tools/call", upstreamResult);
        JsonNode upstreamState = upstreamResult.get("requestState");
        JsonNode issuedRequests = upstreamResult.get("inputRequests");
        if (upstreamState == null
                || !upstreamState.isTextual()
                || upstreamState.asText().isBlank()
                || issuedRequests == null
                || !issuedRequests.isObject()
                || issuedRequests.isEmpty()
                || issuedRequests.size() > DirectProxyMrtrResponsePolicy.MAX_PENDING_REQUESTS) {
            throw new McpServiceException(-32603, "Upstream interactive state is not safely resumable");
        }
        McpResultSemantics.requireResultCapabilities("tools/call", originalParams, upstreamResult);
        String fingerprint = DirectProxyMrtrResponsePolicy.argumentFingerprint(originalParams.get("arguments"));
        String workload = principal.workloadIdentity() == null
                ? null
                : principal.workloadIdentity().id();
        DirectProxyMrtrBinding binding = new DirectProxyMrtrBinding(
                UUID.randomUUID().toString(),
                gatewayId,
                gatewayVersion,
                toolName,
                fingerprint,
                principal.subject(),
                principal.credentialType(),
                workload,
                upstreamState.asText(),
                issuedRequests,
                now,
                Math.addExact(now, ttlMillis));
        store.create(binding);

        // Fail-closed allowlist: do not forward unrecognized upstream fields,
        // sensitive remote metadata, or the upstream's original state token.
        ObjectNode publicResult = JsonNodeFactory.instance.objectNode();
        publicResult.put("resultType", "input_required");
        publicResult.set("inputRequests", issuedRequests.deepCopy());
        publicResult.put("requestState", binding.id());
        return publicResult;
    }

    /**
     * The returned params contain the private upstream requestState and MUST
     * remain inside the trusted dispatcher. A failed/ambiguous upstream request
     * must never replay this consumed token: safety wins over automatic retry.
     *
     * Call only after current Gateway/Tool/Workload authorization. Revalidate
     * after the remote response before releasing any result to the client.
     */
    public ObjectNode prepareRetry(
            JsonNode clientParams,
            Principal principal,
            String gatewayId,
            long gatewayVersion,
            String toolName,
            long now)
            throws Exception {
        if (clientParams == null
                || !clientParams.isObject()
                || principal == null
                || !principal.authenticated()
                || !principal.hasPermission("tools.execute")
                || !clientParams.path("requestState").isTextual()
                || !clientParams.path("inputResponses").isObject()
                || toolName == null
                || !toolName.equals(clientParams.path("name").asText())) {
            throw denied();
        }
        McpResultSemantics.validateRetryParams("tools/call", clientParams);
        String fingerprint = DirectProxyMrtrResponsePolicy.argumentFingerprint(clientParams.get("arguments"));
        DirectProxyMrtrBinding binding = store.consumeOnce(
                        clientParams.path("requestState").asText(),
                        principal,
                        gatewayId,
                        gatewayVersion,
                        toolName,
                        fingerprint,
                        now)
                .orElseThrow(DirectProxyMrtrCoordinator::denied);
        DirectProxyMrtrResponsePolicy.requireClientCapabilities(clientParams, binding.inputRequests());
        ObjectNode responses = DirectProxyMrtrResponsePolicy.requireBoundResponses(
                binding.inputRequests(), clientParams.get("inputResponses"));

        ObjectNode forwarded = ((ObjectNode) clientParams).deepCopy();
        forwarded.put("requestState", binding.upstreamRequestState());
        forwarded.set("inputResponses", responses);
        return forwarded;
    }

    private static McpServiceException denied() {
        return new McpServiceException(-32602, "Interactive continuation is unavailable");
    }
}
