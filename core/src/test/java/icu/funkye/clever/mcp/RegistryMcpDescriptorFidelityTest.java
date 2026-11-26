package icu.funkye.clever.mcp;

import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class RegistryMcpDescriptorFidelityTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void federatedListsPreserveDescriptorOnlyFieldsWhileStructuredColumnsRemainAuthoritative() throws Exception {
        GatewayRecord gateway = new GatewayRecord(
                "g1",
                "gateway",
                "https://example.test/mcp",
                "streamable-http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                1,
                1,
                1,
                1,
                1,
                1);

        ObjectNode toolDescriptor = JSON.createObjectNode();
        toolDescriptor.put("name", "stale-name");
        toolDescriptor.put("title", "Weather display");
        toolDescriptor.put("description", "stale description");
        toolDescriptor.putObject("inputSchema").put("type", "object");
        toolDescriptor
                .putArray("icons")
                .addObject()
                .put("src", "data:image/png;base64,AQID")
                .put("theme", "dark");
        toolDescriptor.putObject("x-vendor").put("keep", true);
        toolDescriptor
                .putObject("extensionMetadata")
                .putObject("com.example/feature")
                .put("enabled", true);
        ObjectNode toolMeta = JSON.createObjectNode().put("com.example/trace", "tool");
        toolDescriptor.set("_meta", toolMeta.deepCopy());
        ObjectNode authoritativeInput = JSON.createObjectNode()
                .put("type", "object")
                .putObject("properties")
                .putObject("city")
                .put("type", "string");
        ToolRecord tool = new ToolRecord(
                "t1",
                "g1",
                "weather",
                "authoritative tool description",
                authoritativeInput,
                null,
                null,
                toolMeta,
                toolDescriptor,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);

        ObjectNode resourceDescriptor = JSON.createObjectNode();
        resourceDescriptor.put("uri", "demo://stale");
        resourceDescriptor.put("name", "stale-resource");
        resourceDescriptor.put("title", "Resource display");
        resourceDescriptor.put("description", "stale resource description");
        resourceDescriptor.put("mimeType", "text/plain");
        resourceDescriptor.put("size", 1234);
        resourceDescriptor.putObject("annotations").put("priority", 0.8);
        resourceDescriptor.putArray("icons").addObject().put("src", "data:image/png;base64,AQID");
        resourceDescriptor.putObject("x-vendor").put("resource", true);
        ObjectNode resourceMeta = JSON.createObjectNode().put("com.example/trace", "resource");
        resourceDescriptor.set("_meta", resourceMeta.deepCopy());
        ResourceRecord resource = new ResourceRecord(
                "r1",
                "g1",
                "demo://actual",
                "actual-resource",
                "authoritative resource description",
                "application/json",
                resourceMeta,
                resourceDescriptor,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);

        ObjectNode promptDescriptor = JSON.createObjectNode();
        promptDescriptor.put("name", "stale-prompt");
        promptDescriptor.put("title", "Prompt display");
        promptDescriptor.put("description", "stale prompt description");
        promptDescriptor.putArray("arguments").addObject().put("name", "stale");
        promptDescriptor
                .putArray("icons")
                .addObject()
                .put("src", "data:image/png;base64,AQID")
                .put("theme", "light");
        promptDescriptor.putObject("x-vendor").put("prompt", true);
        ObjectNode promptMeta = JSON.createObjectNode().put("com.example/trace", "prompt");
        promptDescriptor.set("_meta", promptMeta.deepCopy());
        ArrayNode authoritativeArguments = JSON.createArrayNode();
        authoritativeArguments.addObject().put("name", "actual").put("required", true);
        PromptRecord prompt = new PromptRecord(
                "p1",
                "g1",
                "actual-prompt",
                "authoritative prompt description",
                authoritativeArguments,
                promptMeta,
                promptDescriptor,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);

        RegistryMcpGatewayService service =
                new RegistryMcpGatewayService(registry(gateway, tool, resource, prompt), null, taskStore());
        GatewayRequest request = new GatewayRequest("POST", "/mcp", "", Map.of(), new byte[0], null);

        JsonNode toolOut = service.listTools(request).get(0);
        assertThat(toolOut.path("name").asText()).isEqualTo("weather");
        assertThat(toolOut.path("description").asText()).isEqualTo("authoritative tool description");
        assertThat(toolOut.path("inputSchema")).isEqualTo(authoritativeInput);
        assertThat(toolOut.path("title").asText()).isEqualTo("Weather display");
        assertThat(toolOut.path("icons").get(0).path("theme").asText()).isEqualTo("dark");
        assertThat(toolOut.path("x-vendor").path("keep").asBoolean()).isTrue();
        assertThat(toolOut.path("extensionMetadata")
                        .path("com.example/feature")
                        .path("enabled")
                        .asBoolean())
                .isTrue();
        assertThat(toolOut.path("_meta")).isEqualTo(toolMeta);

        JsonNode resourceOut = service.listResources(request).get(0);
        assertThat(resourceOut.path("uri").asText()).isEqualTo("demo://actual");
        assertThat(resourceOut.path("name").asText()).isEqualTo("actual-resource");
        assertThat(resourceOut.path("description").asText()).isEqualTo("authoritative resource description");
        assertThat(resourceOut.path("mimeType").asText()).isEqualTo("application/json");
        assertThat(resourceOut.path("title").asText()).isEqualTo("Resource display");
        assertThat(resourceOut.path("size").asInt()).isEqualTo(1234);
        assertThat(resourceOut.path("annotations").path("priority").asDouble()).isEqualTo(0.8);
        assertThat(resourceOut.path("icons").get(0).path("src").asText()).isEqualTo("data:image/png;base64,AQID");
        assertThat(resourceOut.path("x-vendor").path("resource").asBoolean()).isTrue();
        assertThat(resourceOut.path("_meta")).isEqualTo(resourceMeta);

        JsonNode promptOut = service.listPrompts(request).get(0);
        assertThat(promptOut.path("name").asText()).isEqualTo("actual-prompt");
        assertThat(promptOut.path("description").asText()).isEqualTo("authoritative prompt description");
        assertThat(promptOut.path("arguments")).isEqualTo(authoritativeArguments);
        assertThat(promptOut.path("title").asText()).isEqualTo("Prompt display");
        assertThat(promptOut.path("icons").get(0).path("theme").asText()).isEqualTo("light");
        assertThat(promptOut.path("x-vendor").path("prompt").asBoolean()).isTrue();
        assertThat(promptOut.path("_meta")).isEqualTo(promptMeta);
    }

    private static RegistryStore registry(
            GatewayRecord gateway, ToolRecord tool, ResourceRecord resource, PromptRecord prompt) {
        return (RegistryStore) Proxy.newProxyInstance(
                RegistryStore.class.getClassLoader(),
                new Class<?>[] {RegistryStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "listGateways" -> List.of(gateway);
                    case "getGateway" -> Optional.of(gateway);
                    case "listTools" -> List.of(tool);
                    case "getTool" -> Optional.of(tool);
                    case "listResources" -> List.of(resource);
                    case "getResource" -> Optional.of(resource);
                    case "listPrompts" -> List.of(prompt);
                    case "getPrompt" -> Optional.of(prompt);
                    case "findToolsByName" -> List.of(tool);
                    case "findResourcesByUri" -> List.of(resource);
                    case "findPromptsByName" -> List.of(prompt);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static TaskStore taskStore() {
        return new TaskStore() {
            @Override
            public TaskBinding create(TaskBinding binding) {
                return binding;
            }

            @Override
            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            @Override
            public boolean delete(String id) {
                return false;
            }

            @Override
            public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) {
                return false;
            }

            @Override
            public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}

            @Override
            public void completePoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void failPoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void updateStatusFingerprint(String id, String fingerprint, long now) {}
        };
    }
}
