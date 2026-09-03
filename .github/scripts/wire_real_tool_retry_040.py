from pathlib import Path


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text()
    if text.count(old) != 1:
        raise SystemExit(f"anchor changed in {path}: {old[:180]!r}")
    p.write_text(text.replace(old, new, 1))


pipeline = Path("core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java")
text = pipeline.read_text()
anchor = '''    private List<ToolExecution> toolExecutions(PluginHook hook, String activeTeamId, String toolName)
            throws PluginExecutionException {
'''
method = '''    /** Resolve post-invoke retry actions through the same effective global/binding policy snapshot. */
    public ToolRetryDirective retryAfterTool(String name, JsonNode arguments, JsonNode result, Principal principal,
                                             String serverId, String audience, String activeTeamId, int attempt)
            throws PluginExecutionException {
        if (executor == null) return ToolRetryDirective.none();
        long stageDeadline = deadlineAfter(stageTimeout);
        for (ToolExecution execution : toolExecutions(PluginHook.TOOL_POST_INVOKE, activeTeamId, name)) {
            PluginRegistry.RuntimePlugin runtime = execution.runtime();
            ToolPostInvokeContext context = ToolPostInvokeContext.of(
                    name, arguments, result, principal, serverId, audience, activeTeamId);
            ToolRetryDirective directive = invokeRetry(runtime, stageDeadline,
                    () -> runtime.plugin().onToolRetry(context, attempt,
                            execution.bound() ? execution.config() : JSON.createObjectNode()));
            if (directive != null && directive.retry()) return directive;
        }
        return ToolRetryDirective.none();
    }

'''
if text.count(anchor) != 1:
    raise SystemExit("toolExecutions anchor changed")
text = text.replace(anchor, method + anchor, 1)

invoke_anchor = '''    private PluginDecision handleFailure(PluginRegistry.RuntimePlugin runtime, PluginExecutionException.Kind kind,
'''
invoke_retry = '''    private ToolRetryDirective invokeRetry(PluginRegistry.RuntimePlugin runtime, long stageDeadline,
                                                   Callable<ToolRetryDirective> call)
            throws PluginExecutionException {
        long now = System.nanoTime();
        long deadline = Math.min(saturatedAdd(now, timeout.toNanos()), stageDeadline);
        long permitBudget = remainingNanos(deadline, System.nanoTime());
        if (permitBudget <= 0) return retryFailure(runtime, PluginExecutionException.Kind.TIMEOUT, null);
        boolean acquired;
        try {
            acquired = permits.tryAcquire(permitBudget, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "Plugin policy interrupted");
        }
        if (!acquired) return retryFailure(runtime, PluginExecutionException.Kind.TIMEOUT, null);
        Future<ToolRetryDirective> future;
        try {
            future = executor.submit(() -> {
                try { return call.call(); }
                finally { permits.release(); }
            });
        } catch (RejectedExecutionException e) {
            permits.release();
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
            future.cancel(true);
            return retryFailure(runtime, PluginExecutionException.Kind.TIMEOUT, e);
        } catch (ExecutionException e) {
            return retryFailure(runtime, PluginExecutionException.Kind.FAILURE, e.getCause());
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "Plugin policy interrupted");
        }
    }

    private ToolRetryDirective retryFailure(PluginRegistry.RuntimePlugin runtime, PluginExecutionException.Kind kind,
                                            Throwable failure) throws PluginExecutionException {
        LOG.warn("Plugin {} retry action {} at hook execution{}", runtime.name(),
                kind.name().toLowerCase(Locale.ROOT), failure == null ? "" : "; causeType=" + failure.getClass().getName());
        if (runtime.mode() == PluginMode.ENFORCE) {
            throw new PluginExecutionException(kind, "Plugin retry policy unavailable");
        }
        return ToolRetryDirective.none();
    }

'''
if text.count(invoke_anchor) != 1:
    raise SystemExit("invoke failure anchor changed")
text = text.replace(invoke_anchor, invoke_retry + invoke_anchor, 1)
pipeline.write_text(text)

service = Path("core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java")
text = service.read_text()
import_anchor = "import icu.funkye.clever.plugins.PluginPipeline;\n"
if text.count(import_anchor) != 1:
    raise SystemExit("PluginPipeline import anchor changed")
text = text.replace(import_anchor, import_anchor + "import icu.funkye.clever.plugins.ToolRetryDirective;\n", 1)

start_marker = "        JsonNode result;\n        if (grpc.isPresent()) {\n"
end_marker = "        try {\n            return plugins.afterTool(\n"
start = text.find(start_marker)
end = text.find(end_marker, start)
if start < 0 or end < 0:
    raise SystemExit("tool dispatch block anchors changed")
replacement = '''        JsonNode result = ToolRetryExecutor.execute(
                () -> invokeToolAttempt(name, params, arguments, request, audienceName, grpc, a2a, local, federated),
                (attemptResult, retriesPerformed) -> {
                    try {
                        return plugins.retryAfterTool(name, arguments, attemptResult, request.principal(),
                                serverScopeId(), audienceName, activeTeamId, retriesPerformed);
                    } catch (PluginExecutionException failure) {
                        throw pluginFailure(failure);
                    }
                });
        if (!federated.isEmpty()) {
            result = tasks.bindToolResultIfTask(federated.getFirst(), result, request, serverScopeId());
        }
'''
text = text[:start] + replacement + text[end:]

read_resource_anchor = '''    @Override
    public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
'''
helper = '''    private JsonNode invokeToolAttempt(String name, JsonNode params, JsonNode arguments, GatewayRequest request,
                                       String audienceName, Optional<GrpcMcpToolProvider.Binding> grpc,
                                       Optional<A2AAgentRecord> a2a, Optional<LocalToolRecord> local,
                                       List<ToolRecord> federated) throws Exception {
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
                return agentResult;
            } finally {
                JsonNode observed = agentResult == null ? null : agentResult.get("structuredContent");
                plugins.observeAgentPost(agent.id(), observed, agentSuccess, request.principal(), serverScopeId(), audienceName);
            }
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
        ObjectNode forwarded = params.deepCopy();
        forwarded.set("arguments", arguments.deepCopy());
        return upstream.invoke(gateway(tool.gatewayId()), "tools/call", name, forwarded, request);
    }

'''
if text.count(read_resource_anchor) != 1:
    raise SystemExit("readResource anchor changed")
text = text.replace(read_resource_anchor, helper + read_resource_anchor, 1)
service.write_text(text)

app = Path("core/src/main/java/icu/funkye/clever/CleverApplication.java")
text = app.read_text()
import_anchor = "import icu.funkye.clever.plugins.builtin.OutputLengthGuardPlugin;\n"
if text.count(import_anchor) != 1:
    raise SystemExit("built-in plugin import anchor changed")
text = text.replace(import_anchor, import_anchor + "import icu.funkye.clever.plugins.builtin.RetryWithBackoffPlugin;\n", 1)
plugin_anchor = "        configuredPlugins.add(new SQLSanitizer());\n"
if text.count(plugin_anchor) != 1:
    raise SystemExit("SQL plugin wiring anchor changed")
text = text.replace(plugin_anchor, plugin_anchor + "        configuredPlugins.add(new RetryWithBackoffPlugin());\n", 1)
app.write_text(text)
