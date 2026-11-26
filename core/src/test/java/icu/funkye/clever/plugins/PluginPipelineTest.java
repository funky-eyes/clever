package icu.funkye.clever.plugins;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class PluginPipelineTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void cancelledPluginTaskReturnsPermitOnlyWhenItCannotStillRun() throws Exception {
        var gate = new icu.funkye.clever.execution.BucketConcurrencyGate(1);
        assertThat(gate.tryAcquire()).isTrue();
        var queued = new PluginPipeline.PermitTask<>(() -> "unused", gate);
        assertThat(queued.cancel(false)).isTrue();
        assertThat(gate.tryAcquire()).isTrue();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var finish = new java.util.concurrent.CountDownLatch(1);
        var running = new PluginPipeline.PermitTask<>(
                () -> {
                    entered.countDown();
                    while (true) {
                        try {
                            finish.await();
                            return "done";
                        } catch (InterruptedException ignored) {
                            // Deliberately model a non-cooperative plugin.
                        }
                    }
                },
                gate);
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var runner = executor.submit(running::run);
            assertThat(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(running.cancel(true)).isTrue();
            boolean permittedWhileRunning = gate.tryAcquire();
            finish.countDown();
            runner.get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(permittedWhileRunning).isFalse();
            assertThat(gate.tryAcquire()).isTrue();
        }
    }

    @Test
    void pluginMetricsCountDenialsAndFailOpenErrorsWithoutPluginNames() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        CleverPlugin deny = plugin(
                "private-plugin-name",
                1,
                PluginMode.PERMISSIVE,
                Set.of(PluginHook.TOOL_PRE_INVOKE),
                c -> PluginDecision.deny("private reason"));
        CleverPlugin fail = plugin(
                "private-failing-plugin", 2, PluginMode.ENFORCE_IGNORE_ERROR, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
                    throw new IllegalStateException("private error");
                });
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(deny, fail)),
                new PluginExecutionSettings(Duration.ofSeconds(1)),
                null,
                null,
                metrics)) {
            assertThat(pipeline.beforeTool(
                                    "private-tool",
                                    JSON.createObjectNode().put("x", 1),
                                    Principal.bootstrap(),
                                    "",
                                    "model")
                            .path("x")
                            .intValue())
                    .isEqualTo(1);
        }
        assertThat(metrics.prometheus())
                .contains("clever_plugin_denials_total 1")
                .contains("clever_plugin_failures_total{kind=\"failure\"} 1")
                .contains("clever_plugin_invocation_duration_seconds_count 2")
                .doesNotContain("private-plugin-name", "private-failing-plugin", "private-tool", "private error");
    }

    @Test
    void preTransformsAreDeterministicByPriorityAndInputsAreIsolated() throws Exception {
        List<String> order = new ArrayList<>();
        CleverPlugin late = plugin("late", 20, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), ctx -> {
            order.add("late");
            ObjectNode copy = (ObjectNode) ctx.arguments().deepCopy();
            copy.put("late", copy.path("early").asInt() + 1);
            return PluginDecision.allow(copy);
        });
        CleverPlugin early = plugin("early", 10, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), ctx -> {
            order.add("early");
            ((ObjectNode) ctx.arguments()).put("attemptedMutation", true);
            ObjectNode copy = (ObjectNode) ctx.arguments().deepCopy();
            copy.put("early", 1);
            return PluginDecision.allow(copy);
        });
        ObjectNode original = JSON.createObjectNode().put("x", 1);
        try (PluginPipeline pipeline = pipeline(List.of(late, early), 500)) {
            ObjectNode out = (ObjectNode) pipeline.beforeTool("t", original, Principal.bootstrap(), "s", "model");
            assertThat(order).containsExactly("early", "late");
            assertThat(out.path("early").asInt()).isEqualTo(1);
            assertThat(out.path("late").asInt()).isEqualTo(2);
            assertThat(original.has("attemptedMutation")).isFalse();
        }
    }

    @Test
    void denialReasonIsControlCharacterSanitizedAndBounded() throws Exception {
        String unsafe = "blocked\nwith\tcontrol" + "x".repeat(700);
        CleverPlugin deny = plugin(
                "deny-safe",
                1,
                PluginMode.ENFORCE,
                Set.of(PluginHook.TOOL_PRE_INVOKE),
                c -> PluginDecision.deny(unsafe));
        try (PluginPipeline pipeline = pipeline(List.of(deny), 500)) {
            assertThatThrownBy(
                            () -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, error -> {
                        assertThat(error.getMessage()).doesNotContain("\n", "\t");
                        assertThat(error.getMessage().length()).isLessThanOrEqualTo(512);
                        assertThat(error.getMessage()).startsWith("blocked with control");
                    });
        }
    }

    @Test
    void explicitDenialFailsClosedExceptPermissiveMode() throws Exception {
        CleverPlugin deny = plugin(
                "deny", 1, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> PluginDecision.deny("blocked"));
        try (PluginPipeline pipeline = pipeline(List.of(deny), 500)) {
            assertThatThrownBy(
                            () -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessage("blocked");
        }
        CleverPlugin permissive = plugin(
                "deny",
                1,
                PluginMode.PERMISSIVE,
                Set.of(PluginHook.TOOL_PRE_INVOKE),
                c -> PluginDecision.deny("blocked"));
        try (PluginPipeline pipeline = pipeline(List.of(permissive), 500)) {
            assertThat(pipeline.beforeTool("t", JSON.createObjectNode().put("x", 1), Principal.bootstrap(), "", "model")
                            .path("x")
                            .asInt())
                    .isEqualTo(1);
        }
    }

    @Test
    void enforceTimeoutFailsClosedButIgnoreErrorAndPermissiveContinue() throws Exception {
        for (PluginMode mode : List.of(PluginMode.ENFORCE_IGNORE_ERROR, PluginMode.PERMISSIVE)) {
            CleverPlugin slow = plugin("slow", 1, mode, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
                Thread.sleep(200);
                return PluginDecision.allow(c.arguments());
            });
            try (PluginPipeline pipeline = pipeline(List.of(slow), 20)) {
                assertThat(pipeline.beforeTool(
                                        "t", JSON.createObjectNode().put("x", 1), Principal.bootstrap(), "", "model")
                                .path("x")
                                .asInt())
                        .isEqualTo(1);
            }
        }
        CleverPlugin slow = plugin("slow", 1, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
            Thread.sleep(200);
            return PluginDecision.allow(c.arguments());
        });
        try (PluginPipeline pipeline = pipeline(List.of(slow), 20)) {
            assertThatThrownBy(
                            () -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, e -> assertThat(e.kind())
                            .isEqualTo(PluginExecutionException.Kind.TIMEOUT));
        }
    }

    @Test
    void enforceIgnoreErrorStillEnforcesExplicitDenyButIgnoresExceptions() throws Exception {
        CleverPlugin boom =
                plugin("boom", 1, PluginMode.ENFORCE_IGNORE_ERROR, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
                    throw new IllegalStateException("secret details");
                });
        try (PluginPipeline pipeline = pipeline(List.of(boom), 500)) {
            assertThat(pipeline.beforeTool("t", JSON.createObjectNode().put("x", 1), Principal.bootstrap(), "", "model")
                            .path("x")
                            .asInt())
                    .isEqualTo(1);
        }
        CleverPlugin deny = plugin(
                "deny",
                1,
                PluginMode.ENFORCE_IGNORE_ERROR,
                Set.of(PluginHook.TOOL_PRE_INVOKE),
                c -> PluginDecision.deny("policy denied"));
        try (PluginPipeline pipeline = pipeline(List.of(deny), 500)) {
            assertThatThrownBy(
                            () -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessage("policy denied");
        }
    }

    @Test
    void disabledGlobalOrPluginNeverExecutes() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CleverPlugin disabled = plugin("disabled", 1, PluginMode.DISABLED, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
            calls.incrementAndGet();
            return PluginDecision.allow(c.arguments());
        });
        try (PluginPipeline p = pipeline(List.of(disabled), 500)) {
            p.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model");
        }
        assertThat(calls).hasValue(0);
        PluginRegistry registry = new PluginRegistry(
                false, List.of(plugin("x", 1, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
                    calls.incrementAndGet();
                    return PluginDecision.allow(c.arguments());
                })));
        try (PluginPipeline p = new PluginPipeline(registry, new PluginExecutionSettings(Duration.ofMillis(500)))) {
            p.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model");
        }
        assertThat(calls).hasValue(0);
    }

    @Test
    void nonCooperativeTimedOutPluginCannotCreateUnboundedConcurrentExecutions() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        CleverPlugin stuck = plugin("stuck", 1, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
            while (release.getCount() > 0) {
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    /* deliberately non-cooperative */
                }
            }
            return PluginDecision.allow(c.arguments());
        });
        PluginRegistry registry = new PluginRegistry(true, List.of(stuck));
        try (PluginPipeline pipeline =
                new PluginPipeline(registry, new PluginExecutionSettings(Duration.ofMillis(20), 1))) {
            assertThatThrownBy(
                            () -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, e -> assertThat(e.kind())
                            .isEqualTo(PluginExecutionException.Kind.TIMEOUT));
            long started = System.nanoTime();
            assertThatThrownBy(
                            () -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, e -> assertThat(e.kind())
                            .isEqualTo(PluginExecutionException.Kind.TIMEOUT));
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(100));
            release.countDown();
        } finally {
            release.countDown();
        }
    }

    @Test
    void pluginDeclarationsAreSnapshottedOnceAndNotReevaluatedPerRequest() throws Exception {
        AtomicInteger hookReads = new AtomicInteger();
        CleverPlugin stable = new CleverPlugin() {
            @Override
            public String name() {
                return "stable";
            }

            @Override
            public Set<PluginHook> hooks() {
                hookReads.incrementAndGet();
                return Set.of(PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext c) {
                return PluginDecision.allow(c.arguments());
            }
        };
        PluginRegistry registry = new PluginRegistry(true, List.of(stable));
        assertThat(hookReads).hasValue(1);
        try (PluginPipeline pipeline =
                new PluginPipeline(registry, new PluginExecutionSettings(Duration.ofMillis(100), 2))) {
            pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model");
            pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model");
        }
        assertThat(hookReads).hasValue(1);
    }

    @Test
    void duplicatePluginNamesFailFastBeforeServingTraffic() {
        CleverPlugin a = plugin("Same", 1, PluginMode.ENFORCE, Set.of(), c -> PluginDecision.allow(c.arguments()));
        CleverPlugin b = plugin("same", 200, PluginMode.PERMISSIVE, Set.of(), c -> PluginDecision.allow(c.arguments()));
        assertThatThrownBy(() -> new PluginRegistry(true, List.of(a, b)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate plugin name");
    }

    @Test
    void concurrentRequestsRemainIsolatedAndRespectBulkhead() throws Exception {
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        CleverPlugin plugin =
                plugin("concurrent", 1, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), context -> {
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
        try (PluginPipeline pipeline = new PluginPipeline(
                        new PluginRegistry(true, List.of(plugin)),
                        new PluginExecutionSettings(Duration.ofSeconds(2), 4));
                var callers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<JsonNode>> futures = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                int requestId = i;
                futures.add(callers.submit(() -> pipeline.beforeTool(
                        "t",
                        JSON.createObjectNode().put("requestId", requestId),
                        Principal.bootstrap(),
                        "s",
                        "model")));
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

    @Test
    void samePriorityOrderingIsStableByPluginNameAcrossConcurrentCalls() throws Exception {
        CleverPlugin z = plugin("z-last", 10, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
            ObjectNode copy = (ObjectNode) c.arguments().deepCopy();
            copy.put("order", copy.path("order").asText("") + "z");
            return PluginDecision.allow(copy);
        });
        CleverPlugin a = plugin("a-first", 10, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
            ObjectNode copy = (ObjectNode) c.arguments().deepCopy();
            copy.put("order", copy.path("order").asText("") + "a");
            return PluginDecision.allow(copy);
        });
        try (PluginPipeline pipeline = new PluginPipeline(
                        new PluginRegistry(true, List.of(z, a)),
                        new PluginExecutionSettings(Duration.ofSeconds(1), 8));
                var callers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<JsonNode>> futures = new ArrayList<>();
            for (int i = 0; i < 32; i++)
                futures.add(callers.submit(
                        () -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "s", "model")));
            for (var future : futures)
                assertThat(future.get().path("order").asText()).isEqualTo("az");
        }
    }

    @Test
    void wholeHookStageHasAbsoluteBudgetAcrossMultiplePlugins() throws Exception {
        AtomicInteger completed = new AtomicInteger();
        CleverPlugin first =
                plugin("first-slow", 1, PluginMode.ENFORCE_IGNORE_ERROR, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
                    Thread.sleep(45);
                    completed.incrementAndGet();
                    return PluginDecision.allow(c.arguments());
                });
        CleverPlugin second = plugin("second-slow", 2, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
            Thread.sleep(45);
            completed.incrementAndGet();
            return PluginDecision.allow(c.arguments());
        });
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(first, second)),
                new PluginExecutionSettings(Duration.ofMillis(100), Duration.ofMillis(60), 2))) {
            long started = System.nanoTime();
            assertThatThrownBy(() ->
                            pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "s", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, e -> assertThat(e.kind())
                            .isEqualTo(PluginExecutionException.Kind.TIMEOUT));
            Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
            assertThat(elapsed).isLessThan(Duration.ofMillis(160));
            assertThat(completed.get()).isLessThanOrEqualTo(1);
        }
    }

    @Test
    void ignoredStageTimeoutNeverExecutesLaterPluginAfterBudgetIsExhausted() throws Exception {
        AtomicInteger laterCalls = new AtomicInteger();
        CleverPlugin first =
                plugin("first", 1, PluginMode.ENFORCE_IGNORE_ERROR, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
                    Thread.sleep(100);
                    return PluginDecision.allow(c.arguments());
                });
        CleverPlugin later =
                plugin("later", 2, PluginMode.ENFORCE_IGNORE_ERROR, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
                    laterCalls.incrementAndGet();
                    return PluginDecision.allow(c.arguments());
                });
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(first, later)),
                new PluginExecutionSettings(Duration.ofMillis(200), Duration.ofMillis(25), 2))) {
            JsonNode out =
                    pipeline.beforeTool("t", JSON.createObjectNode().put("x", 1), Principal.bootstrap(), "s", "model");
            assertThat(out.path("x").asInt()).isEqualTo(1);
            assertThat(laterCalls).hasValue(0);
        }
    }

    @Test
    void postPluginsCannotForgeOrRewriteCleverTaskIdentity() throws Exception {
        ObjectNode task = JSON.createObjectNode()
                .put("resultType", "task")
                .put("taskId", "clever-task-1")
                .put("status", "working");
        CleverPlugin rewrite = new CleverPlugin() {
            public String name() {
                return "rewrite-task";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_POST_INVOKE);
            }

            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c) {
                ObjectNode value = (ObjectNode) c.result().deepCopy();
                value.put("taskId", "forged");
                return PluginDecision.allow(value);
            }
        };
        try (PluginPipeline pipeline = pipeline(List.of(rewrite), 500)) {
            assertThatThrownBy(() ->
                            pipeline.afterTool("t", JSON.createObjectNode(), task, Principal.bootstrap(), "s", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, e -> assertThat(e.kind())
                            .isEqualTo(PluginExecutionException.Kind.INVALID_TRANSFORM));
        }

        CleverPlugin rewriteState = new CleverPlugin() {
            public String name() {
                return "rewrite-task-state";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_POST_INVOKE);
            }

            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c) {
                ObjectNode value = (ObjectNode) c.result().deepCopy();
                value.put("status", "cancelled");
                return PluginDecision.allow(value);
            }
        };
        try (PluginPipeline pipeline = pipeline(List.of(rewriteState), 500)) {
            assertThatThrownBy(() ->
                            pipeline.afterTool("t", JSON.createObjectNode(), task, Principal.bootstrap(), "s", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, e -> assertThat(e.kind())
                            .isEqualTo(PluginExecutionException.Kind.INVALID_TRANSFORM));
        }

        CleverPlugin rewriteTtl = new CleverPlugin() {
            public String name() {
                return "rewrite-task-ttl";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_POST_INVOKE);
            }

            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c) {
                ObjectNode value = (ObjectNode) c.result().deepCopy();
                value.put("ttlMs", 1);
                return PluginDecision.allow(value);
            }
        };
        try (PluginPipeline pipeline = pipeline(List.of(rewriteTtl), 500)) {
            assertThatThrownBy(() ->
                            pipeline.afterTool("t", JSON.createObjectNode(), task, Principal.bootstrap(), "s", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, e -> assertThat(e.kind())
                            .isEqualTo(PluginExecutionException.Kind.INVALID_TRANSFORM));
        }

        CleverPlugin ignoreRewrite = new CleverPlugin() {
            public String name() {
                return "ignore-rewrite";
            }

            public PluginMode mode() {
                return PluginMode.ENFORCE_IGNORE_ERROR;
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_POST_INVOKE);
            }

            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c) {
                ObjectNode value = (ObjectNode) c.result().deepCopy();
                value.put("taskId", "forged");
                return PluginDecision.allow(value);
            }
        };
        try (PluginPipeline pipeline = pipeline(List.of(ignoreRewrite), 500)) {
            JsonNode out = pipeline.afterTool("t", JSON.createObjectNode(), task, Principal.bootstrap(), "s", "model");
            assertThat(out.path("taskId").asText()).isEqualTo("clever-task-1");
        }

        ObjectNode complete =
                JSON.createObjectNode().put("resultType", "complete").put("value", 1);
        CleverPlugin forge = new CleverPlugin() {
            public String name() {
                return "forge-task";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_POST_INVOKE);
            }

            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c) {
                return PluginDecision.allow(
                        JSON.createObjectNode().put("resultType", "task").put("taskId", "fake"));
            }
        };
        try (PluginPipeline pipeline = pipeline(List.of(forge), 500)) {
            assertThatThrownBy(() -> pipeline.afterTool(
                            "t", JSON.createObjectNode(), complete, Principal.bootstrap(), "s", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, e -> assertThat(e.kind())
                            .isEqualTo(PluginExecutionException.Kind.INVALID_TRANSFORM));
        }
    }

    @Test
    void postPluginCannotReplaceTaskTypeWithContainer() throws Exception {
        ObjectNode task = JSON.createObjectNode().put("resultType", "task").put("taskId", "task-1");
        for (JsonNode invalid : List.of(JSON.createObjectNode(), JSON.createArrayNode())) {
            CleverPlugin rewrite = new CleverPlugin() {
                public String name() {
                    return "invalid-task-type";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_POST_INVOKE);
                }

                public PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
                    ObjectNode value = (ObjectNode) context.result().deepCopy();
                    value.set("resultType", invalid);
                    return PluginDecision.allow(value);
                }
            };
            try (PluginPipeline pipeline = pipeline(List.of(rewrite), 500)) {
                assertThatThrownBy(() -> pipeline.afterTool(
                                "t", JSON.createObjectNode(), task, Principal.bootstrap(), "s", "model"))
                        .isInstanceOfSatisfying(PluginExecutionException.class, error -> assertThat(error.kind())
                                .isEqualTo(PluginExecutionException.Kind.INVALID_TRANSFORM));
            }
        }
    }

    @Test
    void postPluginMayFilterTaskPresentationWhilePreservingIdentity() throws Exception {
        ObjectNode task = JSON.createObjectNode()
                .put("resultType", "task")
                .put("taskId", "clever-task-2")
                .put("status", "working")
                .put("sensitive", "drop");
        CleverPlugin filter = new CleverPlugin() {
            public String name() {
                return "filter-task";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_POST_INVOKE);
            }

            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c) {
                ObjectNode value = (ObjectNode) c.result().deepCopy();
                value.remove("sensitive");
                value.put("status", "working");
                return PluginDecision.allow(value);
            }
        };
        try (PluginPipeline pipeline = pipeline(List.of(filter), 500)) {
            JsonNode out = pipeline.afterTool("t", JSON.createObjectNode(), task, Principal.bootstrap(), "s", "model");
            assertThat(out.path("taskId").asText()).isEqualTo("clever-task-2");
            assertThat(out.path("resultType").asText()).isEqualTo("task");
            assertThat(out.has("sensitive")).isFalse();
        }
    }

    @Test
    void postTransformChainsOnDeepCopies() throws Exception {
        CleverPlugin post = new CleverPlugin() {
            public String name() {
                return "post";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_POST_INVOKE);
            }

            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c) {
                ObjectNode v = (ObjectNode) c.result().deepCopy();
                v.put("filtered", true);
                return PluginDecision.allow(v);
            }
        };
        ObjectNode result = JSON.createObjectNode().put("raw", 1);
        try (PluginPipeline p = pipeline(List.of(post), 500)) {
            assertThat(p.afterTool("t", JSON.createObjectNode(), result, Principal.bootstrap(), "s", "app")
                            .path("filtered")
                            .asBoolean())
                    .isTrue();
            assertThat(result.has("filtered")).isFalse();
        }
    }

    private static PluginPipeline pipeline(List<CleverPlugin> plugins, long timeoutMs) {
        return new PluginPipeline(
                new PluginRegistry(true, plugins), new PluginExecutionSettings(Duration.ofMillis(timeoutMs)));
    }

    private interface Pre {
        PluginDecision apply(ToolPreInvokeContext c) throws Exception;
    }

    private static CleverPlugin plugin(String name, int priority, PluginMode mode, Set<PluginHook> hooks, Pre fn) {
        return new CleverPlugin() {
            public String name() {
                return name;
            }

            public int priority() {
                return priority;
            }

            public PluginMode mode() {
                return mode;
            }

            public Set<PluginHook> hooks() {
                return hooks;
            }

            public PluginDecision onToolPreInvoke(ToolPreInvokeContext c) {
                try {
                    return fn.apply(c);
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };
    }
}
