from pathlib import Path


def patch(path, replacements):
    p = Path(path)
    text = p.read_text()
    for old, new in replacements:
        if old not in text:
            raise SystemExit(f"expected source fragment not found in {path}: {old[:160]!r}")
        if text.count(old) != 1:
            raise SystemExit(f"source fragment is not unique in {path}: {old[:160]!r}")
        text = text.replace(old, new, 1)
    p.write_text(text)


pipeline = "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java"
patch(pipeline, [
    (
        "import com.fasterxml.jackson.databind.JsonNode;\n",
        "import com.fasterxml.jackson.databind.JsonNode;\nimport com.fasterxml.jackson.databind.ObjectMapper;\n"
    ),
    (
        "    private static final Logger LOG = LoggerFactory.getLogger(PluginPipeline.class);\n"
        "    private final PluginRegistry registry;\n",
        "    private static final Logger LOG = LoggerFactory.getLogger(PluginPipeline.class);\n"
        "    private static final ObjectMapper JSON = new ObjectMapper();\n"
        "    private final PluginRegistry registry;\n"
    ),
    (
        "    private final Semaphore permits;\n\n"
        "    public PluginPipeline(PluginRegistry registry, PluginExecutionSettings settings) {\n"
        "        this.registry = Objects.requireNonNull(registry, \"registry\");\n"
        "        PluginExecutionSettings resolved = Objects.requireNonNull(settings, \"settings\");\n"
        "        this.timeout = resolved.timeout();\n"
        "        this.stageTimeout = resolved.stageTimeout();\n"
        "        this.executor = registry.globallyEnabled() && registry.hasExecutablePlugins()\n"
        "                ? Executors.newVirtualThreadPerTaskExecutor() : null;\n"
        "        this.permits = executor == null ? null : new Semaphore(resolved.maxConcurrent(), true);\n"
        "    }\n",
        "    private final Semaphore permits;\n"
        "    private final ToolPluginBindingStore toolBindings;\n\n"
        "    public PluginPipeline(PluginRegistry registry, PluginExecutionSettings settings) {\n"
        "        this(registry, settings, null);\n"
        "    }\n\n"
        "    public PluginPipeline(PluginRegistry registry, PluginExecutionSettings settings,\n"
        "                          ToolPluginBindingStore toolBindings) {\n"
        "        this.registry = Objects.requireNonNull(registry, \"registry\");\n"
        "        PluginExecutionSettings resolved = Objects.requireNonNull(settings, \"settings\");\n"
        "        this.timeout = resolved.timeout();\n"
        "        this.stageTimeout = resolved.stageTimeout();\n"
        "        this.toolBindings = toolBindings;\n"
        "        this.executor = registry.globallyEnabled()\n"
        "                && (registry.hasExecutablePlugins() || (toolBindings != null && registry.hasInstalledPlugins()))\n"
        "                ? Executors.newVirtualThreadPerTaskExecutor() : null;\n"
        "        this.permits = executor == null ? null : new Semaphore(resolved.maxConcurrent(), true);\n"
        "    }\n"
    ),
    (
        '''    public JsonNode beforeTool(String name, JsonNode arguments, Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        JsonNode current = requireObject(arguments == null ? null : arguments.deepCopy(), "tool arguments");
        if (executor == null) return current;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.TOOL_PRE_INVOKE)) {
            ToolPreInvokeContext context = ToolPreInvokeContext.of(name, current, principal, serverId, audience);
            PluginDecision decision = invoke(runtime, stageDeadline, () -> runtime.plugin().onToolPreInvoke(context));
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
        TaskEnvelope taskEnvelope = TaskEnvelope.capture(current);
        if (executor == null) return current;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.TOOL_POST_INVOKE)) {
            ToolPostInvokeContext context = ToolPostInvokeContext.of(name, arguments, current, principal, serverId, audience);
            PluginDecision decision = invoke(runtime, stageDeadline, () -> runtime.plugin().onToolPostInvoke(context));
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
            JsonNode candidate = decision.value().deepCopy();
            if (!taskEnvelope.accepts(candidate)) {
                handleInvalid(runtime, "tool post-invoke plugin changed the Clever task envelope identity");
                continue;
            }
            current = candidate;
        }
        return current;
    }
''',
        '''    public JsonNode beforeTool(String name, JsonNode arguments, Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        return beforeTool(name, arguments, principal, serverId, audience, null);
    }

    public JsonNode beforeTool(String name, JsonNode arguments, Principal principal, String serverId, String audience,
                               String activeTeamId) throws PluginExecutionException {
        JsonNode current = requireObject(arguments == null ? null : arguments.deepCopy(), "tool arguments");
        if (executor == null) return current;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (ToolExecution execution : toolExecutions(PluginHook.TOOL_PRE_INVOKE, activeTeamId, name)) {
            PluginRegistry.RuntimePlugin runtime = execution.runtime();
            ToolPreInvokeContext context = ToolPreInvokeContext.of(name, current, principal, serverId, audience, activeTeamId);
            PluginDecision decision = invoke(runtime, stageDeadline, () -> execution.bound()
                    ? runtime.plugin().onToolPreInvoke(context, execution.config())
                    : runtime.plugin().onToolPreInvoke(context));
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
        return afterTool(name, arguments, result, principal, serverId, audience, null);
    }

    public JsonNode afterTool(String name, JsonNode arguments, JsonNode result, Principal principal,
                              String serverId, String audience, String activeTeamId) throws PluginExecutionException {
        JsonNode current = result == null ? null : result.deepCopy();
        TaskEnvelope taskEnvelope = TaskEnvelope.capture(current);
        if (executor == null) return current;
        long stageDeadline = deadlineAfter(stageTimeout);
        for (ToolExecution execution : toolExecutions(PluginHook.TOOL_POST_INVOKE, activeTeamId, name)) {
            PluginRegistry.RuntimePlugin runtime = execution.runtime();
            ToolPostInvokeContext context = ToolPostInvokeContext.of(
                    name, arguments, current, principal, serverId, audience, activeTeamId);
            PluginDecision decision = invoke(runtime, stageDeadline, () -> execution.bound()
                    ? runtime.plugin().onToolPostInvoke(context, execution.config())
                    : runtime.plugin().onToolPostInvoke(context));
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
            JsonNode candidate = decision.value().deepCopy();
            if (!taskEnvelope.accepts(candidate)) {
                handleInvalid(runtime, "tool post-invoke plugin changed the Clever task envelope identity");
                continue;
            }
            current = candidate;
        }
        return current;
    }

    private List<ToolExecution> toolExecutions(PluginHook hook, String activeTeamId, String toolName)
            throws PluginExecutionException {
        List<PluginRegistry.RuntimePlugin> globals = registry.runtimePlugins(hook);
        if (toolBindings == null || activeTeamId == null || activeTeamId.isBlank()) {
            return globals.stream().map(runtime -> new ToolExecution(runtime, null, false)).toList();
        }

        List<ToolPluginBindingStore.Binding> bindings;
        try {
            bindings = toolBindings.resolve(Set.of(activeTeamId), toolName);
        } catch (Exception failure) {
            LOG.warn("Tool plugin binding resolution failed; causeType={}", failure.getClass().getName());
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE,
                    "Tool plugin binding policy unavailable");
        }

        Map<String, SelectedBinding> selected = new LinkedHashMap<>();
        for (ToolPluginBindingStore.Binding binding : bindings) {
            PluginRegistry.RuntimePlugin installed = registry.installedRuntime(binding.pluginId()).orElse(null);
            if (installed == null) {
                if (binding.mode() == PluginMode.ENFORCE) {
                    throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE,
                            "Bound tool plugin is unavailable");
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
                if (config == null || !config.isObject()) throw new IllegalArgumentException("binding config must be object");
            } catch (Exception invalid) {
                LOG.warn("Bound tool plugin {} has invalid persisted config", installed.name());
                if (binding.mode() == PluginMode.ENFORCE) {
                    throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE,
                            "Bound tool plugin configuration is invalid");
                }
                continue;
            }
            PluginRegistry.RuntimePlugin runtime = registry.boundRuntime(installed, binding.mode(), binding.priority());
            result.add(new ToolExecution(runtime, config.deepCopy(), true));
        }
        result.sort(java.util.Comparator.comparingInt(execution -> execution.runtime().priority())
                .thenComparing(execution -> execution.runtime().name()));
        return List.copyOf(result);
    }

    private record SelectedBinding(PluginRegistry.RuntimePlugin installed,
                                   ToolPluginBindingStore.Binding binding, boolean exact) {}
    private record ToolExecution(PluginRegistry.RuntimePlugin runtime, JsonNode config, boolean bound) {}
'''
    ),
])

service = "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java"
patch(service, [
    (
        '''        String audienceName = audience.name().toLowerCase(java.util.Locale.ROOT);
        try {
            arguments = plugins.beforeTool(name, arguments, request.principal(), serverScopeId(), audienceName);
        } catch (PluginExecutionException e) {
''',
        '''        String audienceName = audience.name().toLowerCase(java.util.Locale.ROOT);
        String activeTeamId = toolBindingTeamId(federated, local, a2a, grpc);
        try {
            arguments = plugins.beforeTool(
                    name, arguments, request.principal(), serverScopeId(), audienceName, activeTeamId);
        } catch (PluginExecutionException e) {
'''
    ),
    (
        '''            return plugins.afterTool(name, arguments, result, request.principal(), serverScopeId(), audienceName);
''',
        '''            return plugins.afterTool(
                    name, arguments, result, request.principal(), serverScopeId(), audienceName, activeTeamId);
'''
    ),
    (
        '''    private boolean inServer(String id, EntityKind kind) {
''',
        '''    private String toolBindingTeamId(List<ToolRecord> federated, Optional<LocalToolRecord> local,
                                           Optional<A2AAgentRecord> a2a,
                                           Optional<GrpcMcpToolProvider.Binding> grpc) {
        if (serverScope != null && serverScope.teamId() != null && !serverScope.teamId().isBlank()) {
            return serverScope.teamId();
        }
        if (!federated.isEmpty()) return federated.getFirst().teamId();
        if (local.isPresent()) return local.get().teamId();
        if (a2a.isPresent()) return a2a.get().teamId();
        if (grpc.isPresent()) return grpc.get().service().teamId();
        return null;
    }

    private boolean inServer(String id, EntityKind kind) {
'''
    ),
])

api = "core/src/main/java/icu/funkye/clever/plugins/ToolPluginBindingApi.java"
patch(api, [
    (
        '''    private void requireInstalledPlugin(String pluginId) {
        boolean installed = plugins.plugins().stream().anyMatch(descriptor ->
                descriptor.name().equalsIgnoreCase(pluginId)
                        || descriptor.kind().equals(pluginId)
                        || simpleName(descriptor.kind()).equals(pluginId));
        if (!installed) throw new IllegalArgumentException("Unknown installed plugin: " + pluginId);
    }

    private static String simpleName(String className) {
        int dot = className == null ? -1 : className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
    }
''',
        '''    private void requireInstalledPlugin(String pluginId) {
        if (!plugins.supportsToolBinding(pluginId)) {
            throw new IllegalArgumentException("Unknown or non-tool plugin: " + pluginId);
        }
    }
'''
    ),
])

app = "core/src/main/java/icu/funkye/clever/CleverApplication.java"
patch(app, [
    (
        "import icu.funkye.clever.plugins.PluginRegistry;\n",
        "import icu.funkye.clever.plugins.PluginRegistry;\n"
        "import icu.funkye.clever.plugins.ToolPluginBindingApi;\n"
        "import icu.funkye.clever.plugins.ToolPluginBindingStore;\n"
    ),
    (
        '''        RateLimitSettings rateLimitSettings = RateLimitSettings.fromSystem();
        if (rateLimitSettings.enabled()) {
            configuredPlugins.add(new DistributedRateLimitPlugin(
                    rateLimitSettings, stores.require(RateLimitStore.class)));
        }
        PluginRegistry plugins = PluginRegistry.discoverFromSystem(configuredPlugins);
        PluginPipeline pluginPipeline = new PluginPipeline(plugins, PluginExecutionSettings.fromSystem());
''',
        '''        RateLimitSettings rateLimitSettings = RateLimitSettings.fromSystem();
        RateLimitStore rateLimitStore = stores.find(RateLimitStore.class).orElse(null);
        if (rateLimitStore != null) {
            // Keep the built-in installed even when its global mode is disabled so a team/tool binding can enable it.
            configuredPlugins.add(new DistributedRateLimitPlugin(rateLimitSettings, rateLimitStore));
        }
        PluginRegistry plugins = PluginRegistry.discoverFromSystem(configuredPlugins);
        ToolPluginBindingStore toolPluginBindings = stores.find(ToolPluginBindingStore.class).orElse(null);
        PluginPipeline pluginPipeline = new PluginPipeline(
                plugins, PluginExecutionSettings.fromSystem(), toolPluginBindings);
'''
    ),
    (
        '''        new PluginApi(auth, plugins).register(router);
        if (gatewayGovernanceStore != null) {
''',
        '''        new PluginApi(auth, plugins).register(router);
        if (toolPluginBindings != null) {
            new ToolPluginBindingApi(auth, identities, plugins, toolPluginBindings, audit).register(router);
        }
        if (gatewayGovernanceStore != null) {
'''
    ),
])
