package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.plugins.builtin.FileTypeAllowlistPlugin;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class FileTypeAllowlistPluginTest {
    private final FileTypeAllowlistPlugin plugin = new FileTypeAllowlistPlugin(
            new FileTypeAllowlistPlugin.Config(true, Set.of("text/plain"), Set.of(".md", "txt")));

    @Test
    void blocksDisallowedExtensionBeforeFetch() {
        var context = new ResourcePreFetchContext(
                "https://docs.example/report.EXE?download=1",
                JsonNodeFactory.instance.objectNode(),
                null,
                "anonymous",
                Set.of(),
                Set.of(),
                "",
                "model");
        assertThat(plugin.onResourcePreFetch(context).allowed()).isFalse();
    }

    @Test
    void acceptsConfiguredExtensionCaseInsensitively() {
        var context = new ResourcePreFetchContext(
                "https://docs.example/README.MD",
                JsonNodeFactory.instance.objectNode(),
                null,
                "anonymous",
                Set.of(),
                Set.of(),
                "",
                "model");
        assertThat(plugin.onResourcePreFetch(context).allowed()).isTrue();
    }

    @Test
    void blocksDisallowedMimeAfterFetch() {
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/readme.md");
        content.put("mimeType", "application/octet-stream");
        content.put("text", "hello");
        var context = new ResourcePostFetchContext(
                "https://docs.example/readme.md", content, null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePostFetch(context).allowed()).isFalse();
    }

    @Test
    void blocksDisallowedReturnedContentExtensionEvenWhenParentUriIsAllowed() {
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/child.exe");
        content.put("mimeType", "text/plain");
        content.put("text", "hello");
        var context = new ResourcePostFetchContext(
                "https://docs.example/directory.md", content, null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePostFetch(context).allowed()).isFalse();
    }

    @Test
    void acceptsConfiguredMimeCaseInsensitively() {
        ObjectNode content = JsonNodeFactory.instance.objectNode();
        content.put("uri", "https://docs.example/readme.md");
        content.put("mime_type", "TEXT/PLAIN");
        content.put("text", "hello");
        var context = new ResourcePostFetchContext(
                "https://docs.example/readme.md", content, null, "anonymous", Set.of(), Set.of(), "", "model");
        assertThat(plugin.onResourcePostFetch(context).allowed()).isTrue();
    }
}
