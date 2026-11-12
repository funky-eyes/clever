package icu.funkye.clever.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.CredentialType;
import java.util.Objects;
import java.util.UUID;

/**
 * One opaque, time-limited Direct Proxy multi-round-trip continuation.
 *
 * <p>This is persistence-only security state, not the wire response. Clients
 * must receive only {@code id}, never {@code upstreamRequestState}. A live
 * Direct Proxy dispatcher must validate current Gateway version, permissions,
 * Tool identity and client response capability before calling the store.</p>
 */
public record DirectProxyMrtrBinding(
        String id,
        String gatewayId,
        long gatewayVersion,
        String toolName,
        String creatorSubject,
        CredentialType credentialType,
        String creatorWorkloadId,
        String upstreamRequestState,
        JsonNode inputRequests,
        long createdAt,
        long expiresAt) {

    public DirectProxyMrtrBinding {
        requireNonblank(id, "local continuation id");
        // A client-visible state handle must be unpredictable even if a
        // future caller accidentally constructs it from request metadata.
        UUID parsed;
        try {
            parsed = UUID.fromString(id);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("MRTR local continuation must use a random UUIDv4");
        }
        if (parsed.version() != 4 || !parsed.toString().equals(id)) {
            throw new IllegalArgumentException("MRTR local continuation must use a random UUIDv4");
        }
        requireNonblank(gatewayId, "Gateway id");
        requireNonblank(toolName, "Tool name");
        requireNonblank(creatorSubject, "creator subject");
        Objects.requireNonNull(credentialType, "credential type");
        if (credentialType == CredentialType.ANONYMOUS) {
            throw new IllegalArgumentException("Anonymous MRTR continuations are forbidden");
        }
        if (upstreamRequestState == null || upstreamRequestState.isBlank()) {
            throw new IllegalArgumentException("Upstream requestState must be nonempty");
        }
        if (inputRequests != null && !inputRequests.isObject()) {
            throw new IllegalArgumentException("MRTR inputRequests must be an object");
        }
        if (createdAt < 0 || expiresAt <= createdAt) {
            throw new IllegalArgumentException("MRTR continuation must have positive lifetime");
        }
        inputRequests = inputRequests == null ? null : inputRequests.deepCopy();
    }

    @Override
    public JsonNode inputRequests() {
        return inputRequests == null ? null : inputRequests.deepCopy();
    }

    private static void requireNonblank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
    }
}
