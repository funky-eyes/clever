package icu.funkye.clever.servers;

import icu.funkye.clever.registry.Visibility;

import java.util.List;
import java.util.Set;

/** ContextForge-style virtual MCP server: a scoped view over registry entities. */
public record ServerRecord(
        String id,
        String name,
        String description,
        String icon,
        List<String> tags,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        Set<String> toolIds,
        Set<String> resourceIds,
        Set<String> promptIds,
        Set<String> a2aAgentIds,
        Set<String> grpcServiceIds,
        long createdAt,
        long updatedAt,
        long version,
        String incarnation) {
    public ServerRecord {
        tags = List.copyOf(tags == null ? List.of() : tags);
        toolIds = Set.copyOf(toolIds == null ? Set.of() : toolIds);
        resourceIds = Set.copyOf(resourceIds == null ? Set.of() : resourceIds);
        promptIds = Set.copyOf(promptIds == null ? Set.of() : promptIds);
        a2aAgentIds = Set.copyOf(a2aAgentIds == null ? Set.of() : a2aAgentIds);
        grpcServiceIds = Set.copyOf(grpcServiceIds == null ? Set.of() : grpcServiceIds);
    }

    /** Compatibility constructor for callers that do not carry a safe-delete incarnation. */
    public ServerRecord(
            String id,
            String name,
            String description,
            String icon,
            List<String> tags,
            boolean enabled,
            Visibility visibility,
            String teamId,
            String ownerId,
            Set<String> toolIds,
            Set<String> resourceIds,
            Set<String> promptIds,
            Set<String> a2aAgentIds,
            Set<String> grpcServiceIds,
            long createdAt,
            long updatedAt,
            long version) {
        this(
                id,
                name,
                description,
                icon,
                tags,
                enabled,
                visibility,
                teamId,
                ownerId,
                toolIds,
                resourceIds,
                promptIds,
                a2aAgentIds,
                grpcServiceIds,
                createdAt,
                updatedAt,
                version,
                null);
    }

    /** Compatibility constructor for callers created before gRPC Server associations. */
    public ServerRecord(
            String id,
            String name,
            String description,
            String icon,
            List<String> tags,
            boolean enabled,
            Visibility visibility,
            String teamId,
            String ownerId,
            Set<String> toolIds,
            Set<String> resourceIds,
            Set<String> promptIds,
            Set<String> a2aAgentIds,
            long createdAt,
            long updatedAt,
            long version) {
        this(
                id,
                name,
                description,
                icon,
                tags,
                enabled,
                visibility,
                teamId,
                ownerId,
                toolIds,
                resourceIds,
                promptIds,
                a2aAgentIds,
                Set.of(),
                createdAt,
                updatedAt,
                version);
    }

    /** Compatibility constructor for pre-A2A callers. */
    public ServerRecord(
            String id,
            String name,
            String description,
            String icon,
            List<String> tags,
            boolean enabled,
            Visibility visibility,
            String teamId,
            String ownerId,
            Set<String> toolIds,
            Set<String> resourceIds,
            Set<String> promptIds,
            long createdAt,
            long updatedAt,
            long version) {
        this(
                id,
                name,
                description,
                icon,
                tags,
                enabled,
                visibility,
                teamId,
                ownerId,
                toolIds,
                resourceIds,
                promptIds,
                Set.of(),
                Set.of(),
                createdAt,
                updatedAt,
                version);
    }
}
