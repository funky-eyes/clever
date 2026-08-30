from pathlib import Path
p=Path('core/src/test/java/icu/funkye/clever/mcp/RegistryMcpGrpcIntegrationTest.java')
s=p.read_text()
s=s.replace('import icu.funkye.clever.observability.PlatformRuntimeMetrics;\n', 'import icu.funkye.clever.observability.PlatformRuntimeMetrics;\nimport icu.funkye.clever.mcpapps.McpAppsPolicy;\nimport icu.funkye.clever.plugins.*;\n')
s=s.replace('import java.util.Set;\n', 'import java.util.Set;\nimport java.time.Duration;\nimport java.util.concurrent.atomic.AtomicInteger;\nimport java.util.concurrent.atomic.AtomicReference;\n')
anchor='''    @Test\n    void convertsSanitizedGrpcStatusFailuresIntoToolErrors() throws Exception {'''
test=r'''    @Test
    void pluginPipelineTransformsGrpcArgumentsAndResultAndDenyStopsInvoker() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<JsonNode> received = new AtomicReference<>();
        Fixture fixture = fixture((service, snapshot, method, arguments) -> {
            calls.incrementAndGet();
            received.set(arguments.deepCopy());
            return JSON.createObjectNode().put("status", arguments.path("service").asText());
        });
        String name = service(fixture.provider()).listTools(request()).get(0).path("name").asText();
        CleverPlugin transformer = new CleverPlugin() {
            @Override public String name() { return "transform"; }
            @Override public Set<PluginHook> hooks() { return Set.of(PluginHook.TOOL_PRE_INVOKE, PluginHook.TOOL_POST_INVOKE); }
            @Override public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                ObjectNode value = (ObjectNode) context.arguments().deepCopy();
                value.put("service", "pre");
                return PluginDecision.allow(value);
            }
            @Override public PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
                ObjectNode value = (ObjectNode) context.result().deepCopy();
                value.put("postProcessed", true);
                return PluginDecision.allow(value);
            }
        };
        try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, List.of(transformer)),
                new PluginExecutionSettings(Duration.ofMillis(500), 4))) {
            RegistryMcpGatewayService gateway = service(fixture.provider(), null, pipeline);
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode().put("service", "client"));
            JsonNode result = gateway.callTool(name, params, request());
            assertThat(calls).hasValue(1);
            assertThat(received.get().path("service").asText()).isEqualTo("pre");
            assertThat(result.path("structuredContent").path("status").asText()).isEqualTo("pre");
            assertThat(result.path("postProcessed").asBoolean()).isTrue();
        }
        CleverPlugin blocker = new CleverPlugin() {
            @Override public String name() { return "block"; }
            @Override public Set<PluginHook> hooks() { return Set.of(PluginHook.TOOL_PRE_INVOKE); }
            @Override public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) { return PluginDecision.deny("blocked"); }
        };
        try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, List.of(blocker)),
                new PluginExecutionSettings(Duration.ofMillis(500), 4))) {
            RegistryMcpGatewayService gateway = service(fixture.provider(), null, pipeline);
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode().put("service", "client"));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> gateway.callTool(name, params, request()))
                    .isInstanceOf(McpServiceException.class).hasMessage("blocked");
            assertThat(calls).hasValue(1);
        }
    }

'''
if anchor not in s: raise SystemExit('test anchor missing')
s=s.replace(anchor,test+anchor)
helper='''    private static RegistryMcpGatewayService service(GrpcMcpToolProvider grpc, ServerRecord server) {\n        return new RegistryMcpGatewayService(emptyRegistry(), null, disabledTasks(), null, server,\n                null, null, null, null, PlatformRuntimeMetrics.disabled(), grpc);\n    }\n'''
replacement=helper+'''\n    private static RegistryMcpGatewayService service(GrpcMcpToolProvider grpc, ServerRecord server, PluginPipeline plugins) {\n        return new RegistryMcpGatewayService(emptyRegistry(), null, disabledTasks(), null, server,\n                null, null, null, null, PlatformRuntimeMetrics.disabled(), grpc, new McpAppsPolicy(false), plugins);\n    }\n'''
if helper not in s: raise SystemExit('helper anchor missing')
s=s.replace(helper,replacement)
p.write_text(s)
print('materialized cross-protocol plugin E2E: gRPC')
