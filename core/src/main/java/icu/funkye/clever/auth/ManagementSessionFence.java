package icu.funkye.clever.auth;

/** Non-secret, signature-verified identity used for a transactional session fence. */
public record ManagementSessionFence(String userId, String sessionId, long issuedAt, long expiresAt) {}
