package icu.funkye.clever.a2a;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Shared, side-effect-free MCP projection for a registered A2A Agent.
 * Both live tools/list/tools/call and Tool Preview use this same inputSchema,
 * so preview never drifts from the dispatch contract.
 */
public final class A2AMcpToolDescriptor {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    private A2AMcpToolDescriptor() {}

    public static ObjectNode describe(A2AAgentRecord agent) {
        ObjectNode node = JSON.createObjectNode();
        node.put("name", "a2a_" + agent.name());
        if (agent.description() != null) node.put("description", agent.description());
        else node.put("description", "Invoke A2A agent " + agent.name());
        ObjectNode schema = node.putObject("inputSchema");
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        properties
                .putObject("method")
                .put("type", "string")
                .put("description", "A2A JSON-RPC method, for example SendMessage or GetTask");
        // JSON-RPC 2.0 permits positional arrays as well as named objects.
        properties.putObject("params").putArray("type").add("object").add("array");
        schema.putArray("required").add("params");
        ObjectNode meta = node.putObject("_meta");
        meta.put("clever/provider", "a2a");
        meta.put("clever/a2aAgentId", agent.id());
        meta.put("clever/a2aProtocolVersion", agent.protocolVersion());
        return node;
    }
}
