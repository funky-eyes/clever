package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.Principal;

import java.util.Optional;

/**
 * Durable, one-use continuation capability. Implementations must perform
 * identity, credential, Workload, Gateway version, Tool and argument fences
 * in the same atomic claim as the consumed-state update.
 */
public interface DirectProxyMrtrStore {
    DirectProxyMrtrBinding create(DirectProxyMrtrBinding binding) throws Exception;

    Optional<DirectProxyMrtrBinding> consumeOnce(
            String id,
            Principal principal,
            String gatewayId,
            long gatewayVersion,
            String toolName,
            String argumentsFingerprint,
            long now)
            throws Exception;

    int deleteExpired(long now, int limit) throws Exception;
}
