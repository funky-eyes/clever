from pathlib import Path

settings=Path('core/src/main/java/icu/funkye/clever/plugins/ExternalMcpPluginSettings.java')
s=settings.read_text()
old='''                out.add(new ExternalMcpPlugin(text(n,"name",true),text(n,"description",false),text(n,"version",false),text(n,"url",true),mode,n.path("priority").isMissingNode()?100:n.path("priority").intValue(),hooks,tags,upstream));'''
new='''                int priority = 100;
                JsonNode priorityNode = n.get("priority");
                if (priorityNode != null) {
                    if (!priorityNode.isIntegralNumber() || !priorityNode.canConvertToInt()) {
                        throw new IllegalArgumentException("external plugin priority must be an integer");
                    }
                    priority = priorityNode.intValue();
                }
                out.add(new ExternalMcpPlugin(text(n,"name",true),text(n,"description",false),text(n,"version",false),text(n,"url",true),mode,priority,hooks,tags,upstream));'''
if old not in s: raise SystemExit('priority anchor missing')
settings.write_text(s.replace(old,new))

p=Path('core/src/test/java/icu/funkye/clever/plugins/ExternalMcpPluginSettingsTest.java')
t=p.read_text()
anchor='''    @Test void rejectsUnsupportedHooksBeforeConstructingRuntimePlugin() {'''
case=r'''    @Test void rejectsNonIntegerPriorityInsteadOfSilentlyPromotingIt() {
        assertThatThrownBy(() -> ExternalMcpPluginSettings.parse(
                "[{\"name\":\"p\",\"url\":\"https://example.com/mcp\",\"hooks\":[\"tool_pre_invoke\"],\"priority\":\"1\"}]", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("priority must be an integer");
    }

'''
if anchor not in t: raise SystemExit('settings test anchor missing')
p.write_text(t.replace(anchor,case+anchor))

p=Path('core/src/test/java/icu/funkye/clever/upstream/ExternalMcpPluginHttpE2ETest.java')
t=p.read_text()
anchor='''    @Test void postHookMapsOnlyResultAndAmbiguousViolationIsRejected() throws Exception {'''
case=r'''    @Test void taskResultIsRejectedAndPipelineStageDeadlineBoundsSlowRemotePlugin() throws Exception {
        try (TestServer task = new TestServer((e,b) -> taskResult(b.path("id")))) {
            assertThatThrownBy(() -> plugin(task.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE))
                    .onToolPreInvoke(pre())).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("complete MCP result");
        }
        try (TestServer slow = new TestServer((e,b) -> {
            Thread.sleep(180);
            return complete(b.path("id"), Map.of("continue_processing", true));
        })) {
            ExternalMcpPlugin remote = plugin(slow.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE));
            try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, java.util.List.of(remote)),
                    new PluginExecutionSettings(Duration.ofMillis(250), Duration.ofMillis(35), 2))) {
                long started = System.nanoTime();
                assertThatThrownBy(() -> pipeline.beforeTool("weather", JSON.createObjectNode(), null, "", "model"))
                        .isInstanceOfSatisfying(PluginExecutionException.class,
                                x -> assertThat(x.kind()).isEqualTo(PluginExecutionException.Kind.TIMEOUT));
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(150));
            }
        }
    }

    @Test void externalPluginRunsThroughSharedPipelineForPreAndPostTransforms() throws Exception {
        try (TestServer server = new TestServer((e,b) -> {
            String hook = e.getRequestHeaders().getFirst("Mcp-Name");
            if ("tool_pre_invoke".equals(hook)) {
                return complete(b.path("id"), Map.of("continue_processing", true,
                        "modified_payload", Map.of("name", "weather", "args", Map.of("city", "pipeline"))));
            }
            return complete(b.path("id"), Map.of("continue_processing", true,
                    "modified_payload", Map.of("name", "weather", "result", Map.of("safe", true))));
        })) {
            ExternalMcpPlugin remote = plugin(server.url(), PluginMode.ENFORCE,
                    Set.of(PluginHook.TOOL_PRE_INVOKE, PluginHook.TOOL_POST_INVOKE));
            try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, java.util.List.of(remote)),
                    new PluginExecutionSettings(Duration.ofMillis(500), Duration.ofMillis(800), 2))) {
                JsonNode args = pipeline.beforeTool("weather", JSON.createObjectNode().put("city", "client"), null, "", "model");
                assertThat(args.path("city").asText()).isEqualTo("pipeline");
                JsonNode result = pipeline.afterTool("weather", args, JSON.createObjectNode().put("secret", "x"), null, "", "model");
                assertThat(result.path("safe").asBoolean()).isTrue();
                assertThat(result.has("secret")).isFalse();
            }
        }
    }

'''
if anchor not in t: raise SystemExit('http e2e anchor missing')
t=t.replace(anchor,case+anchor)
helper='''    private static String complete(JsonNode id, Map<String,Object> structured) throws Exception {'''
insert=r'''    private static String taskResult(JsonNode id) throws Exception {
        var root = JSON.createObjectNode(); root.put("jsonrpc", "2.0"); root.set("id", id.deepCopy());
        var result = root.putObject("result"); result.put("resultType", "task"); result.put("taskId", "remote-task");
        result.put("status", "working"); result.put("createdAt", "2026-08-30T00:00:00Z");
        return JSON.writeValueAsString(root);
    }
'''
if helper not in t: raise SystemExit('helper anchor missing')
t=t.replace(helper,insert+helper)
p.write_text(t)
print('hardened external MCP config, task-result rejection, and shared-pipeline deadline E2E')
