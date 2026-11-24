package icu.funkye.clever.plugins;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PluginPipelinePromptResourceTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void promptPreAndPostTransformOnlyTheirWritableValues() throws Exception {
        CleverPlugin plugin = new CleverPlugin() {
            public String name() {
                return "prompt-transform";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.PROMPT_PRE_FETCH, PluginHook.PROMPT_POST_FETCH);
            }

            public PluginDecision onPromptPreFetch(PromptPreFetchContext c) {
                ObjectNode args = (ObjectNode) c.arguments().deepCopy();
                args.put("city", "safe");
                return PluginDecision.allow(args);
            }

            public PluginDecision onPromptPostFetch(PromptPostFetchContext c) {
                ObjectNode result = (ObjectNode) c.result().deepCopy();
                result.put("post", true);
                return PluginDecision.allow(result);
            }
        };
        try (PluginPipeline p = pipeline(plugin, Duration.ofMillis(500))) {
            JsonNode args = p.beforePrompt("hello", JSON.createObjectNode().put("city", "client"), null, "s", "model");
            assertThat(args.path("city").asText()).isEqualTo("safe");
            JsonNode result =
                    p.afterPrompt("hello", args, JSON.createObjectNode().put("description", "x"), null, "s", "model");
            assertThat(result.path("post").asBoolean()).isTrue();
        }
    }

    @Test
    void resourcePreCanRewriteUriAndMetadataAndPostTransformsEachContent() throws Exception {
        CleverPlugin plugin = new CleverPlugin() {
            public String name() {
                return "resource-transform";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH);
            }

            public PluginDecision onResourcePreFetch(ResourcePreFetchContext c) {
                ObjectNode v = c.payload();
                v.put("uri", "demo://safe");
                ((ObjectNode) v.get("metadata")).put("checked", true);
                return PluginDecision.allow(v);
            }

            public PluginDecision onResourcePostFetch(ResourcePostFetchContext c) {
                ObjectNode v = (ObjectNode) c.content().deepCopy();
                v.put("text", v.path("text").asText() + "-filtered");
                return PluginDecision.allow(v);
            }
        };
        try (PluginPipeline p = pipeline(plugin, Duration.ofMillis(500))) {
            ResourceFetchInput input = p.beforeResource("demo://client", JSON.createObjectNode(), null, "s", "model");
            assertThat(input.uri()).isEqualTo("demo://safe");
            assertThat(input.metadata().path("checked").asBoolean()).isTrue();
            ObjectNode result = JSON.createObjectNode();
            result.putArray("contents").addObject().put("uri", "demo://safe").put("text", "one");
            result.withArray("contents").addObject().put("uri", "demo://safe").put("text", "two");
            JsonNode filtered = p.afterResource(input.uri(), result, null, "s", "model");
            assertThat(filtered.path("contents").get(0).path("text").asText()).isEqualTo("one-filtered");
            assertThat(filtered.path("contents").get(1).path("text").asText()).isEqualTo("two-filtered");
        }
    }

    @Test
    void inputRequiredBypassesFinalResultAndRetryHooksWithoutMutation() throws Exception {
        AtomicInteger toolPost = new AtomicInteger();
        AtomicInteger toolRetry = new AtomicInteger();
        AtomicInteger promptPost = new AtomicInteger();
        AtomicInteger resourcePost = new AtomicInteger();
        CleverPlugin plugin = new CleverPlugin() {
            public String name() {
                return "must-not-see-input-required";
            }

            public Set<PluginHook> hooks() {
                return Set.of(
                        PluginHook.TOOL_POST_INVOKE, PluginHook.PROMPT_POST_FETCH, PluginHook.RESOURCE_POST_FETCH);
            }

            public PluginDecision onToolPostInvoke(ToolPostInvokeContext c) {
                toolPost.incrementAndGet();
                return PluginDecision.deny("interim result must not reach tool post hook");
            }

            public ToolRetryDirective onToolRetry(ToolPostInvokeContext c, int attempt, JsonNode config) {
                toolRetry.incrementAndGet();
                return ToolRetryDirective.retryAfter(1);
            }

            public PluginDecision onPromptPostFetch(PromptPostFetchContext c) {
                promptPost.incrementAndGet();
                return PluginDecision.deny("interim result must not reach prompt post hook");
            }

            public PluginDecision onResourcePostFetch(ResourcePostFetchContext c) {
                resourcePost.incrementAndGet();
                return PluginDecision.deny("interim result must not reach resource post hook");
            }
        };
        ObjectNode interim =
                JSON.createObjectNode().put("resultType", "input_required").put("requestState", " opaque-state ");
        ObjectNode arguments = JSON.createObjectNode().put("x", 1);

        try (PluginPipeline p = pipeline(plugin, Duration.ofMillis(500))) {
            assertThat(p.afterTool("helper", arguments, interim, null, "s", "model"))
                    .isEqualTo(interim);
            assertThat(p.retryAfterTool("helper", arguments, interim, null, "s", "model", null, 0)
                            .retry())
                    .isFalse();
            assertThat(p.afterPrompt("prompt", arguments, interim, null, "s", "model"))
                    .isEqualTo(interim);
            assertThat(p.afterResource("demo://r", interim, null, "s", "model")).isEqualTo(interim);
        }
        assertThat(toolPost).hasValue(0);
        assertThat(toolRetry).hasValue(0);
        assertThat(promptPost).hasValue(0);
        assertThat(resourcePost).hasValue(0);
    }

    @Test
    void disabledPipelineStillRejectsMalformedResourceContents() {
        try (PluginPipeline p = PluginPipeline.disabled()) {
            ObjectNode nonObject = JSON.createObjectNode();
            nonObject.putArray("contents").add("not-an-object");

            ObjectNode missingUri = resourceResult(JSON.createObjectNode().put("text", "hello"));
            ObjectNode blankUri =
                    resourceResult(JSON.createObjectNode().put("uri", " ").put("text", "hello"));
            ObjectNode missingPayload = resourceResult(JSON.createObjectNode().put("uri", "demo://r"));
            ObjectNode wrongTextContent = JSON.createObjectNode().put("uri", "demo://r");
            wrongTextContent.set("text", JSON.createObjectNode());
            ObjectNode wrongText = resourceResult(wrongTextContent);
            ObjectNode wrongBlobContent = JSON.createObjectNode().put("uri", "demo://r");
            wrongBlobContent.set("blob", JSON.createArrayNode());
            ObjectNode wrongBlob = resourceResult(wrongBlobContent);
            ObjectNode wrongMime = resourceResult(JSON.createObjectNode()
                    .put("uri", "demo://r")
                    .put("text", "hello")
                    .put("mimeType", 1));

            for (ObjectNode malformed :
                    List.of(nonObject, missingUri, blankUri, missingPayload, wrongText, wrongBlob, wrongMime)) {
                assertThatThrownBy(() -> p.afterResource("demo://r", malformed, null, "s", "model"))
                        .as(malformed.toString())
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test
    void disabledPipelineAcceptsWellFormedTextBlobAndUnionContents() throws Exception {
        try (PluginPipeline p = PluginPipeline.disabled()) {
            ObjectNode text = resourceResult(JSON.createObjectNode()
                    .put("uri", "demo://text")
                    .put("mimeType", "text/plain")
                    .put("text", "hello"));
            ObjectNode blob = resourceResult(JSON.createObjectNode()
                    .put("uri", "demo://blob")
                    .put("mimeType", "application/octet-stream")
                    .put("blob", "AQID"));
            ObjectNode both = resourceResult(JSON.createObjectNode()
                    .put("uri", "demo://both")
                    .put("text", "hello")
                    .put("blob", "aGVsbG8="));

            assertThat(p.afterResource("demo://text", text, null, "s", "model")).isEqualTo(text);
            assertThat(p.afterResource("demo://blob", blob, null, "s", "model")).isEqualTo(blob);
            assertThat(p.afterResource("demo://both", both, null, "s", "model")).isEqualTo(both);
        }
    }

    @Test
    void finalResourceShapeIsValidatedAfterPluginTransforms() {
        CleverPlugin invalidTransform = new CleverPlugin() {
            public String name() {
                return "invalid-resource-content-transform";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_POST_FETCH);
            }

            public PluginDecision onResourcePostFetch(ResourcePostFetchContext c) {
                ObjectNode v = (ObjectNode) c.content().deepCopy();
                v.put("text", 42);
                return PluginDecision.allow(v);
            }
        };
        try (PluginPipeline p = pipeline(invalidTransform, Duration.ofMillis(500))) {
            ObjectNode result = resourceResult(
                    JSON.createObjectNode().put("uri", "demo://r").put("text", "hello"));
            assertThatThrownBy(() -> p.afterResource("demo://r", result, null, "s", "model"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("text must be a string");
        }
    }

    @Test
    void enforceDenyStopsPromptAndResourceStages() throws Exception {
        CleverPlugin deny = new CleverPlugin() {
            public String name() {
                return "deny";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.PROMPT_PRE_FETCH, PluginHook.RESOURCE_PRE_FETCH);
            }

            public PluginDecision onPromptPreFetch(PromptPreFetchContext c) {
                return PluginDecision.deny("prompt denied");
            }

            public PluginDecision onResourcePreFetch(ResourcePreFetchContext c) {
                return PluginDecision.deny("resource denied");
            }
        };
        try (PluginPipeline p = pipeline(deny, Duration.ofMillis(500))) {
            assertThatThrownBy(() -> p.beforePrompt("p", JSON.createObjectNode(), null, null, "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, x -> assertThat(x.kind())
                            .isEqualTo(PluginExecutionException.Kind.DENIED));
            assertThatThrownBy(() -> p.beforeResource("demo://r", JSON.createObjectNode(), null, null, "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, x -> assertThat(x.kind())
                            .isEqualTo(PluginExecutionException.Kind.DENIED));
        }
    }

    @Test
    void resourcePostUsesOneStageDeadlineAcrossAllContents() throws Exception {
        CleverPlugin slow = new CleverPlugin() {
            public String name() {
                return "slow-content";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_POST_FETCH);
            }

            public PluginDecision onResourcePostFetch(ResourcePostFetchContext c) {
                try {
                    Thread.sleep(28);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return PluginDecision.allow(c.content());
            }
        };
        try (PluginPipeline p = new PluginPipeline(
                new PluginRegistry(true, List.of(slow)),
                new PluginExecutionSettings(Duration.ofMillis(200), Duration.ofMillis(45), 2))) {
            ObjectNode result = JSON.createObjectNode();
            result.putArray("contents").addObject().put("uri", "demo://r").put("text", "1");
            result.withArray("contents").addObject().put("uri", "demo://r").put("text", "2");
            result.withArray("contents").addObject().put("uri", "demo://r").put("text", "3");
            long started = System.nanoTime();
            assertThatThrownBy(() -> p.afterResource("demo://r", result, null, null, "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, x -> assertThat(x.kind())
                            .isEqualTo(PluginExecutionException.Kind.TIMEOUT));
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(150));
        }
    }

    private static ObjectNode resourceResult(ObjectNode content) {
        ObjectNode result = JSON.createObjectNode();
        result.putArray("contents").add(content);
        return result;
    }

    private static PluginPipeline pipeline(CleverPlugin plugin, Duration stage) {
        return new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofMillis(250), stage, 4));
    }
}
