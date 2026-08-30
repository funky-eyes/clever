from pathlib import Path

p=Path('core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java')
text=p.read_text()
old='''        if (failure == null) LOG.warn("Plugin {} {} at hook execution", runtime.name(), kind.name().toLowerCase(java.util.Locale.ROOT));
        else LOG.warn("Plugin {} {} at hook execution", runtime.name(), kind.name().toLowerCase(java.util.Locale.ROOT), failure);
'''
new='''        if (failure == null) {
            LOG.warn("Plugin {} {} at hook execution", runtime.name(), kind.name().toLowerCase(java.util.Locale.ROOT));
        } else {
            // Never log plugin exception messages or stack traces here: plugins may handle credentials or PII.
            LOG.warn("Plugin {} {} at hook execution; causeType={}", runtime.name(),
                    kind.name().toLowerCase(java.util.Locale.ROOT), failure.getClass().getName());
        }
'''
if text.count(old)!=1: raise SystemExit('plugin failure logging anchor mismatch')
p.write_text(text.replace(old,new))

# Validate denial-reason output sanitization without relying on logging internals.
p=Path('core/src/test/java/icu/funkye/clever/plugins/PluginPipelineTest.java')
text=p.read_text()
anchor='''    @Test void explicitDenialFailsClosedExceptPermissiveMode() throws Exception {
'''
extra='''    @Test void denialReasonIsControlCharacterSanitizedAndBounded() throws Exception {
        String unsafe = "blocked\\nwith\\tcontrol" + "x".repeat(700);
        CleverPlugin deny = plugin("deny-safe", 1, PluginMode.ENFORCE,
                Set.of(PluginHook.TOOL_PRE_INVOKE), c -> PluginDecision.deny(unsafe));
        try (PluginPipeline pipeline = pipeline(List.of(deny), 500)) {
            assertThatThrownBy(() -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, error -> {
                        assertThat(error.getMessage()).doesNotContain("\\n", "\\t");
                        assertThat(error.getMessage().length()).isLessThanOrEqualTo(512);
                        assertThat(error.getMessage()).startsWith("blocked with control");
                    });
        }
    }

'''
if text.count(anchor)!=1: raise SystemExit('explicit denial test anchor mismatch')
p.write_text(text.replace(anchor,extra+anchor))
print('hardened plugin failure log safety and denial sanitization regression')
