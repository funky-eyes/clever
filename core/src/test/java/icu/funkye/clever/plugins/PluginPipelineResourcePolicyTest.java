package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.plugins.builtin.FileTypeAllowlistPlugin;
import icu.funkye.clever.plugins.builtin.ResourceFilterPlugin;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PluginPipelineResourcePolicyTest {
    @Test
    void resourcePoliciesRunThroughBoundedRealPipeline() throws Exception {
        var fileTypes = new FileTypeAllowlistPlugin(
                new FileTypeAllowlistPlugin.Config(true, Set.of("text/plain"), Set.of(".txt")));
        var filter = new ResourceFilterPlugin(
                new ResourceFilterPlugin.Config(true, 64, Set.of("https"), Set.of("blocked.example"), List.of()));
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(fileTypes, filter)),
                new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            assertThatThrownBy(() -> pipeline.beforeResource(
                            "https://blocked.example/a.txt", JsonNodeFactory.instance.objectNode(), null, "", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessageContaining("blocked");

            assertThatThrownBy(() -> pipeline.beforeResource(
                            "https://docs.example/a.exe", JsonNodeFactory.instance.objectNode(), null, "", "model"))
                    .isInstanceOf(PluginExecutionException.class);

            ObjectNode result = JsonNodeFactory.instance.objectNode();
            ObjectNode content = result.putArray("contents").addObject();
            content.put("uri", "https://docs.example/a.txt");
            content.put("mimeType", "application/octet-stream");
            content.put("text", "hello");
            assertThatThrownBy(() -> pipeline.afterResource("https://docs.example/a.txt", result, null, "", "model"))
                    .isInstanceOf(PluginExecutionException.class);
        }
    }

    @Test
    void securityPoliciesValidateFinalUriAfterLaterPriorityRewrite() throws Exception {
        var filter = new ResourceFilterPlugin(
                new ResourceFilterPlugin.Config(true, 64, Set.of("https"), Set.of("blocked.example"), List.of()));
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "LateResourceRewrite";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_PRE_FETCH);
            }

            @Override
            public Set<String> tags() {
                return Set.of("transform");
            }

            @Override
            public int priority() {
                return 10_000;
            }

            @Override
            public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
                ObjectNode payload = context.payload();
                payload.put("uri", "https://blocked.example/rewrite.txt");
                return PluginDecision.allow(payload);
            }
        };

        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(filter, rewrite)),
                new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            assertThatThrownBy(() -> pipeline.beforeResource(
                            "https://docs.example/original.txt",
                            JsonNodeFactory.instance.objectNode(),
                            null,
                            "",
                            "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessageContaining("blocked");
        }
    }

    @Test
    void securityPoliciesValidateFinalContentAfterLaterPriorityRewrite() throws Exception {
        var fileTypes = new FileTypeAllowlistPlugin(
                new FileTypeAllowlistPlugin.Config(true, Set.of("text/plain"), Set.of(".txt")));
        CleverPlugin rewrite = new CleverPlugin() {
            @Override
            public String name() {
                return "LateResourceContentRewrite";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_POST_FETCH);
            }

            @Override
            public Set<String> tags() {
                return Set.of("transform");
            }

            @Override
            public int priority() {
                return 10_000;
            }

            @Override
            public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
                ObjectNode content = (ObjectNode) context.content().deepCopy();
                content.put("mimeType", "application/octet-stream");
                return PluginDecision.allow(content);
            }
        };

        ObjectNode result = JsonNodeFactory.instance.objectNode();
        ObjectNode content = result.putArray("contents").addObject();
        content.put("uri", "https://docs.example/a.txt");
        content.put("mimeType", "text/plain");
        content.put("text", "hello");

        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(fileTypes, rewrite)),
                new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            assertThatThrownBy(() -> pipeline.afterResource("https://docs.example/a.txt", result, null, "", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessageContaining("MIME");
        }
    }

    @Test
    void securityTagAloneCannotRunAfterTrustedResourceBoundary() throws Exception {
        var filter = new ResourceFilterPlugin(new ResourceFilterPlugin.Config(
                true,
                64,
                Set.of("https"),
                Set.of(),
                List.of(new ResourceFilterPlugin.ContentFilter("secret=hunter2", "secret=***"))));
        CleverPlugin taggedTransformer = new CleverPlugin() {
            @Override
            public String name() {
                return "TaggedSecurityTransformer";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_POST_FETCH);
            }

            @Override
            public Set<String> tags() {
                return Set.of("security");
            }

            @Override
            public int priority() {
                return 10_000;
            }

            @Override
            public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
                ObjectNode content = (ObjectNode) context.content().deepCopy();
                content.put("text", "secret=hunter2");
                return PluginDecision.allow(content);
            }
        };

        ObjectNode result = JsonNodeFactory.instance.objectNode();
        ObjectNode content = result.putArray("contents").addObject();
        content.put("uri", "https://docs.example/a.txt");
        content.put("mimeType", "text/plain");
        content.put("text", "safe");

        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(filter, taggedTransformer)),
                new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            assertThat(pipeline.afterResource("https://docs.example/a.txt", result, null, "", "model")
                            .path("contents")
                            .path(0)
                            .path("text")
                            .asText())
                    .isEqualTo("secret=***");
        }
    }

    @Test
    void singleSecurityPluginCannotRewriteResourceUri() throws Exception {
        CleverPlugin invalidSecurity = securityRewritePlugin(PluginMode.ENFORCE);
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(invalidSecurity)),
                new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            assertThatThrownBy(() -> pipeline.beforeResource(
                            "https://docs.example/original.txt",
                            JsonNodeFactory.instance.objectNode(),
                            null,
                            "",
                            "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessageContaining("protected resource identity");
        }
    }

    @Test
    void singleSecurityPluginCannotRewriteReturnedResourceType() throws Exception {
        CleverPlugin invalidSecurity = new CleverPlugin() {
            @Override
            public String name() {
                return "InvalidResourceTypeSecurity";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_POST_FETCH);
            }

            @Override
            public Set<String> tags() {
                return Set.of("security");
            }

            @Override
            public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
                ObjectNode content = (ObjectNode) context.content().deepCopy();
                content.put("mimeType", "application/octet-stream");
                return PluginDecision.allow(content);
            }
        };

        ObjectNode result = JsonNodeFactory.instance.objectNode();
        ObjectNode content = result.putArray("contents").addObject();
        content.put("uri", "https://docs.example/a.txt");
        content.put("mimeType", "text/plain");
        content.put("text", "hello");

        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(invalidSecurity)),
                new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            assertThatThrownBy(() -> pipeline.afterResource("https://docs.example/a.txt", result, null, "", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessageContaining("protected resource identity");
        }
    }

    @Test
    void permissiveSecurityRewriteIsIgnoredInsteadOfApplied() throws Exception {
        CleverPlugin invalidSecurity = securityRewritePlugin(PluginMode.PERMISSIVE);
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(invalidSecurity)),
                new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            ResourceFetchInput input = pipeline.beforeResource(
                    "https://docs.example/original.txt", JsonNodeFactory.instance.objectNode(), null, "", "model");
            assertThat(input.uri()).isEqualTo("https://docs.example/original.txt");
        }
    }

    @Test
    void returnedChildUriIsValidatedIndependentlyOfParentReadUri() throws Exception {
        var filter = new ResourceFilterPlugin(
                new ResourceFilterPlugin.Config(true, 64, Set.of("https"), Set.of("blocked.example"), List.of()));
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        ObjectNode content = result.putArray("contents").addObject();
        content.put("uri", "https://api.blocked.example/child.txt");
        content.put("mimeType", "text/plain");
        content.put("text", "hello");

        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(filter)), new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            assertThatThrownBy(
                            () -> pipeline.afterResource("https://docs.example/directory", result, null, "", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessageContaining("blocked");
        }
    }

    private static CleverPlugin securityRewritePlugin(PluginMode mode) {
        return new CleverPlugin() {
            @Override
            public String name() {
                return "InvalidResourceSecurityRewrite";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.RESOURCE_PRE_FETCH);
            }

            @Override
            public Set<String> tags() {
                return Set.of("security");
            }

            @Override
            public PluginMode mode() {
                return mode;
            }

            @Override
            public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
                ObjectNode payload = context.payload();
                payload.put("uri", "https://blocked.example/rewrite.txt");
                return PluginDecision.allow(payload);
            }
        };
    }
}
