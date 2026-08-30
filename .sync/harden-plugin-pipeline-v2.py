from pathlib import Path

def replace(path, old, new):
    p=Path(path); text=p.read_text()
    if text.count(old)!=1: raise SystemExit(f'anchor mismatch {path}: {text.count(old)}')
    p.write_text(text.replace(old,new))

# One timeout is one end-to-end plugin budget: queue/bulkhead wait plus actual execution.
p='core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java'
old='''    private PluginDecision invoke(PluginRegistry.RuntimePlugin runtime, Callable<PluginDecision> call)
            throws PluginExecutionException {
        boolean acquired;
        try {
            acquired = permits.tryAcquire(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "Plugin policy interrupted");
        }
        if (!acquired) {
            return handleFailure(runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin policy capacity exhausted", null);
        }
        Future<PluginDecision> future;
        try {
            future = executor.submit(() -> {
                try { return call.call(); }
                finally { permits.release(); }
            });
        } catch (RejectedExecutionException e) {
            permits.release();
            return handleFailure(runtime, PluginExecutionException.Kind.FAILURE, "Plugin policy unavailable", e);
        }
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
'''
new='''    private PluginDecision invoke(PluginRegistry.RuntimePlugin runtime, Callable<PluginDecision> call)
            throws PluginExecutionException {
        long deadline = System.nanoTime() + timeout.toNanos();
        boolean acquired;
        try {
            acquired = permits.tryAcquire(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "Plugin policy interrupted");
        }
        if (!acquired) {
            return handleFailure(runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin policy capacity exhausted", null);
        }
        Future<PluginDecision> future;
        try {
            future = executor.submit(() -> {
                try { return call.call(); }
                finally { permits.release(); }
            });
        } catch (RejectedExecutionException e) {
            permits.release();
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
'''
replace(p,old,new)
replace(p,
'''    private static String safeReason(String value, String fallback) { return value == null || value.isBlank() ? fallback : value; }
''',
'''    private static String safeReason(String value, String fallback) {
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
''')

# Plugin names are identity keys: duplicate names make ordering/config/audit ambiguous, so fail at startup.
p='core/src/main/java/icu/funkye/clever/plugins/PluginRegistry.java'
old='''        runtime.sort(Comparator.comparingInt(RuntimePlugin::priority).thenComparing(RuntimePlugin::name));
        this.runtimePlugins = List.copyOf(runtime);
'''
new='''        runtime.sort(Comparator.comparingInt(RuntimePlugin::priority).thenComparing(RuntimePlugin::name));
        for (int i = 1; i < runtime.size(); i++) {
            if (runtime.get(i - 1).name().equals(runtime.get(i).name())) {
                throw new IllegalArgumentException("duplicate plugin name: " + runtime.get(i).name());
            }
        }
        this.runtimePlugins = List.copyOf(runtime);
'''
replace(p,old,new)

# Avoid brittle reflective AssertJ property extraction on exceptions and cover duplicate identity invariant.
p='core/src/test/java/icu/funkye/clever/plugins/PluginPipelineTest.java'
text=Path(p).read_text()
text=text.replace('''            assertThatThrownBy(() -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOf(PluginExecutionException.class).extracting("kind").isEqualTo(PluginExecutionException.Kind.TIMEOUT);
''','''            assertThatThrownBy(() -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class,
                            e -> assertThat(e.kind()).isEqualTo(PluginExecutionException.Kind.TIMEOUT));
''')
text=text.replace('''            assertThatThrownBy(() -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .extracting("kind").isEqualTo(PluginExecutionException.Kind.TIMEOUT);
''','''            assertThatThrownBy(() -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class,
                            e -> assertThat(e.kind()).isEqualTo(PluginExecutionException.Kind.TIMEOUT));
''')
anchor='''    @Test void postTransformChainsOnDeepCopies() throws Exception {
'''
extra='''    @Test void duplicatePluginNamesFailFastBeforeServingTraffic() {
        CleverPlugin a=plugin("same",1,PluginMode.ENFORCE,Set.of(),c->PluginDecision.allow(c.arguments()));
        CleverPlugin b=plugin("same",2,PluginMode.PERMISSIVE,Set.of(),c->PluginDecision.allow(c.arguments()));
        assertThatThrownBy(() -> new PluginRegistry(true,List.of(a,b)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("duplicate plugin name");
    }

'''
if text.count(anchor)!=1: raise SystemExit('pipeline post test anchor mismatch')
Path(p).write_text(text.replace(anchor,extra+anchor))

# Service-level E2E: authorization/resolution happen before plugin execution; enforcing plugin blocks before any upstream call,
# and the same pipeline receives the APP audience path.
p='core/src/test/java/icu/funkye/clever/mcp/McpAppsAudienceIntegrationTest.java'
text=Path(p).read_text()
text=text.replace('import icu.funkye.clever.observability.PlatformRuntimeMetrics;\n',
                  'import icu.funkye.clever.observability.PlatformRuntimeMetrics;\nimport icu.funkye.clever.plugins.*;\n')
text=text.replace('import java.net.InetSocketAddress;\n', 'import java.net.InetSocketAddress;\nimport java.time.Duration;\n')
anchor='''    @Test
    void discoverCapabilityRequiresCurrentAuthenticatedResourcesPermission() {
'''
extra='''    @Test
    void enforcingPipelineBlocksResolvedFederatedToolBeforeUpstreamAndPreservesAudience() throws Exception {
        ObjectNode modelMeta = JSON.createObjectNode();
        ToolRecord modelTool = new ToolRecord("t1", "g1", "modelTool", null,
                JSON.createObjectNode().put("type", "object"), null, null, modelMeta, true,
                Visibility.PRIVATE, null, "bootstrap", 1, 1, 0);
        java.util.concurrent.atomic.AtomicReference<String> audience = new java.util.concurrent.atomic.AtomicReference<>();
        CleverPlugin blocker = new CleverPlugin() {
            @Override public String name() { return "blocker"; }
            @Override public Set<PluginHook> hooks() { return Set.of(PluginHook.TOOL_PRE_INVOKE); }
            @Override public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                audience.set(context.audience());
                return PluginDecision.deny("blocked by test policy");
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, List.of(blocker)),
                new PluginExecutionSettings(Duration.ofMillis(200), 4))) {
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new FixedRegistry(modelTool), null, disabledTasks(), null, null,
                    null, null, null, null, PlatformRuntimeMetrics.disabled(), null, new McpAppsPolicy(true), pipeline);
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode());
            assertThatThrownBy(() -> service.callTool("modelTool", params, request(Principal.bootstrap())))
                    .isInstanceOf(McpServiceException.class).hasMessage("blocked by test policy");
            assertThat(audience).hasValue("model");
        }

        ObjectNode appMeta = (ObjectNode) JSON.readTree("{\\\"ui\\\":{\\\"audience\\\":[\\\"app\\\"]}}");
        ToolRecord appTool = new ToolRecord("t2", "g1", "appTool", null,
                JSON.createObjectNode().put("type", "object"), null, null, appMeta, true,
                Visibility.PRIVATE, null, "bootstrap", 1, 1, 0);
        try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, List.of(blocker)),
                new PluginExecutionSettings(Duration.ofMillis(200), 4))) {
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new FixedRegistry(appTool), null, disabledTasks(), null, null,
                    null, null, null, null, PlatformRuntimeMetrics.disabled(), null, new McpAppsPolicy(true), pipeline);
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode());
            assertThatThrownBy(() -> service.callAppTool("appTool", params, request(Principal.bootstrap())))
                    .isInstanceOf(McpServiceException.class).hasMessage("blocked by test policy");
            assertThat(audience).hasValue("app");
        }
    }

'''
if text.count(anchor)!=1: raise SystemExit('MCP audience integration anchor mismatch')
Path(p).write_text(text.replace(anchor,extra+anchor))

print('applied plugin pipeline v2 hardening')
