package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.plugins.builtin.FileTypeAllowlistPlugin;
import icu.funkye.clever.plugins.builtin.ResourceFilterPlugin;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PluginPipelineResourcePolicyTest {
    @Test
    void resourcePoliciesRunThroughBoundedRealPipeline() throws Exception {
        var fileTypes = new FileTypeAllowlistPlugin(
                new FileTypeAllowlistPlugin.Config(true, Set.of("text/plain"), Set.of(".txt")));
        var filter = new ResourceFilterPlugin(new ResourceFilterPlugin.Config(
                true, 64, Set.of("https"), Set.of("blocked.example"), List.of()));
        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(fileTypes, filter)), new PluginExecutionSettings(Duration.ofSeconds(2)))) {
            assertThatThrownBy(() -> pipeline.beforeResource("https://blocked.example/a.txt",
                    JsonNodeFactory.instance.objectNode(), null, "", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .hasMessageContaining("blocked");

            assertThatThrownBy(() -> pipeline.beforeResource("https://docs.example/a.exe",
                    JsonNodeFactory.instance.objectNode(), null, "", "model"))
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
}
