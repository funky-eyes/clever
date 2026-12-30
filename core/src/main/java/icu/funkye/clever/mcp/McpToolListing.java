package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcpapps.McpAppsMetadataNormalizer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** One generation's listing metadata. The template is private and contains no gateway credentials. */
public final class McpToolListing {
    private final String id;
    private final Access gateway;
    private final Access tool;
    private final ObjectNode template;

    private record Access(Visibility visibility, String teamId, String ownerId) {
        boolean readableBy(Principal principal) {
            return PermissionPolicy.can(principal, "tools.read", visibility, teamId, ownerId);
        }
    }

    public McpToolListing(GatewayRecord gateway, ToolRecord tool) {
        this.id = tool.id();
        this.gateway = new Access(gateway.visibility(), gateway.teamId(), gateway.ownerId());
        this.tool = new Access(tool.visibility(), tool.teamId(), tool.ownerId());
        this.template = render(tool);
    }

    public String id() {
        return id;
    }

    public boolean readableBy(Principal principal) {
        return gateway.readableBy(principal) && tool.readableBy(principal);
    }

    public ObjectNode descriptor() {
        return template.deepCopy();
    }

    static ObjectNode render(ToolRecord tool) {
        ObjectNode node = descriptorBase(tool.descriptor());
        node.put("name", tool.name());
        putOrRemoveText(node, "description", tool.description());
        node.set("inputSchema", tool.inputSchema().deepCopy());
        setOrRemove(node, "outputSchema", tool.outputSchema());
        setOrRemove(node, "annotations", tool.annotations());
        setOrRemove(node, "_meta", tool.meta());
        setExtensionMetadata(node, node.get("extensionMetadata"), tool.meta());
        return node;
    }

    static ObjectNode descriptorBase(JsonNode descriptor) {
        return descriptor instanceof ObjectNode object ? object.deepCopy() : JsonNodeFactory.instance.objectNode();
    }

    static void setOrRemove(ObjectNode object, String field, JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) object.remove(field);
        else object.set(field, value.deepCopy());
    }

    static void putOrRemoveText(ObjectNode object, String field, String value) {
        if (value == null) object.remove(field);
        else object.put(field, value);
    }

    static void setExtensionMetadata(ObjectNode descriptor, JsonNode existing, JsonNode meta) {
        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(existing, meta);
        if (!normalized.isEmpty()) descriptor.set("extensionMetadata", normalized);
    }
}
