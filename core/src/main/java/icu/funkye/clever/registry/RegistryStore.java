package icu.funkye.clever.registry;

import java.util.List;
import java.util.Optional;

public interface RegistryStore {
    List<GatewayRecord> listGateways() throws Exception;
    Optional<GatewayRecord> getGateway(String id) throws Exception;
    GatewayRecord createGateway(GatewayRecord gateway) throws Exception;
    GatewayRecord updateGateway(GatewayRecord gateway) throws Exception;
    boolean deleteGateway(String id) throws Exception;

    void replaceSnapshot(String gatewayId, List<ToolRecord> tools,
                         List<ResourceRecord> resources, List<PromptRecord> prompts) throws Exception;

    List<ToolRecord> listTools() throws Exception;
    List<ToolRecord> listTools(boolean includeInactive) throws Exception;
    Optional<ToolRecord> getTool(String id) throws Exception;
    List<ResourceRecord> listResources() throws Exception;
    Optional<ResourceRecord> getResource(String id) throws Exception;
    List<ResourceRecord> listResources(boolean includeInactive) throws Exception;
    List<PromptRecord> listPrompts() throws Exception;
    Optional<PromptRecord> getPrompt(String id) throws Exception;
    List<PromptRecord> listPrompts(boolean includeInactive) throws Exception;
    List<ToolRecord> findToolsByName(String name) throws Exception;
    List<ResourceRecord> findResourcesByUri(String uri) throws Exception;
    default List<ResourceRecord> findResourcesByUri(String uri, boolean includeInactive) throws Exception {
        if (!includeInactive) return findResourcesByUri(uri);
        return listResources(true).stream().filter(value -> value.uri().equals(uri)).toList();
    }
    List<PromptRecord> findPromptsByName(String name) throws Exception;
}
