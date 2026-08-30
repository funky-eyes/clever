package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PluginPipelinePromptResourceTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void promptPreAndPostTransformOnlyTheirWritableValues() throws Exception {
        CleverPlugin plugin = new CleverPlugin() {
            public String name(){return "prompt-transform";}
            public Set<PluginHook> hooks(){return Set.of(PluginHook.PROMPT_PRE_FETCH, PluginHook.PROMPT_POST_FETCH);}
            public PluginDecision onPromptPreFetch(PromptPreFetchContext c){
                ObjectNode args=(ObjectNode)c.arguments().deepCopy(); args.put("city","safe"); return PluginDecision.allow(args);
            }
            public PluginDecision onPromptPostFetch(PromptPostFetchContext c){
                ObjectNode result=(ObjectNode)c.result().deepCopy(); result.put("post",true); return PluginDecision.allow(result);
            }
        };
        try (PluginPipeline p = pipeline(plugin, Duration.ofMillis(500))) {
            JsonNode args=p.beforePrompt("hello", JSON.createObjectNode().put("city","client"), null, "s", "model");
            assertThat(args.path("city").asText()).isEqualTo("safe");
            JsonNode result=p.afterPrompt("hello", args, JSON.createObjectNode().put("description","x"), null, "s", "model");
            assertThat(result.path("post").asBoolean()).isTrue();
        }
    }

    @Test void resourcePreCanRewriteUriAndMetadataAndPostTransformsEachContent() throws Exception {
        CleverPlugin plugin = new CleverPlugin() {
            public String name(){return "resource-transform";}
            public Set<PluginHook> hooks(){return Set.of(PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH);}
            public PluginDecision onResourcePreFetch(ResourcePreFetchContext c){
                ObjectNode v=c.payload(); v.put("uri","demo://safe"); ((ObjectNode)v.get("metadata")).put("checked",true); return PluginDecision.allow(v);
            }
            public PluginDecision onResourcePostFetch(ResourcePostFetchContext c){
                ObjectNode v=(ObjectNode)c.content().deepCopy(); v.put("text",v.path("text").asText()+"-filtered"); return PluginDecision.allow(v);
            }
        };
        try (PluginPipeline p = pipeline(plugin, Duration.ofMillis(500))) {
            ResourceFetchInput input=p.beforeResource("demo://client", JSON.createObjectNode(), null, "s", "model");
            assertThat(input.uri()).isEqualTo("demo://safe");
            assertThat(input.metadata().path("checked").asBoolean()).isTrue();
            ObjectNode result=JSON.createObjectNode();
            result.putArray("contents").addObject().put("uri","demo://safe").put("text","one");
            result.withArray("contents").addObject().put("uri","demo://safe").put("text","two");
            JsonNode filtered=p.afterResource(input.uri(), result, null, "s", "model");
            assertThat(filtered.path("contents").get(0).path("text").asText()).isEqualTo("one-filtered");
            assertThat(filtered.path("contents").get(1).path("text").asText()).isEqualTo("two-filtered");
        }
    }

    @Test void enforceDenyStopsPromptAndResourceStages() throws Exception {
        CleverPlugin deny = new CleverPlugin() {
            public String name(){return "deny";}
            public Set<PluginHook> hooks(){return Set.of(PluginHook.PROMPT_PRE_FETCH, PluginHook.RESOURCE_PRE_FETCH);}
            public PluginDecision onPromptPreFetch(PromptPreFetchContext c){return PluginDecision.deny("prompt denied");}
            public PluginDecision onResourcePreFetch(ResourcePreFetchContext c){return PluginDecision.deny("resource denied");}
        };
        try (PluginPipeline p = pipeline(deny, Duration.ofMillis(500))) {
            assertThatThrownBy(() -> p.beforePrompt("p", JSON.createObjectNode(), null, null, "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, x -> assertThat(x.kind()).isEqualTo(PluginExecutionException.Kind.DENIED));
            assertThatThrownBy(() -> p.beforeResource("demo://r", JSON.createObjectNode(), null, null, "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, x -> assertThat(x.kind()).isEqualTo(PluginExecutionException.Kind.DENIED));
        }
    }

    @Test void resourcePostUsesOneStageDeadlineAcrossAllContents() throws Exception {
        CleverPlugin slow = new CleverPlugin() {
            public String name(){return "slow-content";}
            public Set<PluginHook> hooks(){return Set.of(PluginHook.RESOURCE_POST_FETCH);}
            public PluginDecision onResourcePostFetch(ResourcePostFetchContext c){
                try { Thread.sleep(28); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return PluginDecision.allow(c.content());
            }
        };
        try (PluginPipeline p = new PluginPipeline(new PluginRegistry(true, List.of(slow)),
                new PluginExecutionSettings(Duration.ofMillis(200), Duration.ofMillis(45), 2))) {
            ObjectNode result=JSON.createObjectNode();
            result.putArray("contents").addObject().put("uri","demo://r").put("text","1");
            result.withArray("contents").addObject().put("uri","demo://r").put("text","2");
            result.withArray("contents").addObject().put("uri","demo://r").put("text","3");
            long started=System.nanoTime();
            assertThatThrownBy(() -> p.afterResource("demo://r", result, null, null, "model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class, x -> assertThat(x.kind()).isEqualTo(PluginExecutionException.Kind.TIMEOUT));
            assertThat(Duration.ofNanos(System.nanoTime()-started)).isLessThan(Duration.ofMillis(150));
        }
    }

    private static PluginPipeline pipeline(CleverPlugin plugin, Duration stage) {
        return new PluginPipeline(new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofMillis(250), stage, 4));
    }
}
