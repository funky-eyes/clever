from pathlib import Path


def replace(path, old, new):
    p = Path(path)
    text = p.read_text()
    if text.count(old) != 1:
        raise SystemExit(f'anchor mismatch {path}: {text.count(old)}')
    p.write_text(text.replace(old, new))

p = 'core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java'
old = '''    public JsonNode afterTool(String name, JsonNode arguments, JsonNode result, Principal principal,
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
'''
new = '''    public JsonNode afterTool(String name, JsonNode arguments, JsonNode result, Principal principal,
                              String serverId, String audience) throws PluginExecutionException {
        JsonNode current = result == null ? null : result.deepCopy();
        TaskEnvelope taskEnvelope = TaskEnvelope.capture(current);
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
            JsonNode candidate = decision.value().deepCopy();
            if (!taskEnvelope.accepts(candidate)) {
                handleInvalid(runtime, "tool post-invoke plugin changed the Clever task envelope identity");
                continue;
            }
            current = candidate;
        }
        return current;
    }
'''
replace(p, old, new)
marker = '''    private static JsonNode requireObject(JsonNode node, String label) {
'''
helper = '''    private record TaskEnvelope(boolean task, String taskId) {
        private static TaskEnvelope capture(JsonNode value) {
            if (value == null || !"task".equals(value.path("resultType").asText())) {
                return new TaskEnvelope(false, null);
            }
            JsonNode id = value.get("taskId");
            if (id == null || !id.isTextual() || id.asText().isBlank()) {
                // A malformed task should already have been rejected by the task proxy; fail safe if it reaches plugins.
                return new TaskEnvelope(true, null);
            }
            return new TaskEnvelope(true, id.asText());
        }

        private boolean accepts(JsonNode candidate) {
            boolean candidateTask = candidate != null && "task".equals(candidate.path("resultType").asText());
            if (!task) return !candidateTask;
            if (!candidateTask || taskId == null) return false;
            JsonNode id = candidate.get("taskId");
            return id != null && id.isTextual() && taskId.equals(id.asText());
        }
    }

'''
if Path(p).read_text().count(marker) != 1:
    raise SystemExit('task envelope helper anchor mismatch')
replace(p, marker, helper + marker)

p = Path('core/src/test/java/icu/funkye/clever/plugins/PluginPipelineTest.java')
text = p.read_text()
anchor = '''    @Test void postTransformChainsOnDeepCopies() throws Exception {
'''
extra = '''    @Test void postPluginsCannotForgeOrRewriteCleverTaskIdentity() throws Exception {
        ObjectNode task = JSON.createObjectNode().put("resultType", "task").put("taskId", "clever-task-1").put("status", "working");
        CleverPlugin rewrite = new CleverPlugin() {
            public String name(){return "rewrite-task";}
            public Set<PluginHook> hooks(){return Set.of(PluginHook.TOOL_POST_INVOKE);}
            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c){
                ObjectNode value=(ObjectNode)c.result().deepCopy(); value.put("taskId", "forged"); return PluginDecision.allow(value);
            }
        };
        try (PluginPipeline pipeline = pipeline(List.of(rewrite), 500)) {
            assertThatThrownBy(() -> pipeline.afterTool("t", JSON.createObjectNode(), task, Principal.bootstrap(), "s", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class,
                            e -> assertThat(e.kind()).isEqualTo(PluginExecutionException.Kind.INVALID_TRANSFORM));
        }

        CleverPlugin ignoreRewrite = new CleverPlugin() {
            public String name(){return "ignore-rewrite";}
            public PluginMode mode(){return PluginMode.ENFORCE_IGNORE_ERROR;}
            public Set<PluginHook> hooks(){return Set.of(PluginHook.TOOL_POST_INVOKE);}
            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c){
                ObjectNode value=(ObjectNode)c.result().deepCopy(); value.put("taskId", "forged"); return PluginDecision.allow(value);
            }
        };
        try (PluginPipeline pipeline = pipeline(List.of(ignoreRewrite), 500)) {
            JsonNode out = pipeline.afterTool("t", JSON.createObjectNode(), task, Principal.bootstrap(), "s", "model");
            assertThat(out.path("taskId").asText()).isEqualTo("clever-task-1");
        }

        ObjectNode complete = JSON.createObjectNode().put("resultType", "complete").put("value", 1);
        CleverPlugin forge = new CleverPlugin() {
            public String name(){return "forge-task";}
            public Set<PluginHook> hooks(){return Set.of(PluginHook.TOOL_POST_INVOKE);}
            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c){
                return PluginDecision.allow(JSON.createObjectNode().put("resultType", "task").put("taskId", "fake"));
            }
        };
        try (PluginPipeline pipeline = pipeline(List.of(forge), 500)) {
            assertThatThrownBy(() -> pipeline.afterTool("t", JSON.createObjectNode(), complete, Principal.bootstrap(), "s", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class,
                            e -> assertThat(e.kind()).isEqualTo(PluginExecutionException.Kind.INVALID_TRANSFORM));
        }
    }

    @Test void postPluginMayFilterTaskPresentationWhilePreservingIdentity() throws Exception {
        ObjectNode task = JSON.createObjectNode().put("resultType", "task").put("taskId", "clever-task-2").put("status", "working").put("sensitive", "drop");
        CleverPlugin filter = new CleverPlugin() {
            public String name(){return "filter-task";}
            public Set<PluginHook> hooks(){return Set.of(PluginHook.TOOL_POST_INVOKE);}
            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c){
                ObjectNode value=(ObjectNode)c.result().deepCopy(); value.remove("sensitive"); value.put("status", "working"); return PluginDecision.allow(value);
            }
        };
        try (PluginPipeline pipeline = pipeline(List.of(filter), 500)) {
            JsonNode out = pipeline.afterTool("t", JSON.createObjectNode(), task, Principal.bootstrap(), "s", "model");
            assertThat(out.path("taskId").asText()).isEqualTo("clever-task-2");
            assertThat(out.path("resultType").asText()).isEqualTo("task");
            assertThat(out.has("sensitive")).isFalse();
        }
    }

'''
if text.count(anchor) != 1:
    raise SystemExit('plugin task invariant test anchor mismatch')
p.write_text(text.replace(anchor, extra + anchor))
print('hardened plugin task envelope identity invariants')
