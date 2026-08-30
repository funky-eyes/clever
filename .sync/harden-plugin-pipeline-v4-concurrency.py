from pathlib import Path

p=Path('core/src/test/java/icu/funkye/clever/plugins/PluginPipelineTest.java')
text=p.read_text()
if 'import com.fasterxml.jackson.databind.JsonNode;\n' not in text:
    text=text.replace('import com.fasterxml.jackson.databind.ObjectMapper;\n',
                      'import com.fasterxml.jackson.databind.JsonNode;\nimport com.fasterxml.jackson.databind.ObjectMapper;\n')
anchor='''    @Test void postTransformChainsOnDeepCopies() throws Exception {
'''
extra='''    @Test void concurrentRequestsRemainIsolatedAndRespectBulkhead() throws Exception {
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        CleverPlugin plugin = plugin("concurrent", 1, PluginMode.ENFORCE,
                Set.of(PluginHook.TOOL_PRE_INVOKE), context -> {
                    int current = active.incrementAndGet();
                    maxActive.accumulateAndGet(current, Math::max);
                    try {
                        Thread.sleep(15);
                        ObjectNode copy = (ObjectNode) context.arguments().deepCopy();
                        copy.put("observed", copy.path("requestId").asInt());
                        return PluginDecision.allow(copy);
                    } finally {
                        active.decrementAndGet();
                    }
                });
        try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofSeconds(2), 4));
             var callers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<JsonNode>> futures = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                int requestId = i;
                futures.add(callers.submit(() -> pipeline.beforeTool("t",
                        JSON.createObjectNode().put("requestId", requestId), Principal.bootstrap(), "s", "model")));
            }
            for (int i = 0; i < futures.size(); i++) {
                JsonNode out = futures.get(i).get(3, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(out.path("requestId").asInt()).isEqualTo(i);
                assertThat(out.path("observed").asInt()).isEqualTo(i);
            }
        }
        assertThat(maxActive.get()).isBetween(1, 4);
        assertThat(active).hasValue(0);
    }

    @Test void samePriorityOrderingIsStableByPluginNameAcrossConcurrentCalls() throws Exception {
        CleverPlugin z = plugin("z-last", 10, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
            ObjectNode copy=(ObjectNode)c.arguments().deepCopy();
            copy.put("order", copy.path("order").asText("") + "z");
            return PluginDecision.allow(copy);
        });
        CleverPlugin a = plugin("a-first", 10, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
            ObjectNode copy=(ObjectNode)c.arguments().deepCopy();
            copy.put("order", copy.path("order").asText("") + "a");
            return PluginDecision.allow(copy);
        });
        try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, List.of(z, a)),
                new PluginExecutionSettings(Duration.ofSeconds(1), 8));
             var callers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<JsonNode>> futures = new ArrayList<>();
            for (int i=0;i<32;i++) futures.add(callers.submit(() -> pipeline.beforeTool("t",
                    JSON.createObjectNode(), Principal.bootstrap(), "s", "model")));
            for (var future : futures) assertThat(future.get().path("order").asText()).isEqualTo("az");
        }
    }

'''
if text.count(anchor)!=1: raise SystemExit('post transform anchor mismatch')
p.write_text(text.replace(anchor,extra+anchor))
print('added concurrent plugin pipeline isolation regressions')
