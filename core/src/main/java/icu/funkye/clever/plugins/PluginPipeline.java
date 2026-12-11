package icu.funkye.clever.plugins;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.execution.BucketConcurrencyGate;
import icu.funkye.clever.mcp.McpResultSemantics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.*;

/** Deterministic, bounded build-time plugin execution pipeline shared by all MCP-backed tool protocols. */
public final class PluginPipeline implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(PluginPipeline.class);
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final PluginRegistry registry;
    private final Duration timeout;
    private final Duration stageTimeout;
    private final ExecutorService executor;
    private final BucketConcurrencyGate permits;
    private final ToolPluginBindingStore toolBindings;
    private final A2AAgentPluginBindingStore agentBindings;
    private final PlatformRuntimeMetrics metrics;

    public PluginPipeline(PluginRegistry registry, PluginExecutionSettings settings) {
        this(registry, settings, null, null);
    }

    public PluginPipeline(
            PluginRegistry registry, PluginExecutionSettings settings, ToolPluginBindingStore toolBindings) {
        this(registry, settings, toolBindings, null);
    }

    public PluginPipeline(
            PluginRegistry registry,
            PluginExecutionSettings settings,
            ToolPluginBindingStore toolBindings,
            A2AAgentPluginBindingStore agentBindings) {
        this(registry, settings, toolBindings, agentBindings, PlatformRuntimeMetrics.disabled());
    }

    public PluginPipeline(
            PluginRegistry registry,
            PluginExecutionSettings settings,
            ToolPluginBindingStore toolBindings,
            A2AAgentPluginBindingStore agentBindings,
            PlatformRuntimeMetrics metrics) {
        this.registry = Objects.requireNonNull(registry, "registry");
        PluginExecutionSettings resolved = Objects.requireNonNull(settings, "settings");
        this.timeout = resolved.timeout();
        this.stageTimeout = resolved.stageTimeout();
        this.toolBindings = toolBindings;
        this.agentBindings = agentBindings;
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        // Keep the executor alive even when runtime state starts disabled: an admin can enable
        // plugins without restarting the process. Hook resolution still returns an empty stage while disabled.
        this.executor = registry.hasInstalledPlugins() ? Executors.newVirtualThreadPerTaskExecutor() : null;
        this.permits = executor == null || resolved.maxConcurrent() == 0
                ? null
                : new BucketConcurrencyGate(resolved.maxConcurrent());
    }

    public static PluginPipeline disabled() {
        return new PluginPipeline(
                new PluginRegistry(false, List.of()), new PluginExecutionSettings(Duration.ofSeconds(1)));
    }

    public boolean hasInstalledPlugins() {
        return executor != null;
    }

    /** Hook declarations are immutable and can be inspected without a runtime-store read. */
    public boolean hasInstalledHttpHooks() {
        return registry.hasInstalledHttpHooks();
    }

    /** Resolve this pipeline's effective global state from a previously loaded snapshot, without store access. */
    public boolean globallyEnabled(PluginRuntimeStore.Snapshot snapshot) {
        return registry.globallyEnabled(snapshot);
    }

    /** Execute policy-only MCP request hooks after protocol validation and before business dispatch. */
    public void beforeMcp(String method, boolean notification, Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        beforeMcp(method, notification, principal, serverId, audience, null);
    }

    public void beforeMcp(
            String method,
            boolean notification,
            Principal principal,
            String serverId,
            String audience,
            JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws PluginExecutionException {
        if (executor == null) return;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : policy == null
                ? registry.runtimePlugins(PluginHook.MCP_PRE_REQUEST)
                : registry.runtimePlugins(PluginHook.MCP_PRE_REQUEST, policy.runtime())) {
            McpPreRequestContext context = McpPreRequestContext.of(method, notification, principal, serverId, audience);
            PluginDecision decision =
                    invoke(runtime, stageDeadline, () -> runtime.plugin().onMcpPreRequest(context));
            if (decision == null) continue;
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive plugin {} denied MCP request {}; continuing", runtime.name(), method);
                    continue;
                }
                if (decision.rateLimited()
                        && (runtime.plugin() instanceof icu.funkye.clever.ratelimit.DistributedRateLimitPlugin
                                || runtime.plugin() instanceof icu.funkye.clever.plugins.builtin.RateLimiterPlugin)) {
                    icu.funkye.clever.audit.SecurityAuditService.localDecision(
                            icu.funkye.clever.audit.SecurityAuditService.Outcome.QUOTA_EXCEEDED);
                }
                throw new PluginExecutionException(
                        PluginExecutionException.Kind.DENIED,
                        safeReason(decision.reason(), "MCP request blocked by plugin policy"));
            }
            if (decision.value() != null) {
                handleInvalid(runtime, "mcp pre-request policy hook must not transform request payloads");
            }
        }
    }

    public JsonNode beforeTool(String name, JsonNode arguments, Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        return beforeTool(name, arguments, principal, serverId, audience, null);
    }

    public JsonNode beforeTool(
            String name, JsonNode arguments, Principal principal, String serverId, String audience, String activeTeamId)
            throws PluginExecutionException {
        return beforeTool(name, arguments, principal, serverId, audience, activeTeamId, null);
    }

    public JsonNode beforeTool(
            String name,
            JsonNode arguments,
            Principal principal,
            String serverId,
            String audience,
            String activeTeamId,
            JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws PluginExecutionException {
        JsonNode current = requireObject(arguments == null ? null : arguments.deepCopy(), "tool arguments");
        if (executor == null) return current;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (ToolExecution execution : toolExecutions(PluginHook.TOOL_PRE_INVOKE, activeTeamId, name, policy)) {
            PluginRegistry.RuntimePlugin runtime = execution.runtime();
            ToolPreInvokeContext context =
                    ToolPreInvokeContext.of(name, current, principal, serverId, audience, activeTeamId);
            PluginDecision decision = invoke(
                    runtime,
                    stageDeadline,
                    () -> execution.bound()
                            ? runtime.plugin().onToolPreInvoke(context, execution.config())
                            : runtime.plugin().onToolPreInvoke(context));
            if (decision == null) continue;
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive plugin {} denied tool invocation; continuing", runtime.name());
                    continue;
                }
                if (decision.rateLimited()
                        && (runtime.plugin() instanceof icu.funkye.clever.ratelimit.DistributedRateLimitPlugin
                                || runtime.plugin() instanceof icu.funkye.clever.plugins.builtin.RateLimiterPlugin)) {
                    icu.funkye.clever.audit.SecurityAuditService.localDecision(
                            icu.funkye.clever.audit.SecurityAuditService.Outcome.QUOTA_EXCEEDED);
                }
                throw new PluginExecutionException(
                        PluginExecutionException.Kind.DENIED,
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

    public JsonNode afterTool(
            String name, JsonNode arguments, JsonNode result, Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        return afterTool(name, arguments, result, principal, serverId, audience, null);
    }

    public JsonNode afterTool(
            String name,
            JsonNode arguments,
            JsonNode result,
            Principal principal,
            String serverId,
            String audience,
            String activeTeamId)
            throws PluginExecutionException {
        return afterTool(name, arguments, result, principal, serverId, audience, activeTeamId, null);
    }

    public JsonNode afterTool(
            String name,
            JsonNode arguments,
            JsonNode result,
            Principal principal,
            String serverId,
            String audience,
            String activeTeamId,
            JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws PluginExecutionException {
        JsonNode current = result == null ? null : result.deepCopy();
        if (McpResultSemantics.isInputRequired(current)) return current;
        TaskEnvelope taskEnvelope = TaskEnvelope.capture(current);
        if (executor == null) return current;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (ToolExecution execution : toolExecutions(PluginHook.TOOL_POST_INVOKE, activeTeamId, name, policy)) {
            PluginRegistry.RuntimePlugin runtime = execution.runtime();
            ToolPostInvokeContext context =
                    ToolPostInvokeContext.of(name, arguments, current, principal, serverId, audience, activeTeamId);
            PluginDecision decision = invoke(
                    runtime,
                    stageDeadline,
                    () -> execution.bound()
                            ? runtime.plugin().onToolPostInvoke(context, execution.config())
                            : runtime.plugin().onToolPostInvoke(context));
            if (decision == null) continue;
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive plugin {} denied tool result; continuing", runtime.name());
                    continue;
                }
                throw new PluginExecutionException(
                        PluginExecutionException.Kind.DENIED,
                        safeReason(decision.reason(), "Tool result blocked by plugin policy"));
            }
            if (decision.value() == null) {
                handleInvalid(runtime, "tool post-invoke plugin returned null result");
                continue;
            }
            JsonNode candidate = decision.value().deepCopy();
            if (!taskEnvelope.accepts(candidate)) {
                handleInvalid(runtime, "tool post-invoke plugin changed the Clever task operational envelope");
                continue;
            }
            current = candidate;
        }
        return current;
    }

    /** Resolve post-invoke retry actions through the same effective global/binding policy snapshot. */
    public ToolRetryDirective retryAfterTool(
            String name,
            JsonNode arguments,
            JsonNode result,
            Principal principal,
            String serverId,
            String audience,
            String activeTeamId,
            int attempt)
            throws PluginExecutionException {
        return retryAfterTool(name, arguments, result, principal, serverId, audience, activeTeamId, attempt, null);
    }

    public ToolRetryDirective retryAfterTool(
            String name,
            JsonNode arguments,
            JsonNode result,
            Principal principal,
            String serverId,
            String audience,
            String activeTeamId,
            int attempt,
            JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws PluginExecutionException {
        if (McpResultSemantics.isInputRequired(result)) return ToolRetryDirective.none();
        if (executor == null) return ToolRetryDirective.none();
        long stageDeadline = deadlineAfter(stageTimeout);
        for (ToolExecution execution : toolExecutions(PluginHook.TOOL_POST_INVOKE, activeTeamId, name, policy)) {
            PluginRegistry.RuntimePlugin runtime = execution.runtime();
            ToolPostInvokeContext context =
                    ToolPostInvokeContext.of(name, arguments, result, principal, serverId, audience, activeTeamId);
            ToolRetryDirective directive = invokeRetry(runtime, stageDeadline, () -> runtime.plugin()
                    .onToolRetry(context, attempt, execution.bound() ? execution.config() : JSON.createObjectNode()));
            if (directive != null && directive.retry()) return directive;
        }
        return ToolRetryDirective.none();
    }

    /** Preview hooks are distinct from executable Tool hooks and only accept explicit trusted Java implementations. */
    public ToolPreviewResult previewTool(
            String name, JsonNode arguments, Principal principal, String serverId, String audience, String activeTeamId)
            throws PluginExecutionException {
        return previewTool(name, arguments, principal, serverId, audience, activeTeamId, Map.of());
    }

    /** Only explicitly allowlisted, non-credential request metadata can reach trusted preview hooks. */
    public ToolPreviewResult previewTool(
            String name,
            JsonNode arguments,
            Principal principal,
            String serverId,
            String audience,
            String activeTeamId,
            Map<String, String> previewHeaders)
            throws PluginExecutionException {
        Map<String, String> safeHeaders = ToolPreviewSafeHeaders.sanitize(previewHeaders);
        // Preview is the only Tool path with this response budget. Apply it
        // before deepCopy and before any trusted preview policy receives data.
        ToolPreviewOutputBudget.check(arguments);
        JsonNode current = requireObject(arguments == null ? null : arguments.deepCopy(), "preview arguments");
        if (executor == null) return new ToolPreviewResult(current, List.of(), List.of());
        // Describe active live pre-invoke policies, including effective
        // team/tool binding overrides, without ever invoking their callbacks.
        // This must use the same selection logic as actual tools/call.
        List<String> skippedLiveHooks = toolExecutions(PluginHook.TOOL_PRE_INVOKE, activeTeamId, name).stream()
                .map(execution -> execution.runtime().name())
                .toList();
        long stageDeadline = deadlineAfter(stageTimeout);
        List<String> executed = new ArrayList<>();
        for (ToolExecution execution : toolExecutions(PluginHook.TOOL_PREVIEW, activeTeamId, name)) {
            PluginRegistry.RuntimePlugin runtime = execution.runtime();
            // A declared hook or "security" tag cannot make an external adapter preview-safe.
            if (!(runtime.plugin() instanceof ToolPreviewSafePlugin safe)) continue;
            ToolPreInvokeContext context =
                    ToolPreInvokeContext.of(name, current, principal, serverId, audience, activeTeamId);
            PluginDecision decision = invoke(
                    runtime,
                    stageDeadline,
                    () -> safe.onToolPreview(context, execution.bound() ? execution.config() : null, safeHeaders));
            if (decision == null) continue;
            executed.add(runtime.name());
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive preview plugin {} denied preview; continuing", runtime.name());
                    continue;
                }
                throw new PluginExecutionException(
                        PluginExecutionException.Kind.DENIED, "Tool preview blocked by plugin policy");
            }
            if (decision.value() == null || !decision.value().isObject()) {
                handleInvalid(runtime, "preview plugin returned non-object arguments");
                continue;
            }
            // A trusted preview plugin may enlarge the JSON dramatically.
            // Reject depth/width/byte growth before our next deep copy.
            ToolPreviewOutputBudget.check(decision.value());
            current = decision.value().deepCopy();
        }
        return new ToolPreviewResult(current, executed, skippedLiveHooks);
    }

    /**
     * Defensively copied preview-only result. Skipped hooks represent the
     * effective live pre-invoke policy and are descriptive only; they do not
     * execute during preview and therefore cannot authorize or reject it.
     */
    public record ToolPreviewResult(JsonNode arguments, List<String> preHooksRun, List<String> skippedLiveHooks) {
        public ToolPreviewResult {
            ToolPreviewOutputBudget.check(arguments);
            arguments = requireObject(arguments, "preview arguments").deepCopy();
            preHooksRun = List.copyOf(preHooksRun);
            skippedLiveHooks = List.copyOf(skippedLiveHooks);
        }

        public ToolPreviewResult(JsonNode arguments, List<String> preHooksRun) {
            this(arguments, preHooksRun, List.of());
        }
    }

    private List<ToolExecution> toolExecutions(PluginHook hook, String activeTeamId, String toolName)
            throws PluginExecutionException {
        return toolExecutions(hook, activeTeamId, toolName, null);
    }

    private List<ToolExecution> toolExecutions(
            PluginHook hook, String activeTeamId, String toolName, JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws PluginExecutionException {
        if (toolBindings == null || activeTeamId == null || activeTeamId.isBlank()) {
            return (policy == null ? registry.runtimePlugins(hook) : registry.runtimePlugins(hook, policy.runtime()))
                    .stream()
                            .map(runtime -> new ToolExecution(runtime, null, false))
                            .toList();
        }
        if (!(policy == null ? registry.globallyEnabled() : registry.globallyEnabled(policy.runtime())))
            return List.of();
        List<PluginRegistry.RuntimePlugin> globals =
                policy == null ? registry.runtimePlugins(hook) : registry.runtimePlugins(hook, policy.runtime());

        List<ToolPluginBindingStore.Binding> bindings;
        try {
            if (policy == null) bindings = toolBindings.resolve(Set.of(activeTeamId), toolName);
            else {
                policy.requireProductionSafeResolution(true, false);
                bindings = policy.resolveTools(Set.of(activeTeamId), toolName);
            }
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:394", failure);
            LOG.warn(
                    "Tool plugin binding resolution failed; causeType={}",
                    failure.getClass().getName());
            throw new PluginExecutionException(
                    PluginExecutionException.Kind.FAILURE, "Tool plugin binding policy unavailable");
        }

        Map<String, SelectedBinding> selected = new LinkedHashMap<>();
        for (ToolPluginBindingStore.Binding binding : bindings) {
            PluginRegistry.RuntimePlugin installed =
                    registry.installedRuntime(binding.pluginId()).orElse(null);
            if (installed == null) {
                if (binding.mode() == PluginMode.ENFORCE) {
                    throw new PluginExecutionException(
                            PluginExecutionException.Kind.FAILURE, "Bound tool plugin is unavailable");
                }
                LOG.warn("Bound tool plugin {} is unavailable; skipping non-enforcing binding", binding.pluginId());
                continue;
            }
            String key = installed.name().toLowerCase(Locale.ROOT);
            boolean exact = toolName.equals(binding.toolName());
            SelectedBinding previous = selected.get(key);
            if (previous == null || (exact && !previous.exact())) {
                selected.put(key, new SelectedBinding(installed, binding, exact));
            }
        }

        Set<String> overridden = Set.copyOf(selected.keySet());
        List<ToolExecution> result = new ArrayList<>();
        for (PluginRegistry.RuntimePlugin runtime : globals) {
            if (!overridden.contains(runtime.name().toLowerCase(Locale.ROOT))) {
                result.add(new ToolExecution(runtime, null, false));
            }
        }
        for (SelectedBinding selectedBinding : selected.values()) {
            ToolPluginBindingStore.Binding binding = selectedBinding.binding();
            if (binding.mode() == PluginMode.DISABLED) continue;
            PluginRegistry.RuntimePlugin installed = selectedBinding.installed();
            if (!installed.hooks().contains(hook)) continue;
            JsonNode config;
            try {
                config = JSON.readTree(binding.configJson());
                if (config == null || !config.isObject())
                    throw new IllegalArgumentException("binding config must be object");
            } catch (Exception invalid) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:441", invalid);
                LOG.warn("Bound tool plugin {} has invalid persisted config", installed.name());
                if (binding.mode() == PluginMode.ENFORCE) {
                    throw new PluginExecutionException(
                            PluginExecutionException.Kind.FAILURE, "Bound tool plugin configuration is invalid");
                }
                continue;
            }
            PluginRegistry.RuntimePlugin runtime = registry.boundRuntime(installed, binding.mode(), binding.priority());
            result.add(new ToolExecution(runtime, config.deepCopy(), true));
        }
        result.sort(java.util.Comparator.<ToolExecution>comparingInt(
                        execution -> execution.runtime().priority())
                .thenComparing(execution -> execution.runtime().name()));
        return List.copyOf(result);
    }

    private record SelectedBinding(
            PluginRegistry.RuntimePlugin installed, ToolPluginBindingStore.Binding binding, boolean exact) {}

    private record ToolExecution(PluginRegistry.RuntimePlugin runtime, JsonNode config, boolean bound) {}

    public JsonNode beforePrompt(String name, JsonNode arguments, Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        return beforePrompt(name, arguments, principal, serverId, audience, null);
    }

    public JsonNode beforePrompt(
            String name,
            JsonNode arguments,
            Principal principal,
            String serverId,
            String audience,
            JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws PluginExecutionException {
        JsonNode current = requireObject(arguments == null ? null : arguments.deepCopy(), "prompt arguments");
        if (executor == null) return current;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : policy == null
                ? registry.runtimePlugins(PluginHook.PROMPT_PRE_FETCH)
                : registry.runtimePlugins(PluginHook.PROMPT_PRE_FETCH, policy.runtime())) {
            PromptPreFetchContext context = PromptPreFetchContext.of(name, current, principal, serverId, audience);
            PluginDecision decision =
                    invoke(runtime, stageDeadline, () -> runtime.plugin().onPromptPreFetch(context));
            if (decision == null) continue;
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive plugin {} denied prompt fetch; continuing", runtime.name());
                    continue;
                }
                throw new PluginExecutionException(
                        PluginExecutionException.Kind.DENIED,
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

    public JsonNode afterPrompt(
            String name, JsonNode arguments, JsonNode result, Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        return afterPrompt(name, arguments, result, principal, serverId, audience, null);
    }

    public JsonNode afterPrompt(
            String name,
            JsonNode arguments,
            JsonNode result,
            Principal principal,
            String serverId,
            String audience,
            JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws PluginExecutionException {
        JsonNode current = requireObject(result == null ? null : result.deepCopy(), "prompt result");
        if (McpResultSemantics.isInputRequired(current)) return current;
        if (executor == null) return current;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : policy == null
                ? registry.runtimePlugins(PluginHook.PROMPT_POST_FETCH)
                : registry.runtimePlugins(PluginHook.PROMPT_POST_FETCH, policy.runtime())) {
            PromptPostFetchContext context =
                    PromptPostFetchContext.of(name, arguments, current, principal, serverId, audience);
            PluginDecision decision =
                    invoke(runtime, stageDeadline, () -> runtime.plugin().onPromptPostFetch(context));
            if (decision == null) continue;
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive plugin {} denied prompt result; continuing", runtime.name());
                    continue;
                }
                throw new PluginExecutionException(
                        PluginExecutionException.Kind.DENIED,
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

    public ResourceFetchInput beforeResource(
            String uri, JsonNode metadata, Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        return beforeResource(uri, metadata, principal, serverId, audience, null);
    }

    public ResourceFetchInput beforeResource(
            String uri,
            JsonNode metadata,
            Principal principal,
            String serverId,
            String audience,
            JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws PluginExecutionException {
        String currentUri = requiredText(uri, "resource uri");
        JsonNode currentMetadata = requireObject(metadata == null ? null : metadata.deepCopy(), "resource metadata");
        if (executor == null) return new ResourceFetchInput(currentUri, currentMetadata);
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : policy == null
                ? registry.runtimePlugins(PluginHook.RESOURCE_PRE_FETCH)
                : registry.runtimePlugins(PluginHook.RESOURCE_PRE_FETCH, policy.runtime())) {
            ResourcePreFetchContext context =
                    ResourcePreFetchContext.of(currentUri, currentMetadata, principal, serverId, audience);
            PluginDecision decision =
                    invoke(runtime, stageDeadline, () -> runtime.plugin().onResourcePreFetch(context));
            if (decision == null) continue;
            if (!decision.allowed()) {
                if (runtime.mode() == PluginMode.PERMISSIVE) {
                    LOG.warn("Permissive plugin {} denied resource fetch; continuing", runtime.name());
                    continue;
                }
                throw new PluginExecutionException(
                        PluginExecutionException.Kind.DENIED,
                        safeReason(decision.reason(), "Resource fetch blocked by plugin policy"));
            }
            if (decision.value() == null || !decision.value().isObject()) {
                handleInvalid(runtime, "resource pre-fetch plugin returned non-object payload");
                continue;
            }
            JsonNode nextUri = decision.value().get("uri");
            JsonNode nextMetadata = decision.value().get("metadata");
            if (nextUri == null
                    || !nextUri.isTextual()
                    || nextUri.asText().isBlank()
                    || nextMetadata == null
                    || !nextMetadata.isObject()) {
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
        return afterResource(uri, result, principal, serverId, audience, null);
    }

    public JsonNode afterResource(
            String uri,
            JsonNode result,
            Principal principal,
            String serverId,
            String audience,
            JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws PluginExecutionException {
        JsonNode copied = requireObject(result == null ? null : result.deepCopy(), "resource result");
        if (McpResultSemantics.isInputRequired(copied)) return copied;
        ObjectNode current = (ObjectNode) copied;
        JsonNode rawContents = current.get("contents");
        if (rawContents == null || !rawContents.isArray()) {
            throw new IllegalArgumentException("resource result.contents must be a JSON array");
        }
        validateResourceContents((ArrayNode) rawContents);
        if (executor == null) return current;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : policy == null
                ? registry.runtimePlugins(PluginHook.RESOURCE_POST_FETCH)
                : registry.runtimePlugins(PluginHook.RESOURCE_POST_FETCH, policy.runtime())) {
            ArrayNode nextContents = JsonNodeFactory.instance.arrayNode();
            for (JsonNode content : current.withArray("contents")) {
                if (content == null || !content.isObject()) {
                    handleInvalid(runtime, "resource post-fetch received non-object ResourceContent");
                    nextContents.add(content == null ? JsonNodeFactory.instance.nullNode() : content.deepCopy());
                    continue;
                }
                ResourcePostFetchContext context =
                        ResourcePostFetchContext.of(uri, content, principal, serverId, audience);
                PluginDecision decision =
                        invoke(runtime, stageDeadline, () -> runtime.plugin().onResourcePostFetch(context));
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
                    throw new PluginExecutionException(
                            PluginExecutionException.Kind.DENIED,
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
        validateResourceContents(current.withArray("contents"));
        return current;
    }

    private static void validateResourceContents(ArrayNode contents) {
        try {
            McpResultSemantics.validateResourceContents(contents);
        } catch (icu.funkye.clever.mcp.McpServiceException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:673", e);
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    private static final Set<String> HTTP_REQUEST_PROTECTED = Set.of(
            "host",
            "content-length",
            "transfer-encoding",
            "authorization",
            "proxy-authorization",
            "cookie",
            "x-api-key",
            "x-goog-api-key",
            "sec-websocket-protocol");
    private static final Set<String> HTTP_RESPONSE_PROTECTED = Set.of(
            "content-length",
            "transfer-encoding",
            "connection",
            "set-cookie",
            "www-authenticate",
            "proxy-authenticate");

    /** ContextForge-compatible global pre-request hook: bounded but always fail-open. */
    public GatewayRequest beforeHttp(GatewayRequest request) {
        return beforeHttp(request, null, false);
    }

    /** Read runtime overrides from a supplied snapshot. A null snapshot uses installed defaults. */
    public GatewayRequest beforeHttp(GatewayRequest request, PluginRuntimeStore.Snapshot runtimeSnapshot) {
        return beforeHttp(request, runtimeSnapshot, true);
    }

    private GatewayRequest beforeHttp(
            GatewayRequest request, PluginRuntimeStore.Snapshot runtimeSnapshot, boolean snapshotBacked) {
        Objects.requireNonNull(request, "request");
        if (executor == null) return request;
        long stageDeadline = deadlineAfter(stageTimeout);
        try {
            var selected = snapshotBacked
                    ? registry.runtimePlugins(PluginHook.HTTP_PRE_REQUEST, runtimeSnapshot)
                    : registry.runtimePlugins(PluginHook.HTTP_PRE_REQUEST);
            if (selected.isEmpty()) return request;
            Map<String, List<String>> original = request.headers();
            ObjectNode current = headerNode(original, false);
            for (PluginRegistry.RuntimePlugin runtime : selected) {
                ClientAddress client = clientAddress(request);
                HttpPreRequestContext context = new HttpPreRequestContext(
                        request.path(), request.method(), current, client.host(), client.port());
                PluginDecision decision =
                        invoke(runtime, stageDeadline, () -> runtime.plugin().onHttpPreRequest(context));
                if (decision == null || !decision.allowed()) continue;
                if (decision.value() == null || !decision.value().isObject()) {
                    throw new IllegalArgumentException("http pre-request plugin returned non-object headers");
                }
                Map<String, List<String>> candidate = requestHeaders(decision.value());
                current = headerNode(protectRequestHeaders(original, candidate), false);
            }
            return request.withHeaders(protectRequestHeaders(original, requestHeaders(current)));
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:718", failure);
            LOG.warn("HTTP pre-request plugin stage failed; preserving original request headers");
            return request;
        }
    }

    /** ContextForge-compatible global post-request hook: response status/body are immutable and failures are fail-open. */
    public GatewayResponse afterHttp(GatewayRequest request, GatewayResponse response) {
        return afterHttp(request, response, null, false);
    }

    /** Read runtime overrides from a supplied snapshot. A null snapshot uses installed defaults. */
    public GatewayResponse afterHttp(
            GatewayRequest request, GatewayResponse response, PluginRuntimeStore.Snapshot runtimeSnapshot) {
        return afterHttp(request, response, runtimeSnapshot, true);
    }

    private GatewayResponse afterHttp(
            GatewayRequest request,
            GatewayResponse response,
            PluginRuntimeStore.Snapshot runtimeSnapshot,
            boolean snapshotBacked) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(response, "response");
        if (executor == null) return response;
        long stageDeadline = deadlineAfter(stageTimeout);
        try {
            var selected = snapshotBacked
                    ? registry.runtimePlugins(PluginHook.HTTP_POST_REQUEST, runtimeSnapshot)
                    : registry.runtimePlugins(PluginHook.HTTP_POST_REQUEST);
            if (selected.isEmpty()) return response;
            Map<String, String> original = response.headers();
            ObjectNode current = responseHeaderNode(original, false);
            for (PluginRegistry.RuntimePlugin runtime : selected) {
                ClientAddress client = clientAddress(request);
                HttpPostRequestContext context = new HttpPostRequestContext(
                        request.path(),
                        request.method(),
                        headerNode(request.headers(), false),
                        client.host(),
                        client.port(),
                        current,
                        response.status());
                PluginDecision decision =
                        invoke(runtime, stageDeadline, () -> runtime.plugin().onHttpPostRequest(context));
                if (decision == null || !decision.allowed()) continue;
                if (decision.value() == null || !decision.value().isObject()) {
                    throw new IllegalArgumentException("http post-request plugin returned non-object response headers");
                }
                Map<String, String> candidate = responseHeaders(decision.value());
                current = responseHeaderNode(protectResponseHeaders(original, candidate), false);
            }
            return response.withHeaders(protectResponseHeaders(original, responseHeaders(current)));
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:755", failure);
            LOG.warn("HTTP post-request plugin stage failed; preserving original response headers");
            return response;
        }
    }

    static ObjectNode safeExternalRequestHeaders(ObjectNode headers) {
        ObjectNode safe = JsonNodeFactory.instance.objectNode();
        headers.properties().iterator().forEachRemaining(entry -> {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            if (!protectedRequestHeader(name)) safe.set(name, entry.getValue().deepCopy());
        });
        return safe;
    }

    static ObjectNode safeExternalResponseHeaders(ObjectNode headers) {
        ObjectNode safe = JsonNodeFactory.instance.objectNode();
        headers.properties().iterator().forEachRemaining(entry -> {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            if (!protectedResponseHeader(name)) safe.set(name, entry.getValue().deepCopy());
        });
        return safe;
    }

    private static Map<String, List<String>> protectRequestHeaders(
            Map<String, List<String>> original, Map<String, List<String>> candidate) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        candidate.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!protectedRequestHeader(lower)) out.put(lower, List.copyOf(values));
        });
        original.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (protectedRequestHeader(lower)) out.put(lower, List.copyOf(values));
        });
        return Map.copyOf(out);
    }

    private static Map<String, String> protectResponseHeaders(
            Map<String, String> original, Map<String, String> candidate) {
        Map<String, String> out = new LinkedHashMap<>();
        candidate.forEach((name, value) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!protectedResponseHeader(lower)) out.put(lower, value);
        });
        original.forEach((name, value) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (protectedResponseHeader(lower)) out.put(lower, value);
        });
        return Map.copyOf(out);
    }

    private static boolean protectedRequestHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return HTTP_REQUEST_PROTECTED.contains(lower) || lower.startsWith("x-vault-");
    }

    private static boolean protectedResponseHeader(String name) {
        return HTTP_RESPONSE_PROTECTED.contains(name.toLowerCase(Locale.ROOT));
    }

    private static ObjectNode headerNode(Map<String, List<String>> headers, boolean safeExternal) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        headers.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (safeExternal && protectedRequestHeader(lower)) return;
            if (values.size() <= 1) out.put(lower, values.isEmpty() ? "" : values.getFirst());
            else {
                ArrayNode array = out.putArray(lower);
                values.forEach(array::add);
            }
        });
        return out;
    }

    private static ObjectNode responseHeaderNode(Map<String, String> headers, boolean safeExternal) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        headers.forEach((name, value) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!safeExternal || !protectedResponseHeader(lower)) out.put(lower, value);
        });
        return out;
    }

    private static Map<String, List<String>> requestHeaders(JsonNode node) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException("HTTP headers must be an object");
        Map<String, List<String>> out = new LinkedHashMap<>();
        node.properties().iterator().forEachRemaining(entry -> {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            JsonNode value = entry.getValue();
            if (value.isTextual()) out.put(name, List.of(value.asText()));
            else if (value.isArray()) {
                List<String> values = new ArrayList<>();
                value.forEach(item -> {
                    if (!item.isTextual()) throw new IllegalArgumentException("HTTP header array values must be text");
                    else values.add(item.asText());
                });
                out.put(name, List.copyOf(values));
            } else throw new IllegalArgumentException("HTTP header values must be text or text arrays");
        });
        return Map.copyOf(out);
    }

    private static Map<String, String> responseHeaders(JsonNode node) {
        if (node == null || !node.isObject())
            throw new IllegalArgumentException("HTTP response headers must be an object");
        Map<String, String> out = new LinkedHashMap<>();
        node.properties().iterator().forEachRemaining(entry -> {
            if (!entry.getValue().isTextual())
                throw new IllegalArgumentException("HTTP response header values must be text");
            out.put(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue().asText());
        });
        return Map.copyOf(out);
    }

    private static ClientAddress clientAddress(GatewayRequest request) {
        if (request.remoteAddress() instanceof InetSocketAddress inet) {
            String host = inet.getAddress() == null
                    ? inet.getHostString()
                    : inet.getAddress().getHostAddress();
            return new ClientAddress(host, inet.getPort());
        }
        return new ClientAddress(
                request.remoteAddress() == null ? "" : request.remoteAddress().toString(), -1);
    }

    private record ClientAddress(String host, int port) {}

    private static String requiredText(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
        return value.trim();
    }

    public AgentInvocationInput beforeAgent(
            String agentId,
            JsonNode parameters,
            JsonNode headers,
            Principal principal,
            String serverId,
            String audience)
            throws PluginExecutionException {
        return beforeAgent(agentId, null, null, parameters, headers, principal, serverId, audience);
    }

    public AgentInvocationInput beforeAgent(
            String agentId,
            String agentName,
            String activeTeamId,
            JsonNode parameters,
            JsonNode headers,
            Principal principal,
            String serverId,
            String audience)
            throws PluginExecutionException {
        return beforeAgent(agentId, agentName, activeTeamId, parameters, headers, principal, serverId, audience, null);
    }

    public AgentInvocationInput beforeAgent(
            String agentId,
            String agentName,
            String activeTeamId,
            JsonNode parameters,
            JsonNode headers,
            Principal principal,
            String serverId,
            String audience,
            JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws PluginExecutionException {
        JsonNode currentParameters = requireAgentParameters(parameters == null ? null : parameters.deepCopy());
        JsonNode currentHeaders = requireObject(headers == null ? null : headers.deepCopy(), "agent headers");
        if (executor == null) return new AgentInvocationInput(currentParameters, currentHeaders);
        long stageDeadline = deadlineAfter(stageTimeout);
        for (AgentExecution execution : agentExecutions(PluginHook.AGENT_PRE_INVOKE, activeTeamId, agentName, policy)) {
            PluginRegistry.RuntimePlugin runtime = execution.runtime();
            try {
                AgentPreInvokeContext context = AgentPreInvokeContext.of(
                        agentId, currentParameters, currentHeaders, principal, serverId, audience);
                PluginDecision decision = invoke(
                        runtime,
                        stageDeadline,
                        () -> execution.bound()
                                ? runtime.plugin().onAgentPreInvoke(context, execution.config())
                                : runtime.plugin().onAgentPreInvoke(context));
                if (decision == null) continue;
                if (!decision.allowed()) {
                    if (runtime.mode() == PluginMode.PERMISSIVE) {
                        LOG.warn("Permissive plugin {} denied agent invocation; continuing", runtime.name());
                        continue;
                    }
                    throw new PluginExecutionException(
                            PluginExecutionException.Kind.DENIED,
                            safeReason(decision.reason(), "Agent invocation blocked by plugin policy"));
                }
                if (decision.value() == null || !decision.value().isObject()) {
                    handleInvalid(runtime, "agent pre-invoke plugin returned non-object payload");
                    continue;
                }
                JsonNode nextParameters = decision.value().get("parameters");
                JsonNode nextHeaders = decision.value().get("headers");
                if (nextParameters == null
                        || (!nextParameters.isObject() && !nextParameters.isArray())
                        || nextHeaders == null
                        || !nextHeaders.isObject()) {
                    handleInvalid(runtime, "agent pre-invoke plugin returned invalid parameters/headers");
                    continue;
                }
                currentParameters = nextParameters.deepCopy();
                currentHeaders = nextHeaders.deepCopy();
            } catch (PluginExecutionException failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:965", failure);
                if (!handleAgentBindingFailure(execution, failure, principal)) throw failure;
            }
        }
        return new AgentInvocationInput(currentParameters, currentHeaders);
    }

    /** A2A post hooks remain observational and can never overturn a completed agent response. */
    public void observeAgentPost(
            String agentId, JsonNode response, boolean success, Principal principal, String serverId, String audience) {
        observeAgentPost(agentId, null, null, response, success, principal, serverId, audience);
    }

    public void observeAgentPost(
            String agentId,
            String agentName,
            String activeTeamId,
            JsonNode response,
            boolean success,
            Principal principal,
            String serverId,
            String audience) {
        observeAgentPost(agentId, agentName, activeTeamId, response, success, principal, serverId, audience, null);
    }

    public void observeAgentPost(
            String agentId,
            String agentName,
            String activeTeamId,
            JsonNode response,
            boolean success,
            Principal principal,
            String serverId,
            String audience,
            JdbcPluginPolicySnapshotLoader.Snapshot policy) {
        if (executor == null) return;
        long stageDeadline = deadlineAfter(stageTimeout);
        List<AgentExecution> executions;
        try {
            executions = agentExecutions(PluginHook.AGENT_POST_INVOKE, activeTeamId, agentName, policy);
        } catch (PluginExecutionException failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1007", failure);
            LOG.warn("A2A post-invoke binding resolution failed; preserving agent result");
            return;
        }
        for (AgentExecution execution : executions) {
            PluginRegistry.RuntimePlugin runtime = execution.runtime();
            AgentPostInvokeContext context =
                    AgentPostInvokeContext.of(agentId, response, success, principal, serverId, audience);
            try {
                invoke(
                        runtime,
                        stageDeadline,
                        () -> execution.bound()
                                ? runtime.plugin().onAgentPostInvoke(context, execution.config())
                                : runtime.plugin().onAgentPostInvoke(context));
            } catch (PluginExecutionException failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1024", failure);
                if (execution.bound()
                        && "disable".equals(execution.onError())
                        && failure.kind() != PluginExecutionException.Kind.DENIED) {
                    try {
                        disableAgentBinding(execution, principal);
                    } catch (PluginExecutionException ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1032", ignored);
                        LOG.warn("Unable to disable failed A2A post binding; preserving agent result");
                    }
                }
                LOG.warn("Agent post-invoke plugin {} failed; preserving A2A result", runtime.name());
            }
        }
    }

    private List<AgentExecution> agentExecutions(PluginHook hook, String activeTeamId, String agentName)
            throws PluginExecutionException {
        return agentExecutions(hook, activeTeamId, agentName, null);
    }

    private List<AgentExecution> agentExecutions(
            PluginHook hook, String activeTeamId, String agentName, JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws PluginExecutionException {
        if (agentBindings == null
                || activeTeamId == null
                || activeTeamId.isBlank()
                || agentName == null
                || agentName.isBlank()) {
            return (policy == null ? registry.runtimePlugins(hook) : registry.runtimePlugins(hook, policy.runtime()))
                    .stream()
                            .map(runtime -> new AgentExecution(runtime, null, false, null, "fail"))
                            .toList();
        }
        if (!(policy == null ? registry.globallyEnabled() : registry.globallyEnabled(policy.runtime())))
            return List.of();
        List<PluginRegistry.RuntimePlugin> globals =
                policy == null ? registry.runtimePlugins(hook) : registry.runtimePlugins(hook, policy.runtime());
        List<A2AAgentPluginBindingStore.Binding> bindings;
        try {
            if (policy == null) bindings = agentBindings.resolve(activeTeamId, agentName);
            else {
                policy.requireProductionSafeResolution(false, true);
                bindings = policy.resolveAgents(activeTeamId, agentName);
            }
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1072", failure);
            LOG.warn(
                    "A2A plugin binding resolution failed; causeType={}",
                    failure.getClass().getName());
            throw new PluginExecutionException(
                    PluginExecutionException.Kind.FAILURE, "A2A plugin binding policy unavailable");
        }
        Map<String, A2AAgentPluginBindingStore.Binding> selected = new LinkedHashMap<>();
        for (A2AAgentPluginBindingStore.Binding binding : bindings) {
            PluginRegistry.RuntimePlugin installed =
                    registry.installedRuntime(binding.pluginId()).orElse(null);
            if (installed == null) {
                if (binding.mode() == PluginMode.ENFORCE)
                    throw new PluginExecutionException(
                            PluginExecutionException.Kind.FAILURE, "Bound A2A plugin is unavailable");
                LOG.warn("Bound A2A plugin {} is unavailable; skipping", binding.pluginId());
                continue;
            }
            selected.put(installed.name().toLowerCase(Locale.ROOT), binding);
        }
        List<AgentExecution> result = new ArrayList<>();
        for (PluginRegistry.RuntimePlugin runtime : globals) {
            if (!selected.containsKey(runtime.name().toLowerCase(Locale.ROOT))) {
                result.add(new AgentExecution(runtime, null, false, null, "fail"));
            }
        }
        for (A2AAgentPluginBindingStore.Binding binding : selected.values()) {
            PluginRegistry.RuntimePlugin installed =
                    registry.installedRuntime(binding.pluginId()).orElse(null);
            if (installed == null
                    || binding.mode() == PluginMode.DISABLED
                    || !installed.hooks().contains(hook)) continue;
            JsonNode config;
            try {
                config = JSON.readTree(binding.configJson());
                if (config == null || !config.isObject())
                    throw new IllegalArgumentException("binding config must be object");
            } catch (Exception invalid) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1111", invalid);
                if (binding.mode() == PluginMode.ENFORCE)
                    throw new PluginExecutionException(
                            PluginExecutionException.Kind.FAILURE, "Bound A2A plugin configuration is invalid");
                continue;
            }
            result.add(new AgentExecution(
                    registry.boundRuntime(installed, binding.mode(), binding.priority()),
                    config.deepCopy(),
                    true,
                    binding.id(),
                    binding.onError()));
        }
        result.sort(java.util.Comparator.<AgentExecution>comparingInt(
                        value -> value.runtime().priority())
                .thenComparing(value -> value.runtime().name()));
        return List.copyOf(result);
    }

    private boolean handleAgentBindingFailure(
            AgentExecution execution, PluginExecutionException failure, Principal principal)
            throws PluginExecutionException {
        if (!execution.bound()
                || failure.kind() == PluginExecutionException.Kind.DENIED
                || "fail".equals(execution.onError())) return false;
        if ("disable".equals(execution.onError())) disableAgentBinding(execution, principal);
        LOG.warn(
                "A2A plugin binding {} failed with {}; on_error={} continues",
                execution.bindingId(),
                failure.kind().name().toLowerCase(Locale.ROOT),
                execution.onError());
        return true;
    }

    private void disableAgentBinding(AgentExecution execution, Principal principal) throws PluginExecutionException {
        try {
            String actor = principal == null
                            || principal.subject() == null
                            || principal.subject().isBlank()
                    ? "system"
                    : principal.subject();
            if (agentBindings.disableById(execution.bindingId(), actor).isEmpty()) {
                throw new IllegalStateException("binding disappeared");
            }
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1157", failure);
            LOG.warn(
                    "Failed to disable A2A plugin binding; causeType={}",
                    failure.getClass().getName());
            throw new PluginExecutionException(
                    PluginExecutionException.Kind.FAILURE, "A2A plugin binding policy unavailable");
        }
    }

    private record AgentExecution(
            PluginRegistry.RuntimePlugin runtime, JsonNode config, boolean bound, String bindingId, String onError) {}

    private PluginDecision invoke(
            PluginRegistry.RuntimePlugin runtime, long stageDeadline, Callable<PluginDecision> call)
            throws PluginExecutionException {
        long started = metrics.startTimer();
        try {
            PluginDecision decision = invokeInternal(runtime, stageDeadline, call);
            if (decision != null && !decision.allowed()) metrics.pluginDenied();
            return decision;
        } finally {
            metrics.observePlugin(started);
        }
    }

    private PluginDecision invokeInternal(
            PluginRegistry.RuntimePlugin runtime, long stageDeadline, Callable<PluginDecision> call)
            throws PluginExecutionException {
        long now = System.nanoTime();
        long stageRemaining = remainingNanos(stageDeadline, now);
        if (stageRemaining <= 0) {
            return handleFailure(runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin stage timed out", null);
        }
        long perPluginDeadline = saturatedAdd(now, timeout.toNanos());
        long deadline = Math.min(perPluginDeadline, stageDeadline);
        long permitBudget = remainingNanos(deadline, System.nanoTime());
        if (permitBudget <= 0) {
            return handleFailure(runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin policy timed out", null);
        }
        boolean acquired = permits == null;
        try {
            if (permits != null) acquired = permits.tryAcquire(permitBudget);
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1201", e);
            Thread.currentThread().interrupt();
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "Plugin policy interrupted");
        }
        if (!acquired) {
            return handleFailure(
                    runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin policy capacity exhausted", null);
        }
        PermitTask<PluginDecision> future = new PermitTask<>(call, permits);
        try {
            executor.execute(future);
        } catch (RejectedExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1214", e);
            future.cancel(false);
            return handleFailure(runtime, PluginExecutionException.Kind.FAILURE, "Plugin policy unavailable", e);
        }
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            future.cancel(true);
            return handleFailure(runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin policy timed out", null);
        }
        try {
            return future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1227", e);
            future.cancel(true);
            return handleFailure(runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin policy timed out", e);
        } catch (ExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1232", e);
            return handleFailure(runtime, PluginExecutionException.Kind.FAILURE, "Plugin policy failed", e.getCause());
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1236", e);
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "Plugin policy interrupted");
        }
    }

    private ToolRetryDirective invokeRetry(
            PluginRegistry.RuntimePlugin runtime, long stageDeadline, Callable<ToolRetryDirective> call)
            throws PluginExecutionException {
        long started = metrics.startTimer();
        try {
            return invokeRetryInternal(runtime, stageDeadline, call);
        } finally {
            metrics.observePlugin(started);
        }
    }

    private ToolRetryDirective invokeRetryInternal(
            PluginRegistry.RuntimePlugin runtime, long stageDeadline, Callable<ToolRetryDirective> call)
            throws PluginExecutionException {
        long now = System.nanoTime();
        long deadline = Math.min(saturatedAdd(now, timeout.toNanos()), stageDeadline);
        long permitBudget = remainingNanos(deadline, System.nanoTime());
        if (permitBudget <= 0) return retryFailure(runtime, PluginExecutionException.Kind.TIMEOUT, null);
        boolean acquired = permits == null;
        try {
            if (permits != null) acquired = permits.tryAcquire(permitBudget);
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1266", e);
            Thread.currentThread().interrupt();
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "Plugin policy interrupted");
        }
        if (!acquired) return retryFailure(runtime, PluginExecutionException.Kind.TIMEOUT, null);
        PermitTask<ToolRetryDirective> future = new PermitTask<>(call, permits);
        try {
            executor.execute(future);
        } catch (RejectedExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1276", e);
            future.cancel(false);
            return retryFailure(runtime, PluginExecutionException.Kind.FAILURE, e);
        }
        long remaining = remainingNanos(deadline, System.nanoTime());
        if (remaining <= 0) {
            future.cancel(true);
            return retryFailure(runtime, PluginExecutionException.Kind.TIMEOUT, null);
        }
        try {
            ToolRetryDirective directive = future.get(remaining, TimeUnit.NANOSECONDS);
            return directive == null ? ToolRetryDirective.none() : directive;
        } catch (TimeoutException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1290", e);
            future.cancel(true);
            return retryFailure(runtime, PluginExecutionException.Kind.TIMEOUT, e);
        } catch (ExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1295", e);
            return retryFailure(runtime, PluginExecutionException.Kind.FAILURE, e.getCause());
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1299", e);
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "Plugin policy interrupted");
        }
    }

    /** A cancelled queued task releases immediately; a running task holds its permit until it exits. */
    static final class PermitTask<T> extends FutureTask<T> {
        private final BucketConcurrencyGate gate;
        private final java.util.concurrent.atomic.AtomicInteger phase = new java.util.concurrent.atomic.AtomicInteger();

        PermitTask(Callable<T> action, BucketConcurrencyGate gate) {
            super(action);
            this.gate = gate;
        }

        @Override
        public void run() {
            if (!phase.compareAndSet(0, 1)) return;
            try {
                super.run();
            } finally {
                if (phase.getAndSet(2) != 2 && gate != null) gate.release();
            }
        }

        @Override
        protected void done() {
            if (phase.compareAndSet(0, 2) && gate != null) gate.release();
        }
    }

    private ToolRetryDirective retryFailure(
            PluginRegistry.RuntimePlugin runtime, PluginExecutionException.Kind kind, Throwable failure)
            throws PluginExecutionException {
        metrics.pluginFailure(
                kind == PluginExecutionException.Kind.TIMEOUT
                        ? PlatformRuntimeMetrics.PluginFailure.TIMEOUT
                        : PlatformRuntimeMetrics.PluginFailure.FAILURE);
        LOG.warn(
                "Plugin {} retry action {} at hook execution{}",
                runtime.name(),
                kind.name().toLowerCase(Locale.ROOT),
                failure == null ? "" : "; causeType=" + failure.getClass().getName());
        if (runtime.mode() == PluginMode.ENFORCE) {
            throw new PluginExecutionException(kind, "Plugin retry policy unavailable");
        }
        return ToolRetryDirective.none();
    }

    private PluginDecision handleFailure(
            PluginRegistry.RuntimePlugin runtime,
            PluginExecutionException.Kind kind,
            String safeMessage,
            Throwable failure)
            throws PluginExecutionException {
        metrics.pluginFailure(
                kind == PluginExecutionException.Kind.TIMEOUT
                        ? PlatformRuntimeMetrics.PluginFailure.TIMEOUT
                        : PlatformRuntimeMetrics.PluginFailure.FAILURE);
        if (failure == null) {
            LOG.warn(
                    "Plugin {} {} at hook execution",
                    runtime.name(),
                    kind.name().toLowerCase(java.util.Locale.ROOT));
        } else {
            // Never log plugin exception messages or stack traces here: plugins may handle credentials or PII.
            LOG.warn(
                    "Plugin {} {} at hook execution; causeType={}",
                    runtime.name(),
                    kind.name().toLowerCase(java.util.Locale.ROOT),
                    failure.getClass().getName());
        }
        if (runtime.mode() == PluginMode.ENFORCE) throw new PluginExecutionException(kind, safeMessage);
        return null;
    }

    private void handleInvalid(PluginRegistry.RuntimePlugin runtime, String detail) throws PluginExecutionException {
        metrics.pluginFailure(PlatformRuntimeMetrics.PluginFailure.INVALID_TRANSFORM);
        LOG.warn("Plugin {} produced invalid transform: {}", runtime.name(), detail);
        if (runtime.mode() == PluginMode.ENFORCE) {
            throw new PluginExecutionException(
                    PluginExecutionException.Kind.INVALID_TRANSFORM, "Plugin policy returned invalid data");
        }
    }

    private record TaskEnvelope(
            boolean task,
            String taskId,
            JsonNode status,
            JsonNode createdAt,
            JsonNode lastUpdatedAt,
            JsonNode ttlMs,
            JsonNode pollIntervalMs) {
        private static TaskEnvelope capture(JsonNode value) {
            if (value == null || !"task".equals(value.path("resultType").asString(""))) {
                return new TaskEnvelope(false, null, null, null, null, null, null);
            }
            JsonNode id = value.get("taskId");
            if (id == null || !id.isTextual() || id.asText().isBlank()) {
                // A malformed task should already have been rejected by the task proxy; fail safe if it reaches
                // plugins.
                return new TaskEnvelope(true, null, null, null, null, null, null);
            }
            return new TaskEnvelope(
                    true,
                    id.asText(),
                    copy(value.get("status")),
                    copy(value.get("createdAt")),
                    copy(value.get("lastUpdatedAt")),
                    copy(value.get("ttlMs")),
                    copy(value.get("pollIntervalMs")));
        }

        private boolean accepts(JsonNode candidate) {
            boolean candidateTask = candidate != null
                    && "task".equals(candidate.path("resultType").asString(""));
            if (!task) return !candidateTask;
            if (!candidateTask || taskId == null) return false;
            JsonNode id = candidate.get("taskId");
            return id != null
                    && id.isTextual()
                    && taskId.equals(id.asText())
                    && java.util.Objects.equals(status, candidate.get("status"))
                    && java.util.Objects.equals(createdAt, candidate.get("createdAt"))
                    && java.util.Objects.equals(lastUpdatedAt, candidate.get("lastUpdatedAt"))
                    && java.util.Objects.equals(ttlMs, candidate.get("ttlMs"))
                    && java.util.Objects.equals(pollIntervalMs, candidate.get("pollIntervalMs"));
        }

        private static JsonNode copy(JsonNode value) {
            return value == null ? null : value.deepCopy();
        }
    }

    private static long deadlineAfter(Duration duration) {
        return saturatedAdd(System.nanoTime(), duration.toNanos());
    }

    private static long saturatedAdd(long base, long delta) {
        if (delta > 0 && base > Long.MAX_VALUE - delta) return Long.MAX_VALUE;
        return base + delta;
    }

    private static long remainingNanos(long deadline, long now) {
        return deadline <= now ? 0L : deadline - now;
    }

    private static JsonNode requireAgentParameters(JsonNode node) {
        if (node == null || (!node.isObject() && !node.isArray())) {
            throw new IllegalArgumentException("agent parameters must be a JSON object or array");
        }
        return node;
    }

    private static JsonNode requireObject(JsonNode node, String label) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException(label + " must be a JSON object");
        return node;
    }

    private static String safeReason(String value, String fallback) {
        if (value == null || value.isBlank()) return fallback;
        StringBuilder clean = new StringBuilder(Math.min(value.length(), 512));
        boolean lastSpace = false;
        for (int i = 0; i < value.length() && clean.length() < 512; i++) {
            char c = value.charAt(i);
            boolean control = Character.isISOControl(c);
            char output = control ? ' ' : c;
            if (output == ' ') {
                if (!lastSpace && clean.length() > 0) clean.append(' ');
                lastSpace = true;
            } else {
                clean.append(output);
                lastSpace = false;
            }
        }
        String result = clean.toString().trim();
        return result.isEmpty() ? fallback : result;
    }

    @Override
    public void close() {
        if (executor == null) return;
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("Plugin executor did not terminate within 5 seconds; abandoning non-cooperative plugin tasks");
            }
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java:1490", e);
            Thread.currentThread().interrupt();
        }
    }
}
