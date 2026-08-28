package icu.funkye.clever.auth;

public record TeamMemberRecord(
        String teamId,
        String userId,
        String username,
        String email,
        String role,
        long joinedAt) {}
