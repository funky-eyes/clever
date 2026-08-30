from pathlib import Path

BASE = "f2e5ae0bf50497fab2ac5fb939aaa597ce6c4683"

def read(path): return Path(path).read_text()
def write(path, text):
    p=Path(path); p.parent.mkdir(parents=True, exist_ok=True); p.write_text(text)
def replace(path, old, new):
    text=read(path)
    if text.count(old)!=1: raise SystemExit(f"anchor mismatch {path}: {text.count(old)}")
    write(path, text.replace(old,new))

write("core/src/main/java/icu/funkye/clever/plugins/PluginDecision.java", r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;

/** Explicit plugin outcome. Denial is distinct from plugin failure so policy modes can treat them differently. */
public record PluginDecision(boolean allowed, JsonNode value, String reason) {
    public PluginDecision {
        value = value == null ? null : value.deepCopy();
        reason = reason == null ? "" : reason.trim();
    }

    public static PluginDecision allow(JsonNode value) { return new PluginDecision(true, value, ""); }
    public static PluginDecision deny(String reason) {
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("plugin denial reason is required");
        return new PluginDecision(false, null, reason);
    }
}
''')

write("core/src/main/java/icu/funkye/clever/plugins/ToolPreInvokeContext.java", r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.Principal;
import java.util.Map;
import java.util.Set;

/** Immutable, secret-minimized tool input exposed to build-time plugins. */
public record ToolPreInvokeContext(
        String toolName, JsonNode arguments, String subject, String credentialType,
        Set<String> permissions, Set<String> teams, String serverId, String audience) {
    public ToolPreInvokeContext {
        if (toolName == null || toolName.isBlank()) throw new IllegalArgumentException("toolName is required");
        arguments = arguments == null ? null : arguments.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    static ToolPreInvokeContext of(String toolName, JsonNode arguments, Principal principal, String serverId, String audience) {
        return new ToolPreInvokeContext(toolName, arguments, principal == null ? null : principal.subject(),
                principal == null ? "anonymous" : principal.credentialType().name().toLowerCase(java.util.Locale.ROOT),
                principal == null ? Set.of() : principal.allPermissions(), principal == null ? Set.of() : principal.teams(),
                serverId, audience);
    }
}
''')

write("core/src/main/java/icu/funkye/clever/plugins/ToolPostInvokeContext.java", r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.Principal;
import java.util.Set;

/** Immutable result view for post-invoke policy and transformation plugins. */
public record ToolPostInvokeContext(
        String toolName, JsonNode arguments, JsonNode result, String subject, String credentialType,
        Set<String> permissions, Set<String> teams, String serverId, String audience) {
    public ToolPostInvokeContext {
        if (toolName == null || toolName.isBlank()) throw new IllegalArgumentException("toolName is required");
        arguments = arguments == null ? null : arguments.deepCopy();
        result = result == null ? null : result.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    static ToolPostInvokeContext of(String toolName, JsonNode arguments, JsonNode result, Principal principal,
                                    String serverId, String audience) {
        return new ToolPostInvokeContext(toolName, arguments, result, principal == null ? null : principal.subject(),
                principal == null ? "anonymous" : principal.credentialType().name().toLowerCase(java.util.Locale.ROOT),
                principal == null ? Set.of() : principal.allPermissions(), principal == null ? Set.of() : principal.teams(),
                serverId, audience);
    }
}
''')

write("core/src/main/java/icu/funkye/clever/plugins/PluginExecutionSettings.java", r'''package icu.funkye.clever.plugins;

import java.time.Duration;

public record PluginExecutionSettings(Duration timeout) {
    public PluginExecutionSettings {
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("plugin timeout must be > 0 and <= 30 seconds");
        }
    }
    public static PluginExecutionSettings fromSystem() {
        String raw = System.getenv("CLEVER_PLUGIN_TIMEOUT_MS");
        long millis = raw == null || raw.isBlank() ? 5000L : Long.parseLong(raw.trim());
        return new PluginExecutionSettings(Duration.ofMillis(millis));
    }
}
''')

write("core/src/main/java/icu/funkye/clever/plugins/PluginExecutionException.java", r'''package icu.funkye.clever.plugins;

/** Safe data-plane failure raised by an enforcing plugin. Internal exception details stay in logs. */
public final class PluginExecutionException extends Exception {
    public enum Kind { DENIED, TIMEOUT, FAILURE, INVALID_TRANSFORM }
    private final Kind kind;
    PluginExecutionException(Kind kind, String message) { super(message); this.kind = kind; }
    public Kind kind() { return kind; }
}
''')

write("core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java", r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Deterministic, bounded build-time plugin execution pipeline shared by all MCP-backed tool protocols. */
public final class PluginPipeline implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(PluginPipeline.class);
    private final PluginRegistry registry;
    private final Duration timeout;
    private final ExecutorService executor;

    public PluginPipeline(PluginRegistry registry, PluginExecutionSettings settings) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.timeout = Objects.requireNonNull(settings, "settings").timeout();
        this.executor = registry.globallyEnabled() && registry.hasExecutablePlugins()
                ? Executors.newVirtualThreadPerTaskExecutor() : null;
    }

    public static PluginPipeline disabled() {
        return new PluginPipeline(new PluginRegistry(false, List.of()), new PluginExecutionSettings(Duration.ofSeconds(1)));
    }

    public JsonNode beforeTool(String name, JsonNode arguments, Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        JsonNode current = requireObject(arguments == null ? null : arguments.deepCopy(), "tool arguments");
        if (executor == null) return current;
        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.TOOL_PRE_INVOKE)) {
            ToolPreInvokeContext context = ToolPreInvokeContext.of(name, current, principal, serverId, audience);
            PluginDecision decision = invoke(runtime, () -> runtime.plugin().onToolPreInvoke(context));
            if (decision == null) continue;
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive plugin {} denied tool invocation; continuing", runtime.name());
                    continue;
                }
                throw new PluginExecutionException(PluginExecutionException.Kind.DENIED,
                        safeReason(decision.reason(), "Tool invocation blocked by plugin policy"));
            }
            if (decision.value() == null || !decision.value().isObject()) {
                handleInvalid(runtime, "tool pre-invoke plugin returned non-object arguments");
                continue;
            }
            current = decision.value().deepCopy();
        }
        return current;
    }

    public JsonNode afterTool(String name, JsonNode arguments, JsonNode result, Principal principal,
                              String serverId, String audience) throws PluginExecutionException {
        JsonNode current = result == null ? null : result.deepCopy();
        if (executor == null) return current;
        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.TOOL_POST_INVOKE)) {
            ToolPostInvokeContext context = ToolPostInvokeContext.of(name, arguments, current, principal, serverId, audience);
            PluginDecision decision = invoke(runtime, () -> runtime.plugin().onToolPostInvoke(context));
            if (decision == null) continue;
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive plugin {} denied tool result; continuing", runtime.name());
                    continue;
                }
                throw new PluginExecutionException(PluginExecutionException.Kind.DENIED,
                        safeReason(decision.reason(), "Tool result blocked by plugin policy"));
            }
            if (decision.value() == null) {
                handleInvalid(runtime, "tool post-invoke plugin returned null result");
                continue;
            }
            current = decision.value().deepCopy();
        }
        return current;
    }

    private PluginDecision invoke(PluginRegistry.RuntimePlugin runtime, Callable<PluginDecision> call)
            throws PluginExecutionException {
        Future<PluginDecision> future = executor.submit(call);
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return handleFailure(runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin policy timed out", e);
        } catch (ExecutionException e) {
            return handleFailure(runtime, PluginExecutionException.Kind.FAILURE, "Plugin policy failed", e.getCause());
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "Plugin policy interrupted");
        }
    }

    private PluginDecision handleFailure(PluginRegistry.RuntimePlugin runtime, PluginExecutionException.Kind kind,
                                         String safeMessage, Throwable failure) throws PluginExecutionException {
        LOG.warn("Plugin {} {} at hook execution", runtime.name(), kind.name().toLowerCase(java.util.Locale.ROOT), failure);
        if (runtime.mode() == PluginMode.ENFORCE) throw new PluginExecutionException(kind, safeMessage);
        return null;
    }

    private void handleInvalid(PluginRegistry.RuntimePlugin runtime, String detail) throws PluginExecutionException {
        LOG.warn("Plugin {} produced invalid transform: {}", runtime.name(), detail);
        if (runtime.mode() == PluginMode.ENFORCE) {
            throw new PluginExecutionException(PluginExecutionException.Kind.INVALID_TRANSFORM, "Plugin policy returned invalid data");
        }
    }

    private static JsonNode requireObject(JsonNode node, String label) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException(label + " must be a JSON object");
        return node;
    }
    private static String safeReason(String value, String fallback) { return value == null || value.isBlank() ? fallback : value; }

    @Override public void close() { if (executor != null) executor.close(); }
}
''')

# Extend the SPI without breaking existing plugins.
replace("core/src/main/java/icu/funkye/clever/plugins/CleverPlugin.java",
        "    default int priority() { return 100; }\n}",
        "    default int priority() { return 100; }\n\n"
        "    default PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {\n"
        "        return PluginDecision.allow(context.arguments());\n"
        "    }\n\n"
        "    default PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {\n"
        "        return PluginDecision.allow(context.result());\n"
        "    }\n}")

# Add agent hooks now so discovery is aligned with the current Context Forge hook vocabulary.
replace("core/src/main/java/icu/funkye/clever/plugins/PluginHook.java",
        "    RESOURCE_POST_FETCH(\"resource_post_fetch\"),\n    HTTP_PRE_REQUEST",
        "    RESOURCE_POST_FETCH(\"resource_post_fetch\"),\n"
        "    AGENT_PRE_INVOKE(\"agent_pre_invoke\"),\n"
        "    AGENT_POST_INVOKE(\"agent_post_invoke\"),\n"
        "    HTTP_PRE_REQUEST")

# Retain runtime plugin instances next to immutable descriptors, sorted by the same stable ordering.
p="core/src/main/java/icu/funkye/clever/plugins/PluginRegistry.java"
text=read(p)
text=text.replace("    private final List<PluginDescriptor> plugins;\n",
                  "    private final List<PluginDescriptor> plugins;\n    private final List<RuntimePlugin> runtimePlugins;\n")
text=text.replace("        List<PluginDescriptor> discovered = new ArrayList<>();\n        for (CleverPlugin plugin : installed) discovered.add(describe(Objects.requireNonNull(plugin, \"plugin\")));\n        discovered.sort(Comparator.comparingInt(PluginDescriptor::priority).thenComparing(PluginDescriptor::name));\n        this.plugins = List.copyOf(discovered);",
                  "        List<RuntimePlugin> runtime = new ArrayList<>();\n"
                  "        for (CleverPlugin plugin : installed) {\n"
                  "            CleverPlugin value = Objects.requireNonNull(plugin, \"plugin\");\n"
                  "            PluginDescriptor descriptor = describe(value);\n"
                  "            runtime.add(new RuntimePlugin(descriptor.name(), value, value.mode(), value.priority()));\n"
                  "        }\n"
                  "        runtime.sort(Comparator.comparingInt(RuntimePlugin::priority).thenComparing(RuntimePlugin::name));\n"
                  "        this.runtimePlugins = List.copyOf(runtime);\n"
                  "        this.plugins = runtime.stream().map(v -> describe(v.plugin())).toList();")
text=text.replace("    public List<PluginDescriptor> plugins() { return plugins; }\n",
                  "    public List<PluginDescriptor> plugins() { return plugins; }\n"
                  "    boolean hasExecutablePlugins() { return globallyEnabled && runtimePlugins.stream().anyMatch(v -> v.mode() != PluginMode.DISABLED); }\n"
                  "    List<RuntimePlugin> runtimePlugins(PluginHook hook) {\n"
                  "        if (!globallyEnabled) return List.of();\n"
                  "        return runtimePlugins.stream().filter(v -> v.mode() != PluginMode.DISABLED && v.plugin().hooks().contains(hook)).toList();\n"
                  "    }\n")
text=text.replace("    private static boolean contains(String value, String query) { return value != null && value.toLowerCase(Locale.ROOT).contains(query); }\n}",
                  "    private static boolean contains(String value, String query) { return value != null && value.toLowerCase(Locale.ROOT).contains(query); }\n\n"
                  "    record RuntimePlugin(String name, CleverPlugin plugin, PluginMode mode, int priority) {}\n}")
write(p,text)

# Integrate exactly once around the common resolved tool execution path.
p="core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java"
text=read(p)
text=text.replace("import icu.funkye.clever.observability.PlatformRuntimeMetrics;\n",
                  "import icu.funkye.clever.observability.PlatformRuntimeMetrics;\n"
                  "import icu.funkye.clever.plugins.PluginExecutionException;\n"
                  "import icu.funkye.clever.plugins.PluginPipeline;\n")
text=text.replace("    private final McpAppsPolicy mcpApps;\n", "    private final McpAppsPolicy mcpApps;\n    private final PluginPipeline plugins;\n")
old_ctor='''    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore,
                                     ServerStore serverStore, ServerRecord serverScope,
                                     LocalCatalogStore localCatalog, LocalToolExecutor localToolExecutor,
                                     A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                     PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools,
                                     McpAppsPolicy mcpApps) {
        this.store = store;
'''
new_ctor='''    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore,
                                     ServerStore serverStore, ServerRecord serverScope,
                                     LocalCatalogStore localCatalog, LocalToolExecutor localToolExecutor,
                                     A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                     PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools,
                                     McpAppsPolicy mcpApps) {
        this(store, upstream, taskStore, serverStore, serverScope, localCatalog, localToolExecutor, a2aAgents,
                a2aExecutor, metrics, grpcTools, mcpApps, PluginPipeline.disabled());
    }

    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore,
                                     ServerStore serverStore, ServerRecord serverScope,
                                     LocalCatalogStore localCatalog, LocalToolExecutor localToolExecutor,
                                     A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                     PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools,
                                     McpAppsPolicy mcpApps, PluginPipeline plugins) {
        this.store = store;
'''
if old_ctor not in text: raise SystemExit('service ctor anchor missing')
text=text.replace(old_ctor,new_ctor)
text=text.replace("        this.mcpApps = java.util.Objects.requireNonNull(mcpApps, \"mcpApps\");\n",
                  "        this.mcpApps = java.util.Objects.requireNonNull(mcpApps, \"mcpApps\");\n"
                  "        this.plugins = java.util.Objects.requireNonNull(plugins, \"plugins\");\n")
old='''        JsonNode arguments = params.path("arguments");
        if (!arguments.isObject()) arguments = JSON.createObjectNode();
        if (grpc.isPresent()) {
            ObjectNode definition = grpcTools.toolJson(grpc.get());
            McpHeaderCodec.validateToolCall(definition, arguments, request);
            try {
                return grpcToolResult(grpcTools.invoke(grpc.get(), arguments));
            } catch (GrpcInvocationException failure) {
                return grpcToolFailure(failure.statusCode());
            } catch (IllegalArgumentException failure) {
                throw new McpServiceException(-32602, "Invalid gRPC tool arguments");
            } catch (IllegalStateException failure) {
                throw new McpServiceException(-32603, "gRPC tool metadata is unavailable");
            }
        }
        if (a2a.isPresent()) {
            if (a2aExecutor == null) throw new McpServiceException(-32603, "A2A runtime is unavailable");
            ObjectNode definition = a2aToolJson(a2a.get());
            McpHeaderCodec.validateToolCall(definition, arguments, request);
            return invokeA2ATool(a2a.get(), arguments, request);
        }
        if (local.isPresent()) {
            if (localToolExecutor == null) throw new McpServiceException(-32603, "Local Tool runtime is unavailable");
            ObjectNode definition = toolJson(local.get());
            McpHeaderCodec.validateToolCall(definition, arguments, request);
            return localToolExecutor.execute(local.get(), arguments);
        }
        ToolRecord tool = federated.getFirst();
        ObjectNode definition = toolJson(tool);
        McpHeaderCodec.validateToolCall(definition, arguments, request);
        JsonNode result = upstream.invoke(gateway(tool.gatewayId()), "tools/call", name, params, request);
        return tasks.bindToolResultIfTask(tool, result, request, serverScopeId());
'''
new='''        JsonNode arguments = params.path("arguments");
        if (!arguments.isObject()) arguments = JSON.createObjectNode();
        String audienceName = audience.name().toLowerCase(java.util.Locale.ROOT);
        try {
            arguments = plugins.beforeTool(name, arguments, request.principal(), serverScopeId(), audienceName);
        } catch (PluginExecutionException e) {
            throw pluginFailure(e);
        }

        JsonNode result;
        if (grpc.isPresent()) {
            ObjectNode definition = grpcTools.toolJson(grpc.get());
            McpHeaderCodec.validateToolCall(definition, arguments, request);
            try {
                result = grpcToolResult(grpcTools.invoke(grpc.get(), arguments));
            } catch (GrpcInvocationException failure) {
                result = grpcToolFailure(failure.statusCode());
            } catch (IllegalArgumentException failure) {
                throw new McpServiceException(-32602, "Invalid gRPC tool arguments");
            } catch (IllegalStateException failure) {
                throw new McpServiceException(-32603, "gRPC tool metadata is unavailable");
            }
        } else if (a2a.isPresent()) {
            if (a2aExecutor == null) throw new McpServiceException(-32603, "A2A runtime is unavailable");
            ObjectNode definition = a2aToolJson(a2a.get());
            McpHeaderCodec.validateToolCall(definition, arguments, request);
            result = invokeA2ATool(a2a.get(), arguments, request);
        } else if (local.isPresent()) {
            if (localToolExecutor == null) throw new McpServiceException(-32603, "Local Tool runtime is unavailable");
            ObjectNode definition = toolJson(local.get());
            McpHeaderCodec.validateToolCall(definition, arguments, request);
            result = localToolExecutor.execute(local.get(), arguments);
        } else {
            ToolRecord tool = federated.getFirst();
            ObjectNode definition = toolJson(tool);
            McpHeaderCodec.validateToolCall(definition, arguments, request);
            ObjectNode forwarded = params.deepCopy();
            forwarded.set("arguments", arguments.deepCopy());
            result = upstream.invoke(gateway(tool.gatewayId()), "tools/call", name, forwarded, request);
            result = tasks.bindToolResultIfTask(tool, result, request, serverScopeId());
        }
        try {
            return plugins.afterTool(name, arguments, result, request.principal(), serverScopeId(), audienceName);
        } catch (PluginExecutionException e) {
            throw pluginFailure(e);
        }
'''
if old not in text: raise SystemExit('tool execution anchor missing')
text=text.replace(old,new)
# Insert safe mapping helper before enum declaration near bottom.
marker="    private enum ToolAudience { MODEL, APP }"
if marker not in text: raise SystemExit('audience enum anchor missing')
helper='''    private static McpServiceException pluginFailure(PluginExecutionException failure) {
        return switch (failure.kind()) {
            case DENIED -> new McpServiceException(-32003, failure.getMessage());
            case TIMEOUT -> new McpServiceException(-32004, "Plugin policy timed out");
            case FAILURE, INVALID_TRANSFORM -> new McpServiceException(-32603, "Plugin policy unavailable");
        };
    }

'''
text=text.replace(marker,helper+marker)
write(p,text)

# Wire one shared pipeline into global, virtual-server, and AppBridge services, and lifecycle-close it.
p="core/src/main/java/icu/funkye/clever/CleverApplication.java"
text=read(p)
text=text.replace("import icu.funkye.clever.plugins.PluginApi;\nimport icu.funkye.clever.plugins.PluginRegistry;\n",
                  "import icu.funkye.clever.plugins.PluginApi;\nimport icu.funkye.clever.plugins.PluginExecutionSettings;\n"
                  "import icu.funkye.clever.plugins.PluginPipeline;\nimport icu.funkye.clever.plugins.PluginRegistry;\n")
text=text.replace("        PluginRegistry plugins = PluginRegistry.discoverFromSystem();\n",
                  "        PluginRegistry plugins = PluginRegistry.discoverFromSystem();\n"
                  "        PluginPipeline pluginPipeline = new PluginPipeline(plugins, PluginExecutionSettings.fromSystem());\n")
text=text.replace("                        localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools, mcpAppsPolicy), auth,",
                  "                        localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools, mcpAppsPolicy, pluginPipeline), auth,")
text=text.replace("                        localCatalog, localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools, mcpAppsPolicy))\n",
                  "                        localCatalog, localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools, mcpAppsPolicy, pluginPipeline))\n")
# VirtualServerMcpHandler will be handled by constructor extension below.
text=text.replace("                localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools, mcpAppsPolicy));",
                  "                localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools, mcpAppsPolicy, pluginPipeline));")
text=text.replace("            appBridgeCleanup.close();\n            try { server.close(); } finally {",
                  "            appBridgeCleanup.close();\n            pluginPipeline.close();\n            try { server.close(); } finally {")
write(p,text)

# Extend virtual-server handler while preserving compatibility constructor.
p="core/src/main/java/icu/funkye/clever/servers/VirtualServerMcpHandler.java"
text=read(p)
text=text.replace("import icu.funkye.clever.mcpapps.McpAppsPolicy;\n", "import icu.funkye.clever.mcpapps.McpAppsPolicy;\nimport icu.funkye.clever.plugins.PluginPipeline;\n")
# Locate current longest constructor by MCP Apps policy and delegate.
needle="                                     GrpcMcpToolProvider grpcTools, McpAppsPolicy mcpApps) {\n"
if needle not in text: raise SystemExit('virtual handler ctor anchor missing')
text=text.replace(needle,
                  "                                     GrpcMcpToolProvider grpcTools, McpAppsPolicy mcpApps) {\n"
                  "        this(serverStore, registryStore, upstream, taskStore, auth, authRequired, subscriptions,\n"
                  "                localCatalog, localToolExecutor, a2aAgents, a2aExecutor, metrics, grpcTools, mcpApps, PluginPipeline.disabled());\n"
                  "    }\n\n"
                  "    public VirtualServerMcpHandler(ServerStore serverStore, RegistryStore registryStore, McpUpstreamClient upstream,\n"
                  "                                     TaskStore taskStore, AuthService auth, boolean authRequired, SubscriptionService subscriptions,\n"
                  "                                     LocalCatalogStore localCatalog, LocalToolExecutor localToolExecutor,\n"
                  "                                     A2AAgentStore a2aAgents, A2AExecutor a2aExecutor, PlatformRuntimeMetrics metrics,\n"
                  "                                     GrpcMcpToolProvider grpcTools, McpAppsPolicy mcpApps, PluginPipeline plugins) {\n",1)
text=text.replace("                    localCatalog, localToolExecutor, a2aAgents, a2aExecutor, metrics, grpcTools, mcpApps);",
                  "                    localCatalog, localToolExecutor, a2aAgents, a2aExecutor, metrics, grpcTools, mcpApps, plugins);")
write(p,text)

# Focused pipeline tests: ordering, isolation, timeout/error modes, deny semantics, post-transform.
write("core/src/test/java/icu/funkye/clever/plugins/PluginPipelineTest.java", r'''package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PluginPipelineTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void preTransformsAreDeterministicByPriorityAndInputsAreIsolated() throws Exception {
        List<String> order = new ArrayList<>();
        CleverPlugin late = plugin("late", 20, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), ctx -> {
            order.add("late"); ObjectNode copy=(ObjectNode)ctx.arguments().deepCopy(); copy.put("late", copy.path("early").asInt()+1); return PluginDecision.allow(copy); });
        CleverPlugin early = plugin("early", 10, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), ctx -> {
            order.add("early"); ((ObjectNode)ctx.arguments()).put("attemptedMutation", true); ObjectNode copy=(ObjectNode)ctx.arguments().deepCopy(); copy.put("early", 1); return PluginDecision.allow(copy); });
        ObjectNode original=JSON.createObjectNode().put("x",1);
        try (PluginPipeline pipeline = pipeline(List.of(late, early), 500)) {
            ObjectNode out=(ObjectNode)pipeline.beforeTool("t", original, Principal.bootstrap(), "s", "model");
            assertThat(order).containsExactly("early","late");
            assertThat(out.path("early").asInt()).isEqualTo(1); assertThat(out.path("late").asInt()).isEqualTo(2);
            assertThat(original.has("attemptedMutation")).isFalse();
        }
    }

    @Test void explicitDenialFailsClosedExceptPermissiveMode() throws Exception {
        CleverPlugin deny = plugin("deny", 1, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> PluginDecision.deny("blocked"));
        try (PluginPipeline pipeline=pipeline(List.of(deny),500)) {
            assertThatThrownBy(() -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOf(PluginExecutionException.class).hasMessage("blocked");
        }
        CleverPlugin permissive = plugin("deny", 1, PluginMode.PERMISSIVE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> PluginDecision.deny("blocked"));
        try (PluginPipeline pipeline=pipeline(List.of(permissive),500)) {
            assertThat(pipeline.beforeTool("t", JSON.createObjectNode().put("x",1), Principal.bootstrap(), "", "model").path("x").asInt()).isEqualTo(1);
        }
    }

    @Test void enforceTimeoutFailsClosedButIgnoreErrorAndPermissiveContinue() throws Exception {
        for (PluginMode mode : List.of(PluginMode.ENFORCE_IGNORE_ERROR, PluginMode.PERMISSIVE)) {
            CleverPlugin slow = plugin("slow", 1, mode, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> { Thread.sleep(200); return PluginDecision.allow(c.arguments()); });
            try (PluginPipeline pipeline=pipeline(List.of(slow),20)) {
                assertThat(pipeline.beforeTool("t", JSON.createObjectNode().put("x",1), Principal.bootstrap(), "", "model").path("x").asInt()).isEqualTo(1);
            }
        }
        CleverPlugin slow = plugin("slow", 1, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> { Thread.sleep(200); return PluginDecision.allow(c.arguments()); });
        try (PluginPipeline pipeline=pipeline(List.of(slow),20)) {
            assertThatThrownBy(() -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOf(PluginExecutionException.class).extracting("kind").isEqualTo(PluginExecutionException.Kind.TIMEOUT);
        }
    }

    @Test void enforceIgnoreErrorStillEnforcesExplicitDenyButIgnoresExceptions() throws Exception {
        CleverPlugin boom = plugin("boom", 1, PluginMode.ENFORCE_IGNORE_ERROR, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> { throw new IllegalStateException("secret details"); });
        try (PluginPipeline pipeline=pipeline(List.of(boom),500)) {
            assertThat(pipeline.beforeTool("t", JSON.createObjectNode().put("x",1), Principal.bootstrap(), "", "model").path("x").asInt()).isEqualTo(1);
        }
        CleverPlugin deny = plugin("deny", 1, PluginMode.ENFORCE_IGNORE_ERROR, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> PluginDecision.deny("policy denied"));
        try (PluginPipeline pipeline=pipeline(List.of(deny),500)) {
            assertThatThrownBy(() -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOf(PluginExecutionException.class).hasMessage("policy denied");
        }
    }

    @Test void disabledGlobalOrPluginNeverExecutes() throws Exception {
        AtomicInteger calls=new AtomicInteger();
        CleverPlugin disabled=plugin("disabled",1,PluginMode.DISABLED,Set.of(PluginHook.TOOL_PRE_INVOKE),c->{calls.incrementAndGet();return PluginDecision.allow(c.arguments());});
        try (PluginPipeline p=pipeline(List.of(disabled),500)) { p.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"); }
        assertThat(calls).hasValue(0);
        PluginRegistry registry=new PluginRegistry(false,List.of(plugin("x",1,PluginMode.ENFORCE,Set.of(PluginHook.TOOL_PRE_INVOKE),c->{calls.incrementAndGet();return PluginDecision.allow(c.arguments());})));
        try (PluginPipeline p=new PluginPipeline(registry,new PluginExecutionSettings(Duration.ofMillis(500)))) { p.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"); }
        assertThat(calls).hasValue(0);
    }

    @Test void postTransformChainsOnDeepCopies() throws Exception {
        CleverPlugin post = new CleverPlugin() {
            public String name(){return "post";} public Set<PluginHook> hooks(){return Set.of(PluginHook.TOOL_POST_INVOKE);}
            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c){ ObjectNode v=(ObjectNode)c.result().deepCopy(); v.put("filtered",true); return PluginDecision.allow(v); }
        };
        ObjectNode result=JSON.createObjectNode().put("raw",1);
        try (PluginPipeline p=pipeline(List.of(post),500)) {
            assertThat(p.afterTool("t",JSON.createObjectNode(),result,Principal.bootstrap(),"s","app").path("filtered").asBoolean()).isTrue();
            assertThat(result.has("filtered")).isFalse();
        }
    }

    private static PluginPipeline pipeline(List<CleverPlugin> plugins,long timeoutMs){ return new PluginPipeline(new PluginRegistry(true,plugins),new PluginExecutionSettings(Duration.ofMillis(timeoutMs))); }
    private interface Pre { PluginDecision apply(ToolPreInvokeContext c) throws Exception; }
    private static CleverPlugin plugin(String name,int priority,PluginMode mode,Set<PluginHook> hooks,Pre fn){
        return new CleverPlugin(){ public String name(){return name;} public int priority(){return priority;} public PluginMode mode(){return mode;} public Set<PluginHook> hooks(){return hooks;}
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext c){ try{return fn.apply(c);}catch(RuntimeException e){throw e;}catch(Exception e){throw new RuntimeException(e);} } };
    }
}
''')

print("materialized deterministic plugin execution pipeline")
