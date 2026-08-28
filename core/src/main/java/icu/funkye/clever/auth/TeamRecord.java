package icu.funkye.clever.auth;

public record TeamRecord(
        String id,
        String name,
        String description,
        long createdAt,
        long updatedAt,
        long version) {}
