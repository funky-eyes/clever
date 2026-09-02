package icu.funkye.clever.auth;

/** Durable pending external identity assignment for one Team. */
public record PendingExternalTeamMemberRecord(
        String id,
        String teamId,
        String issuer,
        String matchType,
        String matchValue,
        String role,
        long createdAt) {
}
