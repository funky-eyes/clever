package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.plugins.builtin.ResourceFilterPlugin;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ResourceFilterPluginTest {
    private final ResourceFilterPlugin plugin = new ResourceFilterPlugin(new ResourceFilterPlugin.Config(
            true, 128, Set.of("https"), Set.of("blocked.example"),
            List.of(new ResourceFilterPlugin.ContentFilter("secret\\s*=\\s*[^\\s]+", "secret=***"))));

    @Test
    void blocksProtocolOutsideAllowlist() {
        var context = new ResourcePreFetchContext("file:///etc/passwd", JsonNodeFactory.instance.objectNode(),
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePreFetch(context).allowed()).isFalse();
    }

    @Test
    void blocksCanonicalHostAndSubdomainsEvenWithUserInfo() {
        var direct = new ResourcePreFetchContext("https://good.example@BLOCKED.example./a", JsonNodeFactory.instance.objectNode(),
                null, "anonymous", Set.of(), Set.of(), "", "model");
        var child = new ResourcePreFetchContext("https://api.blocked.example/a", JsonNodeFactory.instance.objectNode(),
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePreFetch(direct).allowed()).isFalse();
        assertThat(plugin.onResourcePreFetch(child).allowed()).isFalse();
    }

    @Test
    void canonicalizesIntegerIpv4BlocklistEntries() {
        ResourceFilterPlugin ipPlugin = new ResourceFilterPlugin(new ResourceFilterPlugin.Config(
                true, 128, Set.of("https"), Set.of("127.0.0.1"), List.of()));
        var context = new ResourcePreFetchContext("https://2130706433/a", JsonNodeFactory.instance.objectNode(),
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(ipPlugin.onResourcePreFetch(context).allowed()).isFalse();
    }

    @Test
    void redactsTextWithoutChangingOtherResourceContentFields() {
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/a.txt");
        content.put("mimeType", "text/plain");
        content.put("text", "name=alice secret = hunter2");
        var context = new ResourcePostFetchContext("https://docs.example/a.txt", content,
                null, "anonymous", Set.of(), Set.of(), "", "model");
        PluginDecision decision = plugin.onResourcePostFetch(context);
        assertThat(decision.allowed()).isTrue();
        assertThat(decision.value().path("text").asText()).isEqualTo("name=alice secret=***");
        assertThat(decision.value().path("mimeType").asText()).isEqualTo("text/plain");
    }

    @Test
    void usesUtf8ByteLimitRatherThanJavaCharacterCount() {
        ResourceFilterPlugin tiny = new ResourceFilterPlugin(new ResourceFilterPlugin.Config(
                true, 3, Set.of("https"), Set.of(), List.of()));
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/a.txt");
        content.put("text", "éé");
        var context = new ResourcePostFetchContext("https://docs.example/a.txt", content,
                null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(tiny.onResourcePostFetch(context).allowed()).isFalse();
    }
}
