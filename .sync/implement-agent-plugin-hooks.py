#!/usr/bin/env python3
from pathlib import Path

root = Path.cwd()
plugins = root / 'core/src/main/java/icu/funkye/clever/plugins'

(plugins / 'AgentInvocationInput.java').write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;

/** Authorized A2A pre-invoke values after plugin filtering. */
public record AgentInvocationInput(JsonNode parameters, JsonNode headers) {
    public AgentInvocationInput {
        if (parameters == null || !parameters.isObject()) throw new IllegalArgumentException("agent parameters must be a JSON object");
        if (headers == null || !headers.isObject()) throw new IllegalArgumentException("agent headers must be a JSON object");
        parameters = parameters.deepCopy();
        headers = headers.deepCopy();
    }
}
''')

(plugins / 'AgentPreInvokeContext.java').write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;
import java.util.Set;

/** ContextForge-compatible A2A pre-invoke subset used by Clever's JSON-RPC agent adapter. */
public record AgentPreInvokeContext(
        String agentId, JsonNode parameters, JsonNode headers,
        String subject, String credentialType, Set<String> permissions, Set<String> teams,
        String serverId, String audience) {
    public AgentPreInvokeContext {
        if (agentId == null || agentId.isBlank()) throw new IllegalArgumentException("agentId is required");
        if (parameters == null || !parameters.isObject()) throw new IllegalArgumentException("agent parameters must be a JSON object");
        if (headers == null || !headers.isObject()) throw new IllegalArgumentException("agent headers must be a JSON object");
        parameters = parameters.deepCopy();
        headers = headers.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? Set.of() : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    public ObjectNode mutablePayload() {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.set("parameters", parameters.deepCopy());
        out.set("headers", headers.deepCopy());
        return out;
    }

    static AgentPreInvokeContext of(String agentId, JsonNode parameters, JsonNode headers, Principal principal,
                                    String serverId, String audience) {
        return new AgentPreInvokeContext(agentId, parameters, headers,
                principal == null ? null : principal.subject(),
                principal == null ? "anonymous" : principal.credentialType().name().toLowerCase(java.util.Locale.ROOT),
                principal == null ? Set.of() : principal.allPermissions(),
                principal == null ? Set.of() : principal.teams(), serverId, audience);
    }
}
''')

(plugins / 'AgentPostInvokeContext.java').write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.Principal;
import java.util.Set;

/** A2A post-invoke observation. Post hooks are fail-open and cannot rewrite the client response. */
public record AgentPostInvokeContext(
        String agentId, JsonNode response, boolean success,
        String subject, String credentialType, Set<String> permissions, Set<String> teams,
        String serverId, String audience) {
    public AgentPostInvokeContext {
        if (agentId == null || agentId.isBlank()) throw new IllegalArgumentException("agentId is required");
        response = response == null ? null : response.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? Set.of() : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    static AgentPostInvokeContext of(String agentId, JsonNode response, boolean success, Principal principal,
                                     String serverId, String audience) {
        return new AgentPostInvokeContext(agentId, response, success,
                principal == null ? null : principal.subject(),
                principal == null ? "anonymous" : principal.credentialType().name().toLowerCase(java.util.Locale.ROOT),
                principal == null ? Set.of() : principal.allPermissions(),
                principal == null ? Set.of() : principal.teams(), serverId, audience);
    }
}
''')

# SPI defaults.
cp = plugins / 'CleverPlugin.java'
c = cp.read_text()
anchor = '''    default PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        return PluginDecision.allow(context.content());
    }
}'''
replacement = '''    default PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        return PluginDecision.allow(context.content());
    }

    default PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
        return PluginDecision.allow(context.mutablePayload());
    }

    default PluginDecision onAgentPostInvoke(AgentPostInvokeContext context) {
        return PluginDecision.allow(context.response());
    }
}'''
if anchor not in c: raise SystemExit('CleverPlugin resource hook anchor missing')
cp.write_text(c.replace(anchor, replacement, 1))

# Pipeline pre is enforcing/transformation; post is observation-only and fail-open, matching ContextForge A2A service.
pp = plugins / 'PluginPipeline.java'
p = pp.read_text()
anchor = '''    private PluginDecision invoke(PluginRegistry.RuntimePlugin runtime, long stageDeadline, Callable<PluginDecision> call)
'''
methods = r'''    public AgentInvocationInput beforeAgent(String agentId, JsonNode parameters, JsonNode headers,
                                            Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        JsonNode currentParameters = requireObject(parameters == null ? null : parameters.deepCopy(), "agent parameters");
        JsonNode currentHeaders = requireObject(headers == null ? null : headers.deepCopy(), "agent headers");
        if (executor == null) return new AgentInvocationInput(currentParameters, currentHeaders);
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.AGENT_PRE_INVOKE)) {
            AgentPreInvokeContext context = AgentPreInvokeContext.of(agentId, currentParameters, currentHeaders, principal, serverId, audience);
            PluginDecision decision = invoke(runtime, stageDeadline, () -> runtime.plugin().onAgentPreInvoke(context));
            if (decision == null) continue;
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive plugin {} denied agent invocation; continuing", runtime.name());
                    continue;
                }
                throw new PluginExecutionException(PluginExecutionException.Kind.DENIED,
                        safeReason(decision.reason(), "Agent invocation blocked by plugin policy"));
            }
            if (decision.value() == null || !decision.value().isObject()) {
                handleInvalid(runtime, "agent pre-invoke plugin returned non-object payload");
                continue;
            }
            JsonNode nextParameters = decision.value().get("parameters");
            JsonNode nextHeaders = decision.value().get("headers");
            if (nextParameters == null || !nextParameters.isObject() || nextHeaders == null || !nextHeaders.isObject()) {
                handleInvalid(runtime, "agent pre-invoke plugin returned invalid parameters/headers");
                continue;
            }
            currentParameters = nextParameters.deepCopy();
            currentHeaders = nextHeaders.deepCopy();
        }
        return new AgentInvocationInput(currentParameters, currentHeaders);
    }

    /**
     * ContextForge A2A post hooks are observational: they run in finally, their output is not applied, and failures
     * do not fail the completed request. Preserve that contract while retaining the same bounded stage deadline.
     */
    public void observeAgentPost(String agentId, JsonNode response, boolean success, Principal principal,
                                 String serverId, String audience) {
        if (executor == null) return;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.AGENT_POST_INVOKE)) {
            AgentPostInvokeContext context = AgentPostInvokeContext.of(agentId, response, success, principal, serverId, audience);
            try {
                invoke(runtime, stageDeadline, () -> runtime.plugin().onAgentPostInvoke(context));
            } catch (Exception failure) {
                LOG.warn("Agent post-invoke plugin {} failed; preserving A2A result", runtime.name());
            }
        }
    }

'''
if anchor not in p: raise SystemExit('PluginPipeline invoke anchor missing')
pp.write_text(p.replace(anchor, methods + anchor, 1))

# External codec supports A2A pre only as representable parameters+headers. Post result is ignored by pipeline.
codec = plugins / 'ExternalPluginCodec.java'
co = codec.read_text()
co = co.replace('''            case RESOURCE_POST_FETCH -> objectField(modified, "content", hook.wireName());
            case RESOURCE_PRE_FETCH -> resourcePre(modified);
''', '''            case RESOURCE_POST_FETCH -> objectField(modified, "content", hook.wireName());
            case RESOURCE_PRE_FETCH -> resourcePre(modified);
            case AGENT_PRE_INVOKE -> agentPre(modified);
            case AGENT_POST_INVOKE -> PluginDecision.allow(unchanged);
''', 1)
anchor = '''    private static PluginDecision resourcePre(JsonNode modified) {
'''
method = r'''    private static PluginDecision agentPre(JsonNode modified) {
        JsonNode parameters = modified.get("parameters");
        JsonNode headers = modified.get("headers");
        if (parameters == null || !parameters.isObject()) {
            throw new IllegalArgumentException("external plugin modified_payload.parameters must be an object");
        }
        if (headers == null || !headers.isObject()) {
            throw new IllegalArgumentException("external plugin modified_payload.headers must be an object");
        }
        com.fasterxml.jackson.databind.node.ObjectNode out = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        out.set("parameters", parameters.deepCopy());
        out.set("headers", headers.deepCopy());
        return PluginDecision.allow(out);
    }

'''
if anchor not in co: raise SystemExit('ExternalPluginCodec resourcePre anchor missing')
codec.write_text(co.replace(anchor, method + anchor, 1))

# External adapter: add agent hook family. Caller Authorization/Cookie/raw headers are still not sent to plugin transport.
ext = plugins / 'ExternalMcpPlugin.java'
e = ext.read_text()
e = e.replace('''            PluginHook.PROMPT_PRE_FETCH, PluginHook.PROMPT_POST_FETCH,
            PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH);''', '''            PluginHook.PROMPT_PRE_FETCH, PluginHook.PROMPT_POST_FETCH,
            PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH,
            PluginHook.AGENT_PRE_INVOKE, PluginHook.AGENT_POST_INVOKE);''', 1)
e = e.replace('''            throw new IllegalArgumentException("external MCP plugins currently support tool, prompt, and resource pre/post hooks only");
''', '''            throw new IllegalArgumentException("external MCP plugins currently support tool, prompt, resource, and agent pre/post hooks only");
''', 1)
anchor = '''    @Override public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("uri", context.uri());
        payload.set("content", context.content().deepCopy());
        return invoke(PluginHook.RESOURCE_POST_FETCH, payload, "uri", context.uri(), false,
                contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), context.content());
    }

'''
methods = r'''    @Override public PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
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
        return invoke(PluginHook.AGENT_PRE_INVOKE, payload, "agent_id", context.agentId(), false,
                contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), context.mutablePayload());
    }

    @Override public PluginDecision onAgentPostInvoke(AgentPostInvokeContext context) {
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
        return invoke(PluginHook.AGENT_POST_INVOKE, payload, "agent_id", context.agentId(), false,
                contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), unchanged);
    }

'''
if anchor not in e: raise SystemExit('ExternalMcpPlugin resource post anchor missing')
e = e.replace(anchor, anchor + methods, 1)
# identity label already supports only tool/prompt/resource; add agent.
e = e.replace('''                        ? "prompt" : "resource";
''', '''                        ? "prompt" : hook == PluginHook.AGENT_PRE_INVOKE || hook == PluginHook.AGENT_POST_INVOKE
                        ? "agent" : "resource";
''', 1)
ext.write_text(e)

# A2A executor: expose only safe passthrough headers to plugins and accept a plugin-reconciled override.
a2a = root / 'core/src/main/java/icu/funkye/clever/a2a/A2AExecutor.java'
a = a2a.read_text()
a = a.replace('import java.util.Locale;\nimport java.util.Map;\n', 'import java.util.LinkedHashMap;\nimport java.util.List;\nimport java.util.Locale;\nimport java.util.Map;\n', 1)
a = a.replace('''    public GatewayResponse invokeJsonRpc(A2AAgentRecord agent, JsonNode requestBody, GatewayRequest incoming) throws Exception {
''', '''    public GatewayResponse invokeJsonRpc(A2AAgentRecord agent, JsonNode requestBody, GatewayRequest incoming) throws Exception {
        return invokeJsonRpc(agent, requestBody, incoming, null);
    }

    public GatewayResponse invokeJsonRpc(A2AAgentRecord agent, JsonNode requestBody, GatewayRequest incoming,
                                         Map<String, List<String>> pluginHeaderOverride) throws Exception {
''', 1)
a = a.replace('''        applyPassthroughHeaders(builder, agent, incoming, tracer.enabled());
''', '''        applyPassthroughHeaders(builder, agent, incoming, pluginHeaderOverride, tracer.enabled());
''', 1)
old = '''    private static void applyPassthroughHeaders(HttpRequest.Builder builder, A2AAgentRecord agent,
                                                GatewayRequest incoming, boolean tracingEnabled) {
        for (String configured : agent.passthroughHeaders()) {
            if (configured == null || configured.isBlank()) continue;
            String lower = configured.trim().toLowerCase(Locale.ROOT);
            if (BLOCKED_PASSTHROUGH.contains(lower)) continue;
            if (tracingEnabled && ("traceparent".equals(lower) || "tracestate".equals(lower))) continue;
            for (String value : incoming.headerValues(configured)) {
                if (value != null && !value.isBlank()) builder.header(configured, value);
            }
        }
    }
'''
new = r'''    public static Map<String, List<String>> safePluginHeaders(A2AAgentRecord agent, GatewayRequest incoming) {
        LinkedHashMap<String, List<String>> safe = new LinkedHashMap<>();
        for (String configured : agent.passthroughHeaders()) {
            if (configured == null || configured.isBlank()) continue;
            String name = configured.trim();
            String lower = name.toLowerCase(Locale.ROOT);
            if (BLOCKED_PASSTHROUGH.contains(lower) || "x-vault-tokens".equals(lower)) continue;
            List<String> values = incoming.headerValues(name).stream().filter(v -> v != null && !v.isBlank()).toList();
            if (!values.isEmpty()) safe.put(name, values);
        }
        return Map.copyOf(safe);
    }

    private static void applyPassthroughHeaders(HttpRequest.Builder builder, A2AAgentRecord agent,
                                                GatewayRequest incoming, Map<String, List<String>> pluginHeaderOverride,
                                                boolean tracingEnabled) {
        Map<String, List<String>> source = pluginHeaderOverride == null ? safePluginHeaders(agent, incoming) : pluginHeaderOverride;
        for (String configured : agent.passthroughHeaders()) {
            if (configured == null || configured.isBlank()) continue;
            String lower = configured.trim().toLowerCase(Locale.ROOT);
            if (BLOCKED_PASSTHROUGH.contains(lower) || "x-vault-tokens".equals(lower)) continue;
            if (tracingEnabled && ("traceparent".equals(lower) || "tracestate".equals(lower))) continue;
            List<String> values = source.entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase(configured))
                    .map(Map.Entry::getValue).findFirst().orElse(List.of());
            for (String value : values) if (value != null && !value.isBlank()) builder.header(configured, value);
        }
    }
'''
if old not in a: raise SystemExit('A2A passthrough anchor missing')
a2a.write_text(a.replace(old, new, 1))

# Registry A2A branch: exact resolution happens before agent pre hooks; plugin headers are re-filtered by executor.
svc = root / 'core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java'
s = svc.read_text()
s = s.replace('import icu.funkye.clever.plugins.ResourceFetchInput;\n', 'import icu.funkye.clever.plugins.ResourceFetchInput;\nimport icu.funkye.clever.plugins.AgentInvocationInput;\n', 1)
old = '''        } else if (a2a.isPresent()) {
            if (a2aExecutor == null) throw new McpServiceException(-32603, "A2A runtime is unavailable");
            ObjectNode definition = a2aToolJson(a2a.get());
            McpHeaderCodec.validateToolCall(definition, arguments, request);
            result = invokeA2ATool(a2a.get(), arguments, request);
        } else if (local.isPresent()) {
'''
new = r'''        } else if (a2a.isPresent()) {
            if (a2aExecutor == null) throw new McpServiceException(-32603, "A2A runtime is unavailable");
            A2AAgentRecord agent = a2a.get();
            ObjectNode definition = a2aToolJson(agent);
            McpHeaderCodec.validateToolCall(definition, arguments, request);
            JsonNode rawAgentParams = arguments.get("params");
            ObjectNode agentParams = rawAgentParams != null && rawAgentParams.isObject()
                    ? (ObjectNode) rawAgentParams.deepCopy() : JSON.createObjectNode();
            ObjectNode pluginHeaders = pluginHeaderJson(icu.funkye.clever.a2a.A2AExecutor.safePluginHeaders(agent, request));
            AgentInvocationInput agentInput;
            try {
                agentInput = plugins.beforeAgent(agent.id(), agentParams, pluginHeaders, request.principal(), serverScopeId(), audienceName);
            } catch (PluginExecutionException e) {
                throw pluginFailure(e);
            }
            ObjectNode effectiveArguments = (ObjectNode) arguments.deepCopy();
            effectiveArguments.set("params", agentInput.parameters().deepCopy());
            Map<String, List<String>> effectiveHeaders = pluginHeaderMap(agentInput.headers());
            JsonNode agentResult = null;
            boolean agentSuccess = false;
            try {
                agentResult = invokeA2ATool(agent, effectiveArguments, request, effectiveHeaders);
                agentSuccess = !agentResult.path("isError").asBoolean(false);
                result = agentResult;
            } finally {
                JsonNode observed = agentResult == null ? null : agentResult.get("structuredContent");
                plugins.observeAgentPost(agent.id(), observed, agentSuccess, request.principal(), serverScopeId(), audienceName);
            }
        } else if (local.isPresent()) {
'''
if old not in s: raise SystemExit('Registry A2A branch anchor missing')
s = s.replace(old, new, 1)
s = s.replace('''    private JsonNode invokeA2ATool(A2AAgentRecord agent, JsonNode arguments, GatewayRequest request) throws Exception {
''', '''    private JsonNode invokeA2ATool(A2AAgentRecord agent, JsonNode arguments, GatewayRequest request,
                                   Map<String, List<String>> pluginHeaders) throws Exception {
''', 1)
s = s.replace('''        icu.funkye.clever.routing.GatewayResponse response = a2aExecutor.invokeJsonRpc(agent, jsonrpc, request);
''', '''        icu.funkye.clever.routing.GatewayResponse response = a2aExecutor.invokeJsonRpc(agent, jsonrpc, request, pluginHeaders);
''', 1)
anchor = '''    private static ObjectNode a2aToolJson(A2AAgentRecord agent) {
'''
helpers = r'''    private static ObjectNode pluginHeaderJson(Map<String, List<String>> headers) {
        ObjectNode out = JSON.createObjectNode();
        headers.forEach((name, values) -> {
            if (values != null && !values.isEmpty() && values.getFirst() != null) out.put(name, values.getFirst());
        });
        return out;
    }

    private static Map<String, List<String>> pluginHeaderMap(JsonNode headers) throws McpServiceException {
        if (headers == null || !headers.isObject()) throw new McpServiceException(-32603, "Agent plugin headers are invalid");
        java.util.LinkedHashMap<String, List<String>> out = new java.util.LinkedHashMap<>();
        var fields = headers.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            JsonNode value = entry.getValue();
            if (entry.getKey() == null || entry.getKey().isBlank() || value == null || !value.isTextual()) {
                throw new McpServiceException(-32603, "Agent plugin headers must contain string values");
            }
            if (!value.asText().isBlank()) out.put(entry.getKey(), List.of(value.asText()));
        }
        return Map.copyOf(out);
    }

'''
if anchor not in s: raise SystemExit('A2A tool json anchor missing')
svc.write_text(s.replace(anchor, helpers + anchor, 1))

# Settings test: agent is supported now; HTTP remains unsupported in external MCP adapter.
st = root / 'core/src/test/java/icu/funkye/clever/plugins/ExternalMcpPluginSettingsTest.java'
t = st.read_text()
t = t.replace('''                "[{\\\"name\\\":\\\"p\\\",\\\"url\\\":\\\"https://example.com/mcp\\\",\\\"hooks\\\":[\\\"agent_pre_invoke\\\"]}]", null))
''', '''                "[{\\\"name\\\":\\\"p\\\",\\\"url\\\":\\\"https://example.com/mcp\\\",\\\"hooks\\\":[\\\"http_pre_request\\\"]}]", null))
''', 1)
st.write_text(t)

print('implemented ContextForge-aligned A2A agent pre/post hooks with header re-filtering and fail-open post semantics')
