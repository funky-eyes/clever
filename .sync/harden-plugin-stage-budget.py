from pathlib import Path

settings = Path('core/src/main/java/icu/funkye/clever/plugins/PluginExecutionSettings.java')
settings.write_text('''package icu.funkye.clever.plugins;\n\nimport java.time.Duration;\n\npublic record PluginExecutionSettings(Duration timeout, Duration stageTimeout, int maxConcurrent) {\n    public PluginExecutionSettings {\n        validateDuration(timeout, "plugin timeout", Duration.ofSeconds(30));\n        validateDuration(stageTimeout, "plugin stage timeout", Duration.ofSeconds(60));\n        if (maxConcurrent <= 0 || maxConcurrent > 4096) {\n            throw new IllegalArgumentException("plugin max concurrency must be between 1 and 4096");\n        }\n    }\n\n    /** Backward-compatible constructor: the whole hook stage is bounded by the prior per-plugin timeout. */\n    public PluginExecutionSettings(Duration timeout, int maxConcurrent) { this(timeout, timeout, maxConcurrent); }\n    public PluginExecutionSettings(Duration timeout) { this(timeout, timeout, 64); }\n\n    public static PluginExecutionSettings fromSystem() {\n        String rawTimeout = System.getenv("CLEVER_PLUGIN_TIMEOUT_MS");\n        long millis = rawTimeout == null || rawTimeout.isBlank() ? 5000L : Long.parseLong(rawTimeout.trim());\n        String rawStage = System.getenv("CLEVER_PLUGIN_STAGE_TIMEOUT_MS");\n        long stageMillis = rawStage == null || rawStage.isBlank() ? millis : Long.parseLong(rawStage.trim());\n        String rawConcurrent = System.getenv("CLEVER_PLUGIN_MAX_CONCURRENT");\n        int maxConcurrent = rawConcurrent == null || rawConcurrent.isBlank() ? 64 : Integer.parseInt(rawConcurrent.trim());\n        return new PluginExecutionSettings(Duration.ofMillis(millis), Duration.ofMillis(stageMillis), maxConcurrent);\n    }\n\n    private static void validateDuration(Duration value, String name, Duration maximum) {\n        if (value == null || value.isZero() || value.isNegative() || value.compareTo(maximum) > 0) {\n            throw new IllegalArgumentException(name + " must be > 0 and <= " + maximum.toSeconds() + " seconds");\n        }\n    }\n}\n''')

pipeline = Path('core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java')
s = pipeline.read_text()
s = s.replace('''    private final Duration timeout;\n    private final ExecutorService executor;''','''    private final Duration timeout;\n    private final Duration stageTimeout;\n    private final ExecutorService executor;''')
s = s.replace('''        this.timeout = resolved.timeout();\n        this.executor = registry.globallyEnabled()''','''        this.timeout = resolved.timeout();\n        this.stageTimeout = resolved.stageTimeout();\n        this.executor = registry.globallyEnabled()''')
s = s.replace('''        if (executor == null) return current;\n        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.TOOL_PRE_INVOKE)) {''','''        if (executor == null) return current;\n        long stageDeadline = deadlineAfter(stageTimeout);\n        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.TOOL_PRE_INVOKE)) {''',1)
s = s.replace('''            PluginDecision decision = invoke(runtime, () -> runtime.plugin().onToolPreInvoke(context));''','''            PluginDecision decision = invoke(runtime, stageDeadline, () -> runtime.plugin().onToolPreInvoke(context));''',1)
# second hook stage
old='''        TaskEnvelope taskEnvelope = TaskEnvelope.capture(current);\n        if (executor == null) return current;\n        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.TOOL_POST_INVOKE)) {'''
new='''        TaskEnvelope taskEnvelope = TaskEnvelope.capture(current);\n        if (executor == null) return current;\n        long stageDeadline = deadlineAfter(stageTimeout);\n        for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.TOOL_POST_INVOKE)) {'''
if old not in s: raise SystemExit('post stage anchor missing')
s=s.replace(old,new,1)
s=s.replace('''            PluginDecision decision = invoke(runtime, () -> runtime.plugin().onToolPostInvoke(context));''','''            PluginDecision decision = invoke(runtime, stageDeadline, () -> runtime.plugin().onToolPostInvoke(context));''',1)
old='''    private PluginDecision invoke(PluginRegistry.RuntimePlugin runtime, Callable<PluginDecision> call)\n            throws PluginExecutionException {\n        long deadline = System.nanoTime() + timeout.toNanos();\n        boolean acquired;\n        try {\n            acquired = permits.tryAcquire(timeout.toNanos(), TimeUnit.NANOSECONDS);'''
new='''    private PluginDecision invoke(PluginRegistry.RuntimePlugin runtime, long stageDeadline, Callable<PluginDecision> call)\n            throws PluginExecutionException {\n        long now = System.nanoTime();\n        long stageRemaining = remainingNanos(stageDeadline, now);\n        if (stageRemaining <= 0) {\n            return handleFailure(runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin stage timed out", null);\n        }\n        long perPluginDeadline = saturatedAdd(now, timeout.toNanos());\n        long deadline = Math.min(perPluginDeadline, stageDeadline);\n        long permitBudget = remainingNanos(deadline, System.nanoTime());\n        if (permitBudget <= 0) {\n            return handleFailure(runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin policy timed out", null);\n        }\n        boolean acquired;\n        try {\n            acquired = permits.tryAcquire(permitBudget, TimeUnit.NANOSECONDS);'''
if old not in s: raise SystemExit('invoke anchor missing')
s=s.replace(old,new,1)
# insert helpers before requireObject
anchor='''    private static JsonNode requireObject(JsonNode node, String label) {'''
helpers='''    private static long deadlineAfter(Duration duration) {\n        return saturatedAdd(System.nanoTime(), duration.toNanos());\n    }\n\n    private static long saturatedAdd(long base, long delta) {\n        if (delta > 0 && base > Long.MAX_VALUE - delta) return Long.MAX_VALUE;\n        return base + delta;\n    }\n\n    private static long remainingNanos(long deadline, long now) {\n        return deadline <= now ? 0L : deadline - now;\n    }\n\n'''
if anchor not in s: raise SystemExit('helper anchor missing')
s=s.replace(anchor,helpers+anchor,1)
pipeline.write_text(s)

test = Path('core/src/test/java/icu/funkye/clever/plugins/PluginPipelineTest.java')
t = test.read_text()
anchor='''    @Test void postPluginsCannotForgeOrRewriteCleverTaskIdentity() throws Exception {'''
case=r'''    @Test void wholeHookStageHasAbsoluteBudgetAcrossMultiplePlugins() throws Exception {
        AtomicInteger completed = new AtomicInteger();
        CleverPlugin first = plugin("first-slow", 1, PluginMode.ENFORCE_IGNORE_ERROR,
                Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
                    Thread.sleep(45); completed.incrementAndGet(); return PluginDecision.allow(c.arguments());
                });
        CleverPlugin second = plugin("second-slow", 2, PluginMode.ENFORCE,
                Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
                    Thread.sleep(45); completed.incrementAndGet(); return PluginDecision.allow(c.arguments());
                });
        try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, List.of(first, second)),
                new PluginExecutionSettings(Duration.ofMillis(100), Duration.ofMillis(60), 2))) {
            long started = System.nanoTime();
            assertThatThrownBy(() -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "s", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class,
                            e -> assertThat(e.kind()).isEqualTo(PluginExecutionException.Kind.TIMEOUT));
            Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
            assertThat(elapsed).isLessThan(Duration.ofMillis(160));
            assertThat(completed.get()).isLessThanOrEqualTo(1);
        }
    }

    @Test void ignoredStageTimeoutNeverExecutesLaterPluginAfterBudgetIsExhausted() throws Exception {
        AtomicInteger laterCalls = new AtomicInteger();
        CleverPlugin first = plugin("first", 1, PluginMode.ENFORCE_IGNORE_ERROR,
                Set.of(PluginHook.TOOL_PRE_INVOKE), c -> { Thread.sleep(100); return PluginDecision.allow(c.arguments()); });
        CleverPlugin later = plugin("later", 2, PluginMode.ENFORCE_IGNORE_ERROR,
                Set.of(PluginHook.TOOL_PRE_INVOKE), c -> { laterCalls.incrementAndGet(); return PluginDecision.allow(c.arguments()); });
        try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, List.of(first, later)),
                new PluginExecutionSettings(Duration.ofMillis(200), Duration.ofMillis(25), 2))) {
            JsonNode out = pipeline.beforeTool("t", JSON.createObjectNode().put("x", 1), Principal.bootstrap(), "s", "model");
            assertThat(out.path("x").asInt()).isEqualTo(1);
            assertThat(laterCalls).hasValue(0);
        }
    }

'''
if anchor not in t: raise SystemExit('test anchor missing')
t=t.replace(anchor,case+anchor,1)
test.write_text(t)
print('hardened plugin stage deadline budget')
