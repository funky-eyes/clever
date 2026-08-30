#!/usr/bin/env python3
from pathlib import Path

root = Path.cwd()
plugins = root / 'core/src/main/java/icu/funkye/clever/plugins'

(plugins / 'PromptPreFetchContext.java').write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.Principal;
import java.util.Set;

/** Immutable, secret-minimized prompt input exposed after authorization and exact prompt resolution. */
public record PromptPreFetchContext(
        String promptName, JsonNode arguments, String subject, String credentialType,
        Set<String> permissions, Set<String> teams, String serverId, String audience) {
    public PromptPreFetchContext {
        if (promptName == null || promptName.isBlank()) throw new IllegalArgumentException("promptName is required");
        if (arguments == null || !arguments.isObject()) throw new IllegalArgumentException("prompt arguments must be a JSON object");
        arguments = arguments.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    static PromptPreFetchContext of(String promptName, JsonNode arguments, Principal principal, String serverId, String audience) {
        return new PromptPreFetchContext(promptName, arguments, principal == null ? null : principal.subject(),
                principal == null ? "anonymous" : principal.credentialType().name().toLowerCase(java.util.Locale.ROOT),
                principal == null ? Set.of() : principal.allPermissions(), principal == null ? Set.of() : principal.teams(),
                serverId, audience);
    }
}
''')

(plugins / 'PromptPostFetchContext.java').write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.Principal;
import java.util.Set;

/** Immutable prompt result exposed to plugins after the authorized provider has rendered/fetched it. */
public record PromptPostFetchContext(
        String promptName, JsonNode arguments, JsonNode result, String subject, String credentialType,
        Set<String> permissions, Set<String> teams, String serverId, String audience) {
    public PromptPostFetchContext {
        if (promptName == null || promptName.isBlank()) throw new IllegalArgumentException("promptName is required");
        if (arguments == null || !arguments.isObject()) throw new IllegalArgumentException("prompt arguments must be a JSON object");
        if (result == null || !result.isObject()) throw new IllegalArgumentException("prompt result must be a JSON object");
        arguments = arguments.deepCopy();
        result = result.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    static PromptPostFetchContext of(String promptName, JsonNode arguments, JsonNode result, Principal principal,
                                     String serverId, String audience) {
        return new PromptPostFetchContext(promptName, arguments, result, principal == null ? null : principal.subject(),
                principal == null ? "anonymous" : principal.credentialType().name().toLowerCase(java.util.Locale.ROOT),
                principal == null ? Set.of() : principal.allPermissions(), principal == null ? Set.of() : principal.teams(),
                serverId, audience);
    }
}
''')

(plugins / 'ResourceFetchInput.java').write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;

/** Resource pre-fetch output. The URI is re-authorized by the gateway before any provider fetch. */
public record ResourceFetchInput(String uri, JsonNode metadata) {
    public ResourceFetchInput {
        if (uri == null || uri.isBlank()) throw new IllegalArgumentException("resource uri is required");
        if (metadata == null || !metadata.isObject()) throw new IllegalArgumentException("resource metadata must be a JSON object");
        uri = uri.trim();
        metadata = metadata.deepCopy();
    }
}
''')

(plugins / 'ResourcePreFetchContext.java').write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;
import java.util.Set;

/** Immutable, secret-minimized resource request exposed only after original-URI authorization. */
public record ResourcePreFetchContext(
        String uri, JsonNode metadata, String subject, String credentialType,
        Set<String> permissions, Set<String> teams, String serverId, String audience) {
    public ResourcePreFetchContext {
        if (uri == null || uri.isBlank()) throw new IllegalArgumentException("resource uri is required");
        if (metadata == null || !metadata.isObject()) throw new IllegalArgumentException("resource metadata must be a JSON object");
        uri = uri.trim();
        metadata = metadata.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    public ObjectNode payload() {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("uri", uri);
        out.set("metadata", metadata.deepCopy());
        return out;
    }

    static ResourcePreFetchContext of(String uri, JsonNode metadata, Principal principal, String serverId, String audience) {
        return new ResourcePreFetchContext(uri, metadata, principal == null ? null : principal.subject(),
                principal == null ? "anonymous" : principal.credentialType().name().toLowerCase(java.util.Locale.ROOT),
                principal == null ? Set.of() : principal.allPermissions(), principal == null ? Set.of() : principal.teams(),
                serverId, audience);
    }
}
''')

(plugins / 'ResourcePostFetchContext.java').write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.Principal;
import java.util.Set;

/** One MCP ResourceContent item exposed after authorized provider fetch. */
public record ResourcePostFetchContext(
        String uri, JsonNode content, String subject, String credentialType,
        Set<String> permissions, Set<String> teams, String serverId, String audience) {
    public ResourcePostFetchContext {
        if (uri == null || uri.isBlank()) throw new IllegalArgumentException("resource uri is required");
        if (content == null || !content.isObject()) throw new IllegalArgumentException("resource content must be a JSON object");
        uri = uri.trim();
        content = content.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    static ResourcePostFetchContext of(String uri, JsonNode content, Principal principal, String serverId, String audience) {
        return new ResourcePostFetchContext(uri, content, principal == null ? null : principal.subject(),
                principal == null ? "anonymous" : principal.credentialType().name().toLowerCase(java.util.Locale.ROOT),
                principal == null ? Set.of() : principal.allPermissions(), principal == null ? Set.of() : principal.teams(),
                serverId, audience);
    }
}
''')

# Extend build-time plugin SPI.
cp = plugins / 'CleverPlugin.java'
c = cp.read_text()
anchor = '''    default PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
        return PluginDecision.allow(context.result());
    }
}'''
replacement = '''    default PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
        return PluginDecision.allow(context.result());
    }

    default PluginDecision onPromptPreFetch(PromptPreFetchContext context) {
        return PluginDecision.allow(context.arguments());
    }

    default PluginDecision onPromptPostFetch(PromptPostFetchContext context) {
        return PluginDecision.allow(context.result());
    }

    default PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
        return PluginDecision.allow(context.payload());
    }

    default PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        return PluginDecision.allow(context.content());
    }
}'''
if anchor not in c: raise SystemExit('CleverPlugin anchor missing')
cp.write_text(c.replace(anchor, replacement, 1))

# Extend shared bounded pipeline. One stage deadline covers all ResourceContent items.
pp = plugins / 'PluginPipeline.java'
p = pp.read_text()
p = p.replace('import com.fasterxml.jackson.databind.node.ObjectNode;\n',
              'import com.fasterxml.jackson.databind.node.ArrayNode;\nimport com.fasterxml.jackson.databind.node.JsonNodeFactory;\nimport com.fasterxml.jackson.databind.node.ObjectNode;\n', 1)
anchor = '''    private PluginDecision invoke(PluginRegistry.RuntimePlugin runtime, long stageDeadline, Callable<PluginDecision> call)
'''
methods = r'''    public JsonNode beforePrompt(String name, JsonNode arguments, Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        JsonNode current = requireObject(arguments == null ? null : arguments.deepCopy(), "prompt arguments");
        if (executor == null) return current;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.PROMPT_PRE_FETCH)) {
            PromptPreFetchContext context = PromptPreFetchContext.of(name, current, principal, serverId, audience);
            PluginDecision decision = invoke(runtime, stageDeadline, () -> runtime.plugin().onPromptPreFetch(context));
            if (decision == null) continue;
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive plugin {} denied prompt fetch; continuing", runtime.name());
                    continue;
                }
                throw new PluginExecutionException(PluginExecutionException.Kind.DENIED,
                        safeReason(decision.reason(), "Prompt fetch blocked by plugin policy"));
            }
            if (decision.value() == null || !decision.value().isObject()) {
                handleInvalid(runtime, "prompt pre-fetch plugin returned non-object arguments");
                continue;
            }
            current = decision.value().deepCopy();
        }
        return current;
    }

    public JsonNode afterPrompt(String name, JsonNode arguments, JsonNode result, Principal principal,
                                String serverId, String audience) throws PluginExecutionException {
        JsonNode current = requireObject(result == null ? null : result.deepCopy(), "prompt result");
        if (executor == null) return current;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.PROMPT_POST_FETCH)) {
            PromptPostFetchContext context = PromptPostFetchContext.of(name, arguments, current, principal, serverId, audience);
            PluginDecision decision = invoke(runtime, stageDeadline, () -> runtime.plugin().onPromptPostFetch(context));
            if (decision == null) continue;
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive plugin {} denied prompt result; continuing", runtime.name());
                    continue;
                }
                throw new PluginExecutionException(PluginExecutionException.Kind.DENIED,
                        safeReason(decision.reason(), "Prompt result blocked by plugin policy"));
            }
            if (decision.value() == null || !decision.value().isObject()) {
                handleInvalid(runtime, "prompt post-fetch plugin returned non-object result");
                continue;
            }
            current = decision.value().deepCopy();
        }
        return current;
    }

    public ResourceFetchInput beforeResource(String uri, JsonNode metadata, Principal principal,
                                             String serverId, String audience) throws PluginExecutionException {
        String currentUri = requiredText(uri, "resource uri");
        JsonNode currentMetadata = requireObject(metadata == null ? null : metadata.deepCopy(), "resource metadata");
        if (executor == null) return new ResourceFetchInput(currentUri, currentMetadata);
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.RESOURCE_PRE_FETCH)) {
            ResourcePreFetchContext context = ResourcePreFetchContext.of(currentUri, currentMetadata, principal, serverId, audience);
            PluginDecision decision = invoke(runtime, stageDeadline, () -> runtime.plugin().onResourcePreFetch(context));
            if (decision == null) continue;
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive plugin {} denied resource fetch; continuing", runtime.name());
                    continue;
                }
                throw new PluginExecutionException(PluginExecutionException.Kind.DENIED,
                        safeReason(decision.reason(), "Resource fetch blocked by plugin policy"));
            }
            if (decision.value() == null || !decision.value().isObject()) {
                handleInvalid(runtime, "resource pre-fetch plugin returned non-object payload");
                continue;
            }
            JsonNode nextUri = decision.value().get("uri");
            JsonNode nextMetadata = decision.value().get("metadata");
            if (nextUri == null || !nextUri.isTextual() || nextUri.asText().isBlank()
                    || nextMetadata == null || !nextMetadata.isObject()) {
                handleInvalid(runtime, "resource pre-fetch plugin returned invalid uri/metadata");
                continue;
            }
            currentUri = nextUri.asText().trim();
            currentMetadata = nextMetadata.deepCopy();
        }
        return new ResourceFetchInput(currentUri, currentMetadata);
    }

    public JsonNode afterResource(String uri, JsonNode result, Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        JsonNode copied = requireObject(result == null ? null : result.deepCopy(), "resource result");
        ObjectNode current = (ObjectNode) copied;
        JsonNode rawContents = current.get("contents");
        if (rawContents == null || !rawContents.isArray()) {
            throw new IllegalArgumentException("resource result.contents must be a JSON array");
        }
        if (executor == null) return current;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.RESOURCE_POST_FETCH)) {
            ArrayNode nextContents = JsonNodeFactory.instance.arrayNode();
            for (JsonNode content : current.withArray("contents")) {
                if (content == null || !content.isObject()) {
                    handleInvalid(runtime, "resource post-fetch received non-object ResourceContent");
                    nextContents.add(content == null ? JsonNodeFactory.instance.nullNode() : content.deepCopy());
                    continue;
                }
                ResourcePostFetchContext context = ResourcePostFetchContext.of(uri, content, principal, serverId, audience);
                PluginDecision decision = invoke(runtime, stageDeadline, () -> runtime.plugin().onResourcePostFetch(context));
                if (decision == null) {
                    nextContents.add(content.deepCopy());
                    continue;
                }
                if (!decision.allowed()) {
                    if (runtime.mode() == PluginMode.PERMISSIVE) {
                        LOG.warn("Permissive plugin {} denied resource content; continuing", runtime.name());
                        nextContents.add(content.deepCopy());
                        continue;
                    }
                    throw new PluginExecutionException(PluginExecutionException.Kind.DENIED,
                            safeReason(decision.reason(), "Resource content blocked by plugin policy"));
                }
                if (decision.value() == null || !decision.value().isObject()) {
                    handleInvalid(runtime, "resource post-fetch plugin returned non-object content");
                    nextContents.add(content.deepCopy());
                    continue;
                }
                nextContents.add(decision.value().deepCopy());
            }
            current.set("contents", nextContents);
        }
        return current;
    }

    private static String requiredText(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
        return value.trim();
    }

'''
if anchor not in p: raise SystemExit('PluginPipeline invoke anchor missing')
pp.write_text(p.replace(anchor, methods + anchor, 1))

# Strict external codec: only fields allowed by the hook contract are materialized.
codec = plugins / 'ExternalPluginCodec.java'
codec.write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;

/** Strict ContextForge-compatible PluginResult decoder. */
final class ExternalPluginCodec {
    private ExternalPluginCodec() {}

    static PluginDecision decode(JsonNode mcpResult, PluginHook hook, JsonNode unchanged) {
        JsonNode modified = validatedModifiedPayload(mcpResult);
        JsonNode body = mcpResult.get("structuredContent");
        boolean proceed = body.get("continue_processing").booleanValue();
        JsonNode violation = body.get("violation");
        if (!proceed) {
            if (modified != null) throw new IllegalArgumentException("blocked external plugin result cannot include modified_payload");
            String reason = violation != null && violation.isObject() ? text(violation, "reason") : null;
            if (reason == null || reason.isBlank()) reason = "Blocked by external plugin";
            return PluginDecision.deny(reason);
        }
        if (violation != null && !violation.isNull()) throw new IllegalArgumentException("continuing external plugin result cannot include violation");
        if (modified == null) return PluginDecision.allow(unchanged);

        return switch (hook) {
            case TOOL_PRE_INVOKE, PROMPT_PRE_FETCH -> objectField(modified, "args", hook.wireName());
            case TOOL_POST_INVOKE, PROMPT_POST_FETCH -> objectField(modified, "result", hook.wireName());
            case RESOURCE_POST_FETCH -> objectField(modified, "content", hook.wireName());
            case RESOURCE_PRE_FETCH -> resourcePre(modified);
            default -> throw new IllegalArgumentException("unsupported external plugin hook result: " + hook.wireName());
        };
    }

    static String payloadText(JsonNode mcpResult, String field) {
        JsonNode modified = modifiedPayload(mcpResult);
        return modified != null && modified.isObject() ? text(modified, field) : null;
    }

    private static PluginDecision resourcePre(JsonNode modified) {
        JsonNode uri = modified.get("uri");
        JsonNode metadata = modified.get("metadata");
        if (uri == null || !uri.isTextual() || uri.asText().isBlank()) {
            throw new IllegalArgumentException("external plugin modified_payload.uri must be non-blank text");
        }
        if (metadata == null || !metadata.isObject()) {
            throw new IllegalArgumentException("external plugin modified_payload.metadata must be an object");
        }
        return PluginDecision.allow(modified.deepCopy());
    }

    private static PluginDecision objectField(JsonNode modified, String field, String hook) {
        JsonNode value = modified.get(field);
        if (value == null || !value.isObject()) {
            throw new IllegalArgumentException("external plugin " + hook + " modified_payload." + field + " must be an object");
        }
        return PluginDecision.allow(value.deepCopy());
    }

    private static JsonNode validatedModifiedPayload(JsonNode mcpResult) {
        if (mcpResult == null || !mcpResult.isObject()) throw new IllegalArgumentException("external plugin MCP result must be an object");
        if (!"complete".equals(mcpResult.path("resultType").asText())) {
            throw new IllegalArgumentException("external plugin must return a complete MCP result");
        }
        JsonNode body = mcpResult.get("structuredContent");
        if (body == null || !body.isObject()) throw new IllegalArgumentException("external plugin structuredContent must be an object");
        JsonNode continueNode = body.get("continue_processing");
        if (continueNode == null || !continueNode.isBoolean()) throw new IllegalArgumentException("external plugin continue_processing must be boolean");
        JsonNode modified = body.get("modified_payload");
        if (modified == null || modified.isNull()) return null;
        if (!modified.isObject()) throw new IllegalArgumentException("external plugin modified_payload must be an object");
        return modified;
    }

    private static JsonNode modifiedPayload(JsonNode mcpResult) {
        JsonNode body = mcpResult == null ? null : mcpResult.get("structuredContent");
        JsonNode modified = body == null ? null : body.get("modified_payload");
        return modified != null && !modified.isNull() ? modified : null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
''')

# External MCP adapter now supports prompt/resource hooks, still without caller headers/credentials.
external = plugins / 'ExternalMcpPlugin.java'
external.write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.upstream.McpUpstreamClient;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Out-of-process MCP Streamable HTTP plugin. Caller credentials/headers are never forwarded. */
public final class ExternalMcpPlugin implements CleverPlugin {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<PluginHook> SUPPORTED = Set.of(
            PluginHook.TOOL_PRE_INVOKE, PluginHook.TOOL_POST_INVOKE,
            PluginHook.PROMPT_PRE_FETCH, PluginHook.PROMPT_POST_FETCH,
            PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH);
    private final String name;
    private final String description;
    private final String version;
    private final PluginMode mode;
    private final int priority;
    private final Set<PluginHook> hooks;
    private final Set<String> tags;
    private final McpUpstreamClient upstream;
    private final GatewayRecord target;

    public ExternalMcpPlugin(String name, String description, String version, String url, PluginMode mode,
                             int priority, Set<PluginHook> hooks, Set<String> tags, McpUpstreamClient upstream) {
        this.name = required(name, "external plugin name");
        this.description = description == null ? "" : description.trim();
        this.version = version == null ? "" : version.trim();
        this.mode = Objects.requireNonNull(mode, "mode");
        this.priority = priority;
        if (priority < -10000 || priority > 10000) throw new IllegalArgumentException("external plugin priority must be between -10000 and 10000");
        this.hooks = Set.copyOf(Objects.requireNonNull(hooks, "hooks"));
        if (this.hooks.isEmpty()) throw new IllegalArgumentException("external plugin hooks must not be empty");
        if (!SUPPORTED.containsAll(this.hooks)) {
            throw new IllegalArgumentException("external MCP plugins currently support tool, prompt, and resource pre/post hooks only");
        }
        this.tags = Set.copyOf(tags == null ? Set.of() : tags);
        this.upstream = Objects.requireNonNull(upstream, "upstream");
        java.net.URI uri;
        try { uri = java.net.URI.create(required(url, "external plugin url")); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("external plugin url is invalid", e); }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) || uri.getHost() == null) {
            throw new IllegalArgumentException("external plugin url must be absolute http/https");
        }
        this.target = new GatewayRecord("external-plugin:" + this.name, this.name, uri.toString(), "streamable-http", "open", null,
                true, icu.funkye.clever.registry.Visibility.PRIVATE, null, "system", Map.of(), List.of(), 0, 0, 1, 0, 0, 0);
    }

    @Override public String name() { return name; }
    @Override public String kind() { return "external-mcp"; }
    @Override public String description() { return description; }
    @Override public String version() { return version; }
    @Override public PluginMode mode() { return mode; }
    @Override public int priority() { return priority; }
    @Override public Set<PluginHook> hooks() { return hooks; }
    @Override public Set<String> tags() { return tags; }

    @Override public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("name", context.toolName());
        payload.set("args", context.arguments().deepCopy());
        payload.set("headers", JSON.createObjectNode());
        return invoke(PluginHook.TOOL_PRE_INVOKE, payload, "name", context.toolName(), false,
                contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), context.arguments());
    }

    @Override public PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("name", context.toolName());
        payload.set("result", context.result().deepCopy());
        return invoke(PluginHook.TOOL_POST_INVOKE, payload, "name", context.toolName(), false,
                contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), context.result());
    }

    @Override public PluginDecision onPromptPreFetch(PromptPreFetchContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("name", context.promptName());
        payload.set("args", context.arguments().deepCopy());
        return invoke(PluginHook.PROMPT_PRE_FETCH, payload, "name", context.promptName(), false,
                contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), context.arguments());
    }

    @Override public PluginDecision onPromptPostFetch(PromptPostFetchContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("name", context.promptName());
        payload.set("result", context.result().deepCopy());
        return invoke(PluginHook.PROMPT_POST_FETCH, payload, "name", context.promptName(), false,
                contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), context.result());
    }

    @Override public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
        ObjectNode payload = context.payload();
        return invoke(PluginHook.RESOURCE_PRE_FETCH, payload, "uri", context.uri(), true,
                contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), payload);
    }

    @Override public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("uri", context.uri());
        payload.set("content", context.content().deepCopy());
        return invoke(PluginHook.RESOURCE_POST_FETCH, payload, "uri", context.uri(), false,
                contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), context.content());
    }

    private PluginDecision invoke(PluginHook hook, ObjectNode payload, String identityField, String expectedIdentity,
                                  boolean identityMutable, ObjectNode context, JsonNode unchanged) {
        try {
            ObjectNode args = JSON.createObjectNode();
            args.put("plugin_name", name);
            args.set("payload", payload);
            args.set("context", context);
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", args);
            GatewayRequest sanitized = new GatewayRequest("POST", "/external-plugin", null, Map.of(), new byte[0], null);
            JsonNode result = upstream.invoke(target, "tools/call", hook.wireName(), params, sanitized);
            String returnedIdentity = ExternalPluginCodec.payloadText(result, identityField);
            if (!identityMutable && returnedIdentity != null && !returnedIdentity.equals(expectedIdentity)) {
                throw new IllegalArgumentException("external plugin cannot change " + identityField + " identity");
            }
            return ExternalPluginCodec.decode(result, hook, unchanged);
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw new IllegalStateException("external MCP plugin invocation failed", e); }
    }

    private static ObjectNode contextNode(String subject, String credentialType, Set<String> permissions, Set<String> teams,
                                          String serverId, String audience) {
        ObjectNode out = JSON.createObjectNode();
        if (subject != null) out.put("subject", subject);
        out.put("credentialType", credentialType == null ? "anonymous" : credentialType);
        ArrayNode p = out.putArray("permissions"); permissions.stream().sorted().forEach(p::add);
        ArrayNode t = out.putArray("teams"); if (teams != null) teams.stream().sorted().forEach(t::add);
        out.put("serverId", serverId == null ? "" : serverId);
        out.put("audience", audience == null ? "model" : audience);
        return out;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value.trim();
    }
}
''')

# Wire prompt/resource hooks only after permission+visibility+server-scope exact resolution.
service = root / 'core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java'
s = service.read_text()
s = s.replace('import icu.funkye.clever.plugins.PluginPipeline;\n',
              'import icu.funkye.clever.plugins.PluginPipeline;\nimport icu.funkye.clever.plugins.ResourceFetchInput;\n', 1)
old = r'''    @Override
    public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
        requirePermission(request.principal(), "resources.read");
        List<ResourceRecord> federated = store.findResourcesByUri(uri).stream()
                .filter(value -> inServer(value.id(), EntityKind.RESOURCE))
                .filter(value -> PermissionPolicy.can(request.principal(), "resources.read", value.visibility(), value.teamId(), value.ownerId()))
                .toList();
        Optional<LocalResourceRecord> local = localCatalog == null ? Optional.empty() : localCatalog.findResourceByUri(uri)
                .filter(LocalResourceRecord::enabled)
                .filter(value -> inServer(value.id(), EntityKind.RESOURCE))
                .filter(value -> PermissionPolicy.can(request.principal(), "resources.read", value.visibility(), value.teamId(), value.ownerId()));
        requireExactlyOne(federated.size() + (local.isPresent() ? 1 : 0), "resource", uri);
        if (local.isPresent()) return readLocalResource(local.get());
        ResourceRecord resource = federated.getFirst();
        return upstream.invoke(gateway(resource.gatewayId()), "resources/read", uri, params, request);
    }

    @Override
    public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) throws Exception {
        requirePermission(request.principal(), "prompts.read");
        List<PromptRecord> federated = store.findPromptsByName(name).stream()
                .filter(value -> inServer(value.id(), EntityKind.PROMPT))
                .filter(value -> PermissionPolicy.can(request.principal(), "prompts.read", value.visibility(), value.teamId(), value.ownerId()))
                .toList();
        Optional<LocalPromptRecord> local = localCatalog == null ? Optional.empty() : localCatalog.findPromptByName(name)
                .filter(LocalPromptRecord::enabled)
                .filter(value -> inServer(value.id(), EntityKind.PROMPT))
                .filter(value -> PermissionPolicy.can(request.principal(), "prompts.read", value.visibility(), value.teamId(), value.ownerId()));
        requireExactlyOne(federated.size() + (local.isPresent() ? 1 : 0), "prompt", name);
        if (local.isPresent()) return renderLocalPrompt(local.get(), params.path("arguments"));
        PromptRecord prompt = federated.getFirst();
        return upstream.invoke(gateway(prompt.gatewayId()), "prompts/get", name, params, request);
    }
'''
new = r'''    @Override
    public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
        requirePermission(request.principal(), "resources.read");
        ResolvedResource original = resolveResource(uri, request);
        JsonNode rawMetadata = params == null ? null : params.get("_meta");
        if (rawMetadata != null && !rawMetadata.isNull() && !rawMetadata.isObject()) {
            throw new McpServiceException(-32602, "Resource _meta must be an object");
        }
        ObjectNode metadata = rawMetadata != null && rawMetadata.isObject()
                ? (ObjectNode) rawMetadata.deepCopy() : JSON.createObjectNode();
        ResourceFetchInput input;
        try {
            input = plugins.beforeResource(uri, metadata, request.principal(), serverScopeId(), "model");
        } catch (PluginExecutionException e) {
            throw pluginFailure(e);
        }

        // A plugin may rewrite the URI, but never the authorization decision: a changed URI is resolved again
        // through the same Layer-1 visibility and server-scope policy before any local/upstream content is read.
        ResolvedResource effective = input.uri().equals(uri) ? original : resolveResource(input.uri(), request);
        ObjectNode forwarded = params != null && params.isObject() ? (ObjectNode) params.deepCopy() : JSON.createObjectNode();
        forwarded.put("uri", input.uri());
        forwarded.set("_meta", input.metadata().deepCopy());
        JsonNode result = effective.local() != null
                ? readLocalResource(effective.local())
                : upstream.invoke(gateway(effective.federated().gatewayId()), "resources/read", input.uri(), forwarded, request);
        try {
            return plugins.afterResource(input.uri(), result, request.principal(), serverScopeId(), "model");
        } catch (PluginExecutionException e) {
            throw pluginFailure(e);
        }
    }

    @Override
    public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) throws Exception {
        requirePermission(request.principal(), "prompts.read");
        List<PromptRecord> federated = store.findPromptsByName(name).stream()
                .filter(value -> inServer(value.id(), EntityKind.PROMPT))
                .filter(value -> PermissionPolicy.can(request.principal(), "prompts.read", value.visibility(), value.teamId(), value.ownerId()))
                .toList();
        Optional<LocalPromptRecord> local = localCatalog == null ? Optional.empty() : localCatalog.findPromptByName(name)
                .filter(LocalPromptRecord::enabled)
                .filter(value -> inServer(value.id(), EntityKind.PROMPT))
                .filter(value -> PermissionPolicy.can(request.principal(), "prompts.read", value.visibility(), value.teamId(), value.ownerId()));
        requireExactlyOne(federated.size() + (local.isPresent() ? 1 : 0), "prompt", name);
        JsonNode rawArguments = params == null ? null : params.get("arguments");
        if (rawArguments != null && !rawArguments.isNull() && !rawArguments.isObject()) {
            throw new McpServiceException(-32602, "Prompt arguments must be an object");
        }
        JsonNode arguments = rawArguments != null && rawArguments.isObject() ? rawArguments : JSON.createObjectNode();
        try {
            arguments = plugins.beforePrompt(name, arguments, request.principal(), serverScopeId(), "model");
        } catch (PluginExecutionException e) {
            throw pluginFailure(e);
        }
        ObjectNode forwarded = params != null && params.isObject() ? (ObjectNode) params.deepCopy() : JSON.createObjectNode();
        forwarded.put("name", name);
        forwarded.set("arguments", arguments.deepCopy());
        JsonNode result = local.isPresent()
                ? renderLocalPrompt(local.get(), arguments)
                : upstream.invoke(gateway(federated.getFirst().gatewayId()), "prompts/get", name, forwarded, request);
        try {
            return plugins.afterPrompt(name, arguments, result, request.principal(), serverScopeId(), "model");
        } catch (PluginExecutionException e) {
            throw pluginFailure(e);
        }
    }

    private ResolvedResource resolveResource(String uri, GatewayRequest request) throws Exception {
        List<ResourceRecord> federated = store.findResourcesByUri(uri).stream()
                .filter(value -> inServer(value.id(), EntityKind.RESOURCE))
                .filter(value -> PermissionPolicy.can(request.principal(), "resources.read", value.visibility(), value.teamId(), value.ownerId()))
                .toList();
        Optional<LocalResourceRecord> local = localCatalog == null ? Optional.empty() : localCatalog.findResourceByUri(uri)
                .filter(LocalResourceRecord::enabled)
                .filter(value -> inServer(value.id(), EntityKind.RESOURCE))
                .filter(value -> PermissionPolicy.can(request.principal(), "resources.read", value.visibility(), value.teamId(), value.ownerId()));
        requireExactlyOne(federated.size() + (local.isPresent() ? 1 : 0), "resource", uri);
        return new ResolvedResource(federated.isEmpty() ? null : federated.getFirst(), local.orElse(null));
    }
'''
if old not in s: raise SystemExit('Registry MCP prompt/resource anchor missing')
s = s.replace(old, new, 1)
end_anchor = '''    private enum ToolAudience { MODEL, APP }
'''
record = '''    private record ResolvedResource(ResourceRecord federated, LocalResourceRecord local) {}

'''
if end_anchor not in s: raise SystemExit('Registry MCP enum anchor missing')
service.write_text(s.replace(end_anchor, record + end_anchor, 1))

print('implemented prompt/resource plugin hooks with visibility-safe resource URI re-resolution')
