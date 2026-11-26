package icu.funkye.clever.plugins;

import icu.funkye.clever.auth.Principal;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolPreviewSafePluginTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void previewRequiresBothDedicatedHookAndTrustedMarkerAndNeverCallsInvocationHooks() throws Exception {
        AtomicInteger unsafeCalls = new AtomicInteger();
        CleverPlugin spoof = new CleverPlugin() {
            @Override
            public String name() {
                return "spoof";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PREVIEW, PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                unsafeCalls.incrementAndGet();
                throw new AssertionError("Live pre-invoke executed during preview");
            }
        };
        ToolPreviewSafePlugin safe = new ToolPreviewSafePlugin() {
            @Override
            public String name() {
                return "safe";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PREVIEW, PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                unsafeCalls.incrementAndGet();
                throw new AssertionError("Live pre-invoke executed during preview");
            }

            @Override
            public PluginDecision onToolPreview(ToolPreInvokeContext context) {
                assertThat(context.serverId()).isEqualTo("server-1");
                assertThat(context.audience()).isEqualTo("model");
                ObjectNode changed = (ObjectNode) context.arguments().deepCopy();
                changed.put("id", changed.path("id").asInt() + 1);
                return PluginDecision.allow(changed);
            }
        };
        PluginRegistry registry = new PluginRegistry(true, List.of(spoof, safe));
        assertThat(registry.supportsToolBinding("spoof")).isTrue(); // ordinary Tool hook only
        assertThat(registry.supportsToolBinding("safe")).isTrue();
        try (PluginPipeline pipeline = pipeline(registry, 500)) {
            ObjectNode input = JSON.createObjectNode().put("id", 2);
            PluginPipeline.ToolPreviewResult result =
                    pipeline.previewTool("tool-a", input, Principal.bootstrap(), "server-1", "model", null);
            assertThat(result.arguments().path("id").asInt()).isEqualTo(3);
            assertThat(result.preHooksRun()).containsExactly("safe");
            assertThat(result.skippedLiveHooks()).containsExactlyInAnyOrder("safe", "spoof");
            assertThat(input.path("id").asInt()).isEqualTo(2);
            assertThat(unsafeCalls).hasValue(0);
        }
        assertThat(PluginHook.parse("tool_preview")).isEqualTo(PluginHook.TOOL_PREVIEW);
    }

    @Test
    void previewWarningsRespectDisabledAndEnabledTeamToolPolicyBindingsWithoutExecution() throws Exception {
        AtomicInteger unsafeCalls = new AtomicInteger();
        CleverPlugin global = new CleverPlugin() {
            @Override
            public String name() {
                return "global-pre";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                unsafeCalls.incrementAndGet();
                throw new AssertionError("Preview called live global pre-invoke");
            }
        };
        CleverPlugin teamBound = new CleverPlugin() {
            @Override
            public String name() {
                return "team-pre";
            }

            @Override
            public PluginMode mode() {
                return PluginMode.DISABLED;
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                unsafeCalls.incrementAndGet();
                throw new AssertionError("Preview called live bound pre-invoke");
            }
        };
        ToolPluginBindingStore.Binding disableGlobal = new ToolPluginBindingStore.Binding(
                "skip-global",
                "tenant-a",
                "tool-a",
                "global-pre",
                PluginMode.DISABLED,
                10,
                "{}",
                null,
                1L,
                "admin",
                1L,
                "admin",
                1L);
        ToolPluginBindingStore.Binding enableTeam = new ToolPluginBindingStore.Binding(
                "enable-team",
                "tenant-a",
                "tool-a",
                "team-pre",
                PluginMode.ENFORCE,
                20,
                "{}",
                null,
                1L,
                "admin",
                1L,
                "admin",
                1L);
        AtomicInteger bindingReads = new AtomicInteger();
        ToolPluginBindingStore store = (ToolPluginBindingStore) Proxy.newProxyInstance(
                ToolPluginBindingStore.class.getClassLoader(),
                new Class<?>[] {ToolPluginBindingStore.class},
                (proxy, method, args) -> {
                    if ("resolve".equals(method.getName())) {
                        bindingReads.incrementAndGet();
                        return ((Set<?>) args[0]).contains("tenant-a") && "tool-a".equals(args[1])
                                ? List.of(disableGlobal, enableTeam)
                                : List.of();
                    }
                    throw new AssertionError("Preview attempted to mutate policy bindings");
                });
        try (PluginPipeline policy = new PluginPipeline(
                new PluginRegistry(true, List.of(global, teamBound)),
                new PluginExecutionSettings(Duration.ofMillis(400), 2),
                store)) {
            JsonNode originalArgs = JSON.createObjectNode().put("id", 9);
            PluginPipeline.ToolPreviewResult team =
                    policy.previewTool("tool-a", originalArgs, Principal.bootstrap(), "server-a", "model", "tenant-a");
            assertThat(team.skippedLiveHooks()).containsExactly("team-pre");
            assertThat(team.preHooksRun()).isEmpty();
            assertThat(team.arguments().path("id").asInt()).isEqualTo(9);

            PluginPipeline.ToolPreviewResult otherTeam =
                    policy.previewTool("tool-a", originalArgs, Principal.bootstrap(), "server-b", "model", "tenant-b");
            assertThat(otherTeam.skippedLiveHooks()).containsExactly("global-pre");

            PluginPipeline.ToolPreviewResult otherTool =
                    policy.previewTool("tool-b", originalArgs, Principal.bootstrap(), "server-a", "model", "tenant-a");
            assertThat(otherTool.skippedLiveHooks()).containsExactly("global-pre");
            assertThat(bindingReads.get()).isGreaterThan(0);
            assertThat(unsafeCalls).hasValue(0);
        }
    }

    @Test
    void previewBindingsSupplyTrustedConfigAndTeamScopeWithNoLiveHook() throws Exception {
        AtomicInteger normalCalls = new AtomicInteger();
        ToolPreviewSafePlugin bound = new ToolPreviewSafePlugin() {
            @Override
            public String name() {
                return "bound-preview";
            }

            @Override
            public PluginMode mode() {
                return PluginMode.DISABLED;
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PREVIEW);
            }

            @Override
            public PluginDecision onToolPreview(ToolPreInvokeContext context) {
                throw new AssertionError("Bound plugin must receive its policy config");
            }

            @Override
            public PluginDecision onToolPreview(ToolPreInvokeContext context, JsonNode config) {
                assertThat(context.activeTeamId()).isEqualTo("tenant-a");
                assertThat(context.serverId()).isEqualTo("server-a");
                normalCalls.incrementAndGet();
                ObjectNode changed = (ObjectNode) context.arguments().deepCopy();
                changed.put(
                        "id",
                        changed.path("id").asInt() + config.path("increment").asInt());
                return PluginDecision.allow(changed);
            }
        };
        ToolPluginBindingStore.Binding record = new ToolPluginBindingStore.Binding(
                "binding-1",
                "tenant-a",
                "tool-a",
                "bound-preview",
                PluginMode.ENFORCE,
                12,
                "{\"increment\":4}",
                null,
                1L,
                "admin",
                1L,
                "admin",
                0L);
        ToolPluginBindingStore store = (ToolPluginBindingStore) Proxy.newProxyInstance(
                ToolPluginBindingStore.class.getClassLoader(),
                new Class<?>[] {ToolPluginBindingStore.class},
                (proxy, method, args) -> {
                    if ("resolve".equals(method.getName())) {
                        return ((Set<?>) args[0]).contains("tenant-a") && "tool-a".equals(args[1])
                                ? List.of(record)
                                : List.of();
                    }
                    throw new AssertionError("Preview cannot mutate Tool binding store");
                });
        PluginRegistry registry = new PluginRegistry(true, List.of(bound));
        assertThat(registry.supportsToolBinding("bound-preview")).isTrue();
        try (PluginPipeline pipeline = new PluginPipeline(
                registry, new PluginExecutionSettings(Duration.ofMillis(500), Duration.ofMillis(700), 4), store)) {
            PluginPipeline.ToolPreviewResult result = pipeline.previewTool(
                    "tool-a",
                    JSON.createObjectNode().put("id", 1),
                    Principal.bootstrap(),
                    "server-a",
                    "model",
                    "tenant-a");
            assertThat(result.arguments().path("id").asInt()).isEqualTo(5);
            assertThat(result.preHooksRun()).containsExactly("bound-preview");
            assertThat(normalCalls).hasValue(1);
        }
    }

    @Test
    void enforcingPreviewDenialsInvalidTransformsAndTimeoutsFailClosed() throws Exception {
        ToolPreviewSafePlugin denied =
                plugin("denied", PluginMode.ENFORCE, context -> PluginDecision.deny("do-not-disclose-details"));
        try (PluginPipeline pipeline = pipeline(new PluginRegistry(true, List.of(denied)), 500)) {
            assertThatThrownBy(() -> pipeline.previewTool(
                            "tool-a", JSON.createObjectNode(), Principal.bootstrap(), "", "model", null))
                    .isInstanceOfSatisfying(PluginExecutionException.class, error -> {
                        assertThat(error.kind()).isEqualTo(PluginExecutionException.Kind.DENIED);
                        assertThat(error.getMessage()).doesNotContain("do-not-disclose-details");
                    });
        }
        ToolPreviewSafePlugin invalid =
                plugin("invalid", PluginMode.ENFORCE, context -> PluginDecision.allow(JSON.createArrayNode()));
        try (PluginPipeline pipeline = pipeline(new PluginRegistry(true, List.of(invalid)), 500)) {
            assertThatThrownBy(() -> pipeline.previewTool(
                            "tool-a", JSON.createObjectNode(), Principal.bootstrap(), "", "model", null))
                    .isInstanceOfSatisfying(PluginExecutionException.class, error -> assertThat(error.kind())
                            .isEqualTo(PluginExecutionException.Kind.INVALID_TRANSFORM));
        }
        ToolPreviewSafePlugin timeout = plugin("timeout", PluginMode.ENFORCE, context -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return PluginDecision.allow(context.arguments());
        });
        try (PluginPipeline pipeline = pipeline(new PluginRegistry(true, List.of(timeout)), 20)) {
            assertThatThrownBy(() -> pipeline.previewTool(
                            "tool-a", JSON.createObjectNode(), Principal.bootstrap(), "", "model", null))
                    .isInstanceOfSatisfying(PluginExecutionException.class, error -> assertThat(error.kind())
                            .isEqualTo(PluginExecutionException.Kind.TIMEOUT));
        }
    }

    @Test
    void previewRejectsOversizedTransformBeforeFurtherCopiesEvenForPermissivePlugins() throws Exception {
        ToolPreviewSafePlugin overBudget = plugin(
                "too-large",
                PluginMode.PERMISSIVE,
                context -> PluginDecision.allow(JSON.createObjectNode()
                        .put("secret-data", "x".repeat(ToolPreviewOutputBudget.MAX_RESPONSE_BYTES + 1))));
        try (PluginPipeline policy = pipeline(new PluginRegistry(true, List.of(overBudget)), 500)) {
            assertThatThrownBy(() -> policy.previewTool(
                            "tool-a", JSON.createObjectNode().put("id", 3), Principal.bootstrap(), null, "model", null))
                    .isInstanceOf(ToolPreviewOutputBudget.Exceeded.class);
        }
    }

    @Test
    void previewOnlySafeMetadataOverloadPreservesLegacyPluginBehavior() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Map<String, String>> captured =
                new java.util.concurrent.atomic.AtomicReference<>();
        ToolPreviewSafePlugin inspect = new ToolPreviewSafePlugin() {
            @Override
            public String name() {
                return "inspect-preview-headers";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PREVIEW);
            }

            @Override
            public PluginDecision onToolPreview(ToolPreInvokeContext context) {
                throw new AssertionError("Expected preview metadata-aware callback");
            }

            @Override
            public PluginDecision onToolPreview(
                    ToolPreInvokeContext context, JsonNode config, Map<String, String> headers) {
                captured.set(headers);
                return PluginDecision.allow(context.arguments());
            }
        };
        try (PluginPipeline pipeline = pipeline(new PluginRegistry(true, List.of(inspect)), 500)) {
            pipeline.previewTool(
                    "tool-a",
                    JSON.createObjectNode(),
                    Principal.bootstrap(),
                    "server-1",
                    "model",
                    "team-a",
                    Map.of(
                            "x-request-id",
                            "request-123",
                            "authorization",
                            "Bearer secret",
                            "x-custom-tenant",
                            "tenant-a"));
            assertThat(captured.get())
                    .hasSize(2)
                    .containsEntry("x-request-id", "request-123")
                    .containsEntry("x-custom-tenant", "tenant-a");
            assertThat(captured.get()).doesNotContainKeys("authorization");
            pipeline.previewTool(
                    "tool-a", JSON.createObjectNode(), Principal.bootstrap(), "server-1", "model", "team-a");
            assertThat(captured.get()).isEmpty();
        }
    }

    @Test
    void permissiveDenialAndDisabledPluginDoNotWeakenPreview() throws Exception {
        ToolPreviewSafePlugin permissive =
                plugin("perm", PluginMode.PERMISSIVE, context -> PluginDecision.deny("not-enforced"));
        ToolPreviewSafePlugin disabled = plugin("disabled", PluginMode.DISABLED, context -> {
            throw new AssertionError("disabled preview hook ran");
        });
        try (PluginPipeline pipeline = pipeline(new PluginRegistry(true, List.of(permissive, disabled)), 500)) {
            PluginPipeline.ToolPreviewResult result = pipeline.previewTool(
                    "tool-a", JSON.createObjectNode().put("id", 2), Principal.bootstrap(), null, "model", null);
            assertThat(result.arguments().path("id").asInt()).isEqualTo(2);
            assertThat(result.preHooksRun()).containsExactly("perm");
        }
        try (PluginPipeline pipeline = pipeline(new PluginRegistry(false, List.of(permissive)), 500)) {
            assertThat(pipeline.previewTool(
                                    "tool-a", JSON.createObjectNode(), Principal.bootstrap(), null, "model", null)
                            .preHooksRun())
                    .isEmpty();
        }
    }

    private static ToolPreviewSafePlugin plugin(
            String name, PluginMode mode, java.util.function.Function<ToolPreInvokeContext, PluginDecision> action) {
        return new ToolPreviewSafePlugin() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public PluginMode mode() {
                return mode;
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PREVIEW);
            }

            @Override
            public PluginDecision onToolPreview(ToolPreInvokeContext context) {
                return action.apply(context);
            }
        };
    }

    private static PluginPipeline pipeline(PluginRegistry registry, long timeoutMillis) {
        return new PluginPipeline(
                registry,
                new PluginExecutionSettings(
                        Duration.ofMillis(timeoutMillis), Duration.ofMillis(timeoutMillis + 100), 4));
    }
}
