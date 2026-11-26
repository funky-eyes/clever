package icu.funkye.clever.plugins;

import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.upstream.McpUpstreamClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Out-of-process MCP Streamable HTTP plugin. Caller credentials/headers are never forwarded. */
public final class ExternalMcpPlugin implements CleverPlugin {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Set<PluginHook> SUPPORTED = Set.of(
            PluginHook.TOOL_PRE_INVOKE, PluginHook.TOOL_POST_INVOKE,
            PluginHook.PROMPT_PRE_FETCH, PluginHook.PROMPT_POST_FETCH,
            PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH,
            PluginHook.AGENT_PRE_INVOKE, PluginHook.AGENT_POST_INVOKE,
            PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST);
    private final String name;
    private final String description;
    private final String version;
    private final PluginMode mode;
    private final int priority;
    private final Set<PluginHook> hooks;
    private final Set<String> tags;
    private final McpUpstreamClient upstream;
    private final GatewayRecord target;

    public ExternalMcpPlugin(
            String name,
            String description,
            String version,
            String url,
            PluginMode mode,
            int priority,
            Set<PluginHook> hooks,
            Set<String> tags,
            McpUpstreamClient upstream) {
        this.name = required(name, "external plugin name");
        this.description = description == null ? "" : description.trim();
        this.version = version == null ? "" : version.trim();
        this.mode = Objects.requireNonNull(mode, "mode");
        this.priority = priority;
        if (priority < -10000 || priority > 10000)
            throw new IllegalArgumentException("external plugin priority must be between -10000 and 10000");
        this.hooks = Set.copyOf(Objects.requireNonNull(hooks, "hooks"));
        if (this.hooks.isEmpty()) throw new IllegalArgumentException("external plugin hooks must not be empty");
        if (!SUPPORTED.containsAll(this.hooks)) {
            throw new IllegalArgumentException(
                    "external MCP plugins currently support tool, prompt, resource, agent, and HTTP pre/post hooks only");
        }
        this.tags = Set.copyOf(tags == null ? Set.of() : tags);
        this.upstream = Objects.requireNonNull(upstream, "upstream");
        java.net.URI uri;
        try {
            uri = java.net.URI.create(required(url, "external plugin url"));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/ExternalMcpPlugin.java:65", e);
            throw new IllegalArgumentException("external plugin url is invalid", e);
        }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null) {
            throw new IllegalArgumentException("external plugin url must be absolute http/https");
        }
        this.target = new GatewayRecord(
                "external-plugin:" + this.name,
                this.name,
                uri.toString(),
                "streamable-http",
                "open",
                null,
                true,
                icu.funkye.clever.registry.Visibility.PRIVATE,
                null,
                "system",
                Map.of(),
                List.of(),
                0,
                0,
                1,
                0,
                0,
                0);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String kind() {
        return "external-mcp";
    }

    @Override
    public String description() {
        return description;
    }

    @Override
    public String version() {
        return version;
    }

    @Override
    public PluginMode mode() {
        return mode;
    }

    @Override
    public int priority() {
        return priority;
    }

    @Override
    public Set<PluginHook> hooks() {
        return hooks;
    }

    @Override
    public Set<String> tags() {
        return tags;
    }

    @Override
    public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("name", context.toolName());
        payload.set("args", context.arguments().deepCopy());
        payload.set("headers", JSON.createObjectNode());
        return invoke(
                PluginHook.TOOL_PRE_INVOKE,
                payload,
                "name",
                context.toolName(),
                false,
                contextNode(
                        context.subject(),
                        context.credentialType(),
                        context.permissions(),
                        context.teams(),
                        context.serverId(),
                        context.audience()),
                context.arguments());
    }

    @Override
    public PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("name", context.toolName());
        payload.set("result", context.result().deepCopy());
        return invoke(
                PluginHook.TOOL_POST_INVOKE,
                payload,
                "name",
                context.toolName(),
                false,
                contextNode(
                        context.subject(),
                        context.credentialType(),
                        context.permissions(),
                        context.teams(),
                        context.serverId(),
                        context.audience()),
                context.result());
    }

    @Override
    public PluginDecision onPromptPreFetch(PromptPreFetchContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("name", context.promptName());
        payload.set("args", context.arguments().deepCopy());
        return invoke(
                PluginHook.PROMPT_PRE_FETCH,
                payload,
                "name",
                context.promptName(),
                false,
                contextNode(
                        context.subject(),
                        context.credentialType(),
                        context.permissions(),
                        context.teams(),
                        context.serverId(),
                        context.audience()),
                context.arguments());
    }

    @Override
    public PluginDecision onPromptPostFetch(PromptPostFetchContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("name", context.promptName());
        payload.set("result", context.result().deepCopy());
        return invoke(
                PluginHook.PROMPT_POST_FETCH,
                payload,
                "name",
                context.promptName(),
                false,
                contextNode(
                        context.subject(),
                        context.credentialType(),
                        context.permissions(),
                        context.teams(),
                        context.serverId(),
                        context.audience()),
                context.result());
    }

    @Override
    public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
        ObjectNode payload = context.payload();
        return invoke(
                PluginHook.RESOURCE_PRE_FETCH,
                payload,
                "uri",
                context.uri(),
                true,
                contextNode(
                        context.subject(),
                        context.credentialType(),
                        context.permissions(),
                        context.teams(),
                        context.serverId(),
                        context.audience()),
                payload);
    }

    @Override
    public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("uri", context.uri());
        payload.set("content", context.content().deepCopy());
        return invoke(
                PluginHook.RESOURCE_POST_FETCH,
                payload,
                "uri",
                context.uri(),
                false,
                contextNode(
                        context.subject(),
                        context.credentialType(),
                        context.permissions(),
                        context.teams(),
                        context.serverId(),
                        context.audience()),
                context.content());
    }

    @Override
    public PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("agent_id", context.agentId());
        ArrayNode messages = payload.putArray("messages");
        if (!context.parameters().isEmpty()) {
            ObjectNode message = messages.addObject();
            message.put("role", "user");
            message.set("content", context.parameters().deepCopy());
        }
        payload.set("headers", context.headers().deepCopy());
        payload.set("parameters", context.parameters().deepCopy());
        return invoke(
                PluginHook.AGENT_PRE_INVOKE,
                payload,
                "agent_id",
                context.agentId(),
                false,
                contextNode(
                        context.subject(),
                        context.credentialType(),
                        context.permissions(),
                        context.teams(),
                        context.serverId(),
                        context.audience()),
                context.mutablePayload());
    }

    @Override
    public PluginDecision onAgentPostInvoke(AgentPostInvokeContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("agent_id", context.agentId());
        ArrayNode messages = payload.putArray("messages");
        if (context.success() && context.response() != null) {
            ObjectNode message = messages.addObject();
            message.put("role", "assistant");
            message.set("content", context.response().deepCopy());
        }
        payload.putNull("tool_calls");
        JsonNode unchanged = context.response() == null ? JSON.createObjectNode() : context.response();
        return invoke(
                PluginHook.AGENT_POST_INVOKE,
                payload,
                "agent_id",
                context.agentId(),
                false,
                contextNode(
                        context.subject(),
                        context.credentialType(),
                        context.permissions(),
                        context.teams(),
                        context.serverId(),
                        context.audience()),
                unchanged);
    }

    @Override
    public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("path", context.path());
        payload.put("method", context.method());
        ObjectNode safeHeaders = safeExternalHttpHeaders(context.headers());
        payload.set("headers", safeHeaders);
        payload.put("client_host", context.clientHost());
        payload.put("client_port", context.clientPort());
        return invoke(
                PluginHook.HTTP_PRE_REQUEST,
                payload,
                null,
                null,
                false,
                contextNode(null, "anonymous", Set.of(), Set.of(), "", "http"),
                safeHeaders);
    }

    @Override
    public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("path", context.path());
        payload.put("method", context.method());
        payload.set("headers", safeExternalHttpHeaders(context.headers()));
        payload.put("client_host", context.clientHost());
        payload.put("client_port", context.clientPort());
        ObjectNode safeResponseHeaders = PluginPipeline.safeExternalResponseHeaders(context.responseHeaders());
        payload.set("response_headers", safeResponseHeaders);
        payload.put("status_code", context.statusCode());
        return invoke(
                PluginHook.HTTP_POST_REQUEST,
                payload,
                null,
                null,
                false,
                contextNode(null, "anonymous", Set.of(), Set.of(), "", "http"),
                safeResponseHeaders);
    }

    /** External plugins may observe ordinary HTTP metadata, never authentication or AppBridge session secrets. */
    static ObjectNode safeExternalHttpHeaders(ObjectNode headers) {
        ObjectNode safe = PluginPipeline.safeExternalRequestHeaders(headers);
        safe.remove("clever-workload-authorization");
        safe.remove("mcp-session-id");
        return safe;
    }

    private PluginDecision invoke(
            PluginHook hook,
            ObjectNode payload,
            String identityField,
            String expectedIdentity,
            boolean identityMutable,
            ObjectNode context,
            JsonNode unchanged) {
        try {
            ObjectNode args = JSON.createObjectNode();
            args.put("plugin_name", name);
            args.set("payload", payload);
            args.set("context", context);
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", args);
            GatewayRequest sanitized =
                    new GatewayRequest("POST", "/external-plugin", null, Map.of(), new byte[0], null);
            JsonNode result = upstream.invoke(target, "tools/call", hook.wireName(), params, sanitized);
            String returnedIdentity =
                    identityField == null ? null : ExternalPluginCodec.payloadText(result, identityField);
            if (identityField != null
                    && !identityMutable
                    && returnedIdentity != null
                    && !returnedIdentity.equals(expectedIdentity)) {
                String label = hook == PluginHook.TOOL_PRE_INVOKE || hook == PluginHook.TOOL_POST_INVOKE
                        ? "tool"
                        : hook == PluginHook.PROMPT_PRE_FETCH || hook == PluginHook.PROMPT_POST_FETCH
                                ? "prompt"
                                : hook == PluginHook.AGENT_PRE_INVOKE || hook == PluginHook.AGENT_POST_INVOKE
                                        ? "agent"
                                        : "resource";
                throw new IllegalArgumentException("external plugin cannot change " + label + " identity");
            }
            return ExternalPluginCodec.decode(result, hook, unchanged);
        } catch (RuntimeException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/ExternalMcpPlugin.java:398", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/ExternalMcpPlugin.java:402", e);
            throw new IllegalStateException("external MCP plugin invocation failed", e);
        }
    }

    private static ObjectNode contextNode(
            String subject,
            String credentialType,
            Set<String> permissions,
            Set<String> teams,
            String serverId,
            String audience) {
        ObjectNode out = JSON.createObjectNode();
        if (subject != null) out.put("subject", subject);
        out.put("credentialType", credentialType == null ? "anonymous" : credentialType);
        ArrayNode p = out.putArray("permissions");
        permissions.stream().sorted().forEach(p::add);
        ArrayNode t = out.putArray("teams");
        if (teams != null) teams.stream().sorted().forEach(t::add);
        out.put("serverId", serverId == null ? "" : serverId);
        out.put("audience", audience == null ? "model" : audience);
        return out;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value.trim();
    }
}
