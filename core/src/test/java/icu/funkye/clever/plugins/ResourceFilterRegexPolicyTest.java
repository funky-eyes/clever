package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import icu.funkye.clever.plugins.builtin.ResourceFilterPlugin;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ResourceFilterRegexPolicyTest {
    @Test
    void acceptsUsefulAnchoredContentPattern() {
        ResourceFilterPlugin plugin = new ResourceFilterPlugin(new ResourceFilterPlugin.Config(
                true, 1024, Set.of("https"), Set.of(),
                List.of(new ResourceFilterPlugin.ContentFilter("^secret=.*$", "secret=***"))));
        var content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/a.txt");
        content.put("text", "secret=hunter2");
        PluginDecision result = plugin.onResourcePostFetch(new ResourcePostFetchContext(
                "https://docs.example/a.txt", content, null, "anonymous", Set.of(), Set.of(), "", "model"));

        assertThat(result.allowed()).isTrue();
        assertThat(result.value().path("text").asText()).isEqualTo("secret=***");
    }

    @Test
    void rejectsCatastrophicAndUnanchoredContentPatterns() {
        for (String pattern : List.of(
                "a*b",
                "^a*a*b$",
                "^a*a*a*a*a*b$",
                "^.*foo.*$",
                "^(a+)+$",
                "^(a|aa)(a|aa)b$")) {
            assertThatThrownBy(() -> new ResourceFilterPlugin.ContentFilter(pattern, "***"))
                    .as(pattern)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("unsafe");
        }
    }
}
