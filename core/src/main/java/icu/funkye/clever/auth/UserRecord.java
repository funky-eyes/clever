package icu.funkye.clever.auth;

public record UserRecord(
        String id,
        String username,
        String email,
        String displayName,
        String passwordHash,
        boolean enabled,
        boolean admin,
        long createdAt,
        long updatedAt,
        long version) {}
