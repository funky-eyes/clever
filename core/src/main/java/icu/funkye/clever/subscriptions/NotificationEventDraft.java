package icu.funkye.clever.subscriptions;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.registry.Visibility;

import java.util.Set;

public record NotificationEventDraft(
        NotificationEventType type,
        String requiredPermission,
        Visibility visibility,
        String teamId,
        String ownerId,
        String subjectId,
        String gatewayId,
        String entityId,
        String entityKey,
        Set<String> serverIds,
        JsonNode payload,
        long createdAt) {
    public NotificationEventDraft {
        if (type == null) throw new IllegalArgumentException("event type is required");
        if (visibility == null) throw new IllegalArgumentException("event visibility is required");
        requiredPermission = requiredPermission == null || requiredPermission.isBlank()
                ? type.defaultPermission()
                : requiredPermission;
        serverIds = Set.copyOf(serverIds == null ? Set.of() : serverIds);
        payload = payload == null || payload.isNull() ? null : payload.deepCopy();
    }
}
