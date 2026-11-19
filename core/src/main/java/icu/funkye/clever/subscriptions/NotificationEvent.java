package icu.funkye.clever.subscriptions;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.registry.Visibility;

import java.util.Set;

/** Durable notification event. The journal is a fan-out transport, never an authorization authority. */
public record NotificationEvent(
        long sequence,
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
    public NotificationEvent {
        serverIds = Set.copyOf(serverIds == null ? Set.of() : serverIds);
        payload = payload == null || payload.isNull() ? null : payload.deepCopy();
    }
}
