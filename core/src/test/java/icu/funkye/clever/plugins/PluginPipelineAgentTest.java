package icu.funkye.clever.plugins;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PluginPipelineAgentTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void preTransformsParametersAndHeadersAndEnforceDenyStopsStage() throws Exception {
        CleverPlugin transform = new CleverPlugin() {
            public String name() {
                return "agent-transform";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.AGENT_PRE_INVOKE);
            }

            public PluginDecision onAgentPreInvoke(AgentPreInvokeContext c) {
                ObjectNode p = c.mutablePayload();
                ((ObjectNode) p.get("parameters")).put("query", "safe");
                ((ObjectNode) p.get("headers")).remove("x-drop");
                ((ObjectNode) p.get("headers")).put("x-keep", "plugin");
                return PluginDecision.allow(p);
            }
        };
        try (PluginPipeline p = pipeline(transform)) {
            AgentInvocationInput out = p.beforeAgent(
                    "a1",
                    JSON.createObjectNode().put("query", "client"),
                    JSON.createObjectNode().put("x-drop", "secret").put("x-keep", "client"),
                    null,
                    "s",
                    "model");
            assertThat(out.parameters().path("query").asText()).isEqualTo("safe");
            assertThat(out.headers().has("x-drop")).isFalse();
            assertThat(out.headers().path("x-keep").asText()).isEqualTo("plugin");
        }

        CleverPlugin deny = new CleverPlugin() {
            public String name() {
                return "deny";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.AGENT_PRE_INVOKE);
            }

            public PluginDecision onAgentPreInvoke(AgentPreInvokeContext c) {
                return PluginDecision.deny("agent blocked");
            }
        };
        try (PluginPipeline p = pipeline(deny)) {
            assertThatThrownBy(() ->
                            p.beforeAgent("a1", JSON.createObjectNode(), JSON.createObjectNode(), null, "s", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, e -> assertThat(e.kind())
                            .isEqualTo(PluginExecutionException.Kind.DENIED));
        }
    }

    @Test
    void agentPreHooksMayInspectAndTransformPositionalParamsWithoutBypassingPolicies() throws Exception {
        CleverPlugin transform = new CleverPlugin() {
            public String name() {
                return "positional-transform";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.AGENT_PRE_INVOKE);
            }

            public PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
                assertThat(context.parameters().isArray()).isTrue();
                ObjectNode payload = context.mutablePayload();
                ((tools.jackson.databind.node.ArrayNode) payload.get("parameters"))
                        .set(0, JSON.getNodeFactory().textNode("sanitized"));
                return PluginDecision.allow(payload);
            }
        };
        var positional = JSON.createArrayNode().add("sensitive").add(42);
        try (PluginPipeline pipeline = pipeline(transform)) {
            AgentInvocationInput result =
                    pipeline.beforeAgent("agent-1", positional, JSON.createObjectNode(), null, "virtual", "model");
            assertThat(result.parameters().isArray()).isTrue();
            assertThat(result.parameters().get(0).asText()).isEqualTo("sanitized");
            assertThat(result.parameters().get(1).asInt()).isEqualTo(42);
            assertThat(positional.get(0).asText()).isEqualTo("sensitive");
        }
        CleverPlugin deny = new CleverPlugin() {
            public String name() {
                return "positional-deny";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.AGENT_PRE_INVOKE);
            }

            public PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
                return PluginDecision.deny("positional policy denied");
            }
        };
        try (PluginPipeline pipeline = pipeline(deny)) {
            assertThatThrownBy(() -> pipeline.beforeAgent(
                            "agent-1", positional, JSON.createObjectNode(), null, "virtual", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, failure -> assertThat(failure.kind())
                            .isEqualTo(PluginExecutionException.Kind.DENIED));
        }
        assertThatThrownBy(() -> new AgentInvocationInput(
                        JSON.getNodeFactory().textNode("unstructured"), JSON.createObjectNode()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void postIsObservationOnlyAndFailOpenEvenForEnforcePlugin() {
        AtomicInteger calls = new AtomicInteger();
        CleverPlugin broken = new CleverPlugin() {
            public String name() {
                return "post-broken";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.AGENT_POST_INVOKE);
            }

            public PluginDecision onAgentPostInvoke(AgentPostInvokeContext c) {
                calls.incrementAndGet();
                throw new IllegalStateException("boom");
            }
        };
        try (PluginPipeline p = pipeline(broken)) {
            p.observeAgentPost("a1", JSON.createObjectNode().put("ok", true), true, null, "s", "model");
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void preStageDeadlineBoundsSlowAgentPlugin() throws Exception {
        CleverPlugin slow = new CleverPlugin() {
            public String name() {
                return "slow";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.AGENT_PRE_INVOKE);
            }

            public PluginDecision onAgentPreInvoke(AgentPreInvokeContext c) {
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return PluginDecision.allow(c.mutablePayload());
            }
        };
        try (PluginPipeline p = new PluginPipeline(
                new PluginRegistry(true, List.of(slow)),
                new PluginExecutionSettings(Duration.ofMillis(200), Duration.ofMillis(35), 2))) {
            assertThatThrownBy(() ->
                            p.beforeAgent("a1", JSON.createObjectNode(), JSON.createObjectNode(), null, "s", "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, e -> assertThat(e.kind())
                            .isEqualTo(PluginExecutionException.Kind.TIMEOUT));
        }
    }

    private static PluginPipeline pipeline(CleverPlugin plugin) {
        return new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofMillis(250), Duration.ofMillis(500), 4));
    }
}
