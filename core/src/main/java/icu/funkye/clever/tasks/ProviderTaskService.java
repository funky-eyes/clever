package icu.funkye.clever.tasks;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.routing.GatewayRequest;

/** Provider-specific task protocol implementation behind the provider-neutral TaskBinding router. */
public interface ProviderTaskService {
    String providerType();
    JsonNode get(JsonNode params, GatewayRequest request, String serverId) throws Exception;
    JsonNode update(JsonNode params, GatewayRequest request, String serverId) throws Exception;
    JsonNode cancel(JsonNode params, GatewayRequest request, String serverId) throws Exception;
    TaskBinding requireAuthorized(JsonNode params, GatewayRequest request, String serverId) throws Exception;
}
