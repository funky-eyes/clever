package icu.funkye.clever.tasks;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.routing.GatewayRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Dispatches MCP task operations to the provider recorded in the durable TaskBinding. */
public final class TaskRouterService {
    private final TaskStore tasks;
    private final Map<String, ProviderTaskService> providers;

    public TaskRouterService(TaskStore tasks, ProviderTaskService... providers) {
        this.tasks = Objects.requireNonNull(tasks, "tasks");
        LinkedHashMap<String, ProviderTaskService> indexed = new LinkedHashMap<>();
        if (providers != null) {
            for (ProviderTaskService provider : providers) {
                if (provider == null) continue;
                String type = provider.providerType();
                if (type == null || type.isBlank()) throw new IllegalArgumentException("Task provider type is required");
                ProviderTaskService previous = indexed.putIfAbsent(type, provider);
                if (previous != null && previous != provider) {
                    throw new IllegalArgumentException("Duplicate task provider: " + type);
                }
            }
        }
        this.providers = Map.copyOf(indexed);
    }

    public JsonNode get(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        return resolve(params).get(params, request, serverId);
    }

    public JsonNode update(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        return resolve(params).update(params, request, serverId);
    }

    public JsonNode cancel(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        return resolve(params).cancel(params, request, serverId);
    }

    public TaskBinding requireAuthorized(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        return resolve(params).requireAuthorized(params, request, serverId);
    }

    private ProviderTaskService resolve(JsonNode params) throws Exception {
        // Preserve the Tasks-extension capability gate before any durable-handle lookup to avoid existence oracles.
        TaskCapability.require(params);
        JsonNode idNode = params.get("taskId");
        if (idNode == null || !idNode.isTextual() || idNode.asText().isBlank()) {
            throw new McpServiceException(-32602, "taskId is required");
        }
        TaskBinding binding = tasks.get(idNode.asText()).orElseThrow(TaskRouterService::notFound);
        ProviderTaskService provider = providers.get(binding.providerType());
        if (provider == null) throw notFound();
        return provider;
    }

    private static McpServiceException notFound() {
        return new McpServiceException(-32602, "Task not found");
    }
}
